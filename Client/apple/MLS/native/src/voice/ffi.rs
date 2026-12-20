//! The host owns a strong reference for the full duration of each call.
//! No callback acquires the MLS client lock. Only acquisition needs it.
use super::*;
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::Arc,
};

/// # Safety
/// ctx must be live for this call. Release the returned strong reference once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_acquire(ctx: *const ChirpMLSContext) -> *const Session {
    catch_unwind(AssertUnwindSafe(|| {
        let c = unsafe { ctx.as_ref() }?;
        Some(Arc::into_raw(c.media().ok()?))
    }))
    .ok()
    .flatten()
    .unwrap_or(ptr::null())
}
macro_rules! refs {
    ($ty:ty,$retain:ident,$release:ident) => {
        /// # Safety
        /// The caller already holds a live reference through this call.
        #[unsafe(no_mangle)]
        pub unsafe extern "C" fn $retain(p: *const $ty) {
            if !p.is_null() {
                unsafe { Arc::increment_strong_count(p) }
            }
        }
        /// # Safety
        /// Consume one owned reference after draining its outstanding calls.
        #[unsafe(no_mangle)]
        pub unsafe extern "C" fn $release(p: *const $ty) {
            if !p.is_null() {
                let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
                    Arc::decrement_strong_count(p)
                }));
            }
        }
    };
}
refs!(Session, chirp_voice_retain, chirp_voice_release);
refs!(
    Binding,
    chirp_voice_binding_retain,
    chirp_voice_binding_release
);
/// # Safety
/// p is live and entry points to 32 readable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_bind(
    p: *const Session,
    entry: *const Id,
    tx: u8,
) -> *const Binding {
    if p.is_null() || entry.is_null() || tx > 1 {
        return ptr::null();
    }
    // SAFETY: borrow an additional strong reference only while the caller owns p.
    unsafe { Arc::increment_strong_count(p) }
    let session = unsafe { Arc::from_raw(p) };
    catch_unwind(AssertUnwindSafe(|| {
        session
            .bind(unsafe { *entry }, tx == 1)
            .map(Arc::into_raw)
            .unwrap_or(ptr::null())
    }))
    .unwrap_or_else(|_| {
        session.close();
        ptr::null()
    })
}
/// # Safety
/// p is null or a live binding. Invalidate before dropping callback ownership.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_unbind(p: *const Binding) {
    if let Some(b) = unsafe { p.as_ref() } {
        b.cancel()
    }
}
/// # Safety
/// p is live. Both flags are booleans and only restrict local output.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_intent(p: *const Session, mic: u8, listen: u8) -> i32 {
    let Some(s) = (unsafe { p.as_ref() }) else {
        return Failure::Denied as i32;
    };
    catch_unwind(AssertUnwindSafe(|| {
        if mic > 1 || listen > 1 {
            s.close();
            return Failure::Denied as i32;
        }
        match s.intent(mic != 0, listen != 0) {
            Ok(()) => 0,
            Err(VOICE_INTERNAL) => Failure::Internal as i32,
            Err(_) => Failure::Denied as i32,
        }
    }))
    .unwrap_or_else(|_| {
        s.close();
        Failure::Internal as i32
    })
}
/// # Safety
/// p is null or a live session. Permanent even with outstanding references.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_revoke(p: *const Session) {
    if let Some(s) = unsafe { p.as_ref() } {
        let _ = catch_unwind(AssertUnwindSafe(|| s.close()));
    }
}
/// # Safety
/// p is live. Pass the unmodified receipt for this frame and binding only.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_valid(p: *const Binding, r: Receipt) -> i32 {
    let Some(b) = (unsafe { p.as_ref() }) else {
        return 0;
    };
    catch_unwind(AssertUnwindSafe(|| i32::from(b.valid(r)))).unwrap_or_else(|_| {
        b.session.close();
        0
    })
}

/// # Safety
/// Hold a strong binding reference. Both non-null outputs must be aligned,
/// writable, exclusive and disjoint. Pass the original Rx receipt by value.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_valid_source(
    p: *const Binding,
    receipt: Receipt,
    source_round: *mut Id,
    remaining_ms: *mut u64,
) -> i32 {
    unsafe {
        if !source_round.is_null() {
            source_round.write([0; 32]);
        }
        if !remaining_ms.is_null() {
            remaining_ms.write(0);
        }
    }
    if source_round.is_null() || remaining_ms.is_null() {
        return Failure::Buffer as i32;
    }
    let Some(b) = (unsafe { p.as_ref() }) else {
        return Failure::Denied as i32;
    };
    match catch_unwind(AssertUnwindSafe(|| b.valid_source(receipt))) {
        Ok(Ok((round, left))) => {
            unsafe {
                source_round.write(round);
                remaining_ms.write(left);
            }
            0
        }
        Ok(Err(e)) => e as i32,
        Err(_) => {
            b.session.close();
            Failure::Internal as i32
        }
    }
}

/// # Safety
/// p is null or held live by the caller for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_take_switch_drops(p: *const Session, enable: u8) -> u64 {
    // SAFETY: the caller retains the session throughout this borrow.
    unsafe { p.as_ref() }.map_or(0, |s| s.take_switch_drops(enable == 1))
}
/// # Safety
/// Hold p live. Input must be readable and output writable up to capacity.
/// written and receipt are aligned, exclusive, writable, and disjoint from
/// each other and both buffers. A non-null captured_round points to 32
/// readable bytes, disjoint from outputs. No memory is borrowed after return.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_frame(
    p: *const Binding,
    captured_round: *const Id,
    input: *const u8,
    n: usize,
    out: *mut u8,
    cap: usize,
    written: *mut usize,
    receipt: *mut Receipt,
) -> i32 {
    if written.is_null() {
        return Failure::Buffer as i32;
    }
    unsafe { written.write(0) }
    if receipt.is_null() {
        return Failure::Buffer as i32;
    }
    unsafe { receipt.write(Receipt::default()) }
    let Some(b) = (unsafe { p.as_ref() }) else {
        return Failure::Denied as i32;
    };
    let i = input.addr();
    let o = out.addr();
    if input.is_null()
        || out.is_null()
        || n == 0
        || n > frame::MAX + frame::EXTRA
        || cap > isize::MAX as usize
        || i.checked_add(n).is_none()
        || o.checked_add(cap).is_none()
        || (i < o + cap && o < i + n)
    {
        return Failure::Buffer as i32;
    }
    let has_capture_origin = !captured_round.is_null();
    if b.tx() != has_capture_origin {
        return Failure::Denied as i32;
    }
    catch_unwind(AssertUnwindSafe(|| {
        let mut scratch = Zeroizing::new([0; frame::MAX + frame::EXTRA]);
        let len = cap.min(scratch.len());
        // SAFETY: input length was bounded. Output may be uninitialized, so
        // only copy a successful private result into the caller's allocation.
        match b.process_for_round(
            unsafe { slice::from_raw_parts(input, n) },
            &mut scratch[..len],
            // SAFETY: the caller lends the round for this call or passes null.
            unsafe { captured_round.as_ref() },
        ) {
            Ok((len, r)) => {
                if let Err(e) = b.check_receipt(r) {
                    return e as i32;
                }
                unsafe {
                    ptr::copy_nonoverlapping(scratch.as_ptr(), out, len);
                    receipt.write(r);
                    written.write(len)
                }
                0
            }
            Err(e) => e as i32,
        }
    }))
    .unwrap_or_else(|_| {
        b.session.close();
        Failure::Internal as i32
    })
}

/// # Safety
/// p must be null or live. This check only gates playout, never authenticates a frame.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_voice_permitted(p: *const Binding) -> i32 {
    let Some(b) = (unsafe { p.as_ref() }) else {
        return 0;
    };
    catch_unwind(AssertUnwindSafe(|| i32::from(b.permitted()))).unwrap_or_else(|_| {
        b.session.close();
        0
    })
}
