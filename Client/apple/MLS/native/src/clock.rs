use super::Result;

// Apple media authorization includes device sleep, unlike uptime-only timers.
#[cfg(target_vendor = "apple")]
pub(crate) fn continuous_ns() -> Result<u64> {
    #[repr(C)]
    struct Timebase {
        numer: u32,
        denom: u32,
    }
    unsafe extern "C" {
        fn mach_continuous_time() -> u64;
        fn mach_timebase_info(info: *mut Timebase) -> i32;
    }
    let mut info = Timebase { numer: 0, denom: 0 };
    // SAFETY: Timebase matches mach_timebase_info_data_t and lives through the call.
    unsafe {
        if mach_timebase_info(&mut info) != 0 || info.numer == 0 || info.denom == 0 {
            return Err(CLOCK_UNAVAILABLE);
        }
        let ns =
            u128::from(mach_continuous_time()) * u128::from(info.numer) / u128::from(info.denom);
        u64::try_from(ns).map_err(|_| CLOCK_UNAVAILABLE)
    }
}
#[cfg(windows)]
pub(crate) fn continuous_ns() -> Result<u64> {
    // Interrupt time advances over sleep and is independent of wall-clock changes.
    #[link(name = "mincore")]
    unsafe extern "system" {
        fn QueryInterruptTimePrecise(time: *mut u64);
    }
    let mut ticks = 0;
    // SAFETY: Windows 10+ writes a 64-bit count of 100 ns intervals.
    unsafe { QueryInterruptTimePrecise(&mut ticks) }
    ticks.checked_mul(100).ok_or(CLOCK_UNAVAILABLE)
}
#[cfg(any(target_os = "android", target_os = "linux"))]
pub(crate) fn continuous_ns() -> Result<u64> {
    let mut t = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    // SAFETY: the platform timespec is writable for the duration of the call.
    if unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut t) } != 0
        || !(0..1_000_000_000).contains(&t.tv_nsec)
    {
        return Err(CLOCK_UNAVAILABLE);
    }
    u64::try_from(t.tv_sec)
        .ok()
        .and_then(|seconds| seconds.checked_mul(1_000_000_000))
        .and_then(|ns| ns.checked_add(t.tv_nsec as u64))
        .ok_or(CLOCK_UNAVAILABLE)
}
#[cfg(not(any(
    target_vendor = "apple",
    target_os = "android",
    target_os = "linux",
    windows
)))]
pub(crate) fn continuous_ns() -> Result<u64> {
    Err(CLOCK_UNAVAILABLE)
}
const CLOCK_UNAVAILABLE: &str = "continuous clock unavailable";
