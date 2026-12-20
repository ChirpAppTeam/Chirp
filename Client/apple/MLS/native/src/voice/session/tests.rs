use super::*;
use std::{
    cell::{Cell, RefCell},
    ptr,
    sync::Barrier,
    thread,
};

const A: Id = [1; 32];
const B: Id = [2; 32];
const ROUND: Id = [7; 32];
const P: [u8; 3] = [248, 1, 2];

type ReadHook = Option<(usize, Box<dyn FnOnce()>)>;
thread_local! {
    static TIME: Cell<u64> = const { Cell::new(0) };
    static ON_READ: RefCell<ReadHook> = const { RefCell::new(None) };
}
fn clock() -> Result<u64> {
    ON_READ.with_borrow_mut(|action| {
        if let Some((left, _)) = action.as_mut() {
            *left -= 1;
            if *left == 0 {
                (action.take().unwrap().1)()
            }
        }
    });
    match TIME.get() {
        u64::MAX => Err("test clock unavailable"),
        t => Ok(t),
    }
}
fn round(me: Id, id: Id, c: u8) -> MediaRound {
    let mut r = MediaRound::new(id, [c; 48], 120 * SECOND);
    let other = if me == A { B } else { A };
    r.add(me, &me, None);
    r.add(
        other,
        &other,
        Some(Pair {
            send: Zeroizing::new(me),
            recv: Zeroizing::new(other),
        }),
    );
    r.ready(TIME.get());
    r
}
impl MediaRound {
    pub(crate) fn set_hard_for_test(&mut self, hard: u64) {
        self.hard = hard;
    }
}
fn host(me: Id) -> Arc<Session> {
    TIME.set(0);
    let s = Session::new(me, clock);
    s.auth_begin().unwrap();
    s.auth_finish(120000).unwrap();
    s.activate(round(me, ROUND, 3), None, 0).unwrap();
    s.intent(true, true).unwrap();
    s
}
impl Session {
    fn activate(&self, r: MediaRound, base: Option<Id>, until: u64) -> Result<()> {
        let ready =
            reports::Prepared::for_audio_test(self.me, r.rx.keys().copied().collect(), r.id);
        self.edit(|b| {
            b.trust.prepare(r.id, ready.scope_for_test(), r.hard);
            b.trust.set(r.id, 0, 0)?;
            Ok(())
        })?;
        self.activate_verified(r, base, until, ready, None)
            .map(|_| ())
    }
    pub(crate) fn finish(
        &self,
        id: Id,
        token: Id,
        ttl: u64,
        refresh: u64,
        values: &V,
    ) -> Result<Vec<u8>> {
        let missing = V::Array(vec![V::Null; values.as_array().map_or(0, Vec::len)]);
        self.finish_permit(id, token, ttl, refresh, values, &missing)
    }
}
fn begin(s: &Session, id_: Id) -> (Id, V) {
    let v = decode(&s.begin(id_, 0).unwrap()).unwrap();
    let [token, boxes, trust] = fields(&v).unwrap();
    assert_eq!(
        trust.as_array().unwrap().len(),
        boxes.as_array().unwrap().len()
    );
    (id(token).unwrap(), boxes.clone())
}
fn grant(s: &Session, id: Id) {
    let (ticket, _) = begin(s, id);
    s.finish(id, ticket, 3000, 1000, &V::Array(vec![V::Null]))
        .unwrap();
}
fn pair() -> (Arc<Binding>, Arc<Binding>) {
    let a = host(A);
    let b = host(B);
    grant(&a, ROUND);
    grant(&b, ROUND);
    (a.bind(A, true).unwrap(), b.bind(A, false).unwrap())
}
fn send(tx: &Binding) -> [u8; 33] {
    let mut out = [0; 33];
    assert_eq!(tx.process(&P, &mut out).unwrap().0, 33);
    out
}
fn source(binding: *const Binding, receipt: Receipt) -> (i32, Id, u64) {
    let mut id = [0xff; 32];
    let mut left = u64::MAX;
    let code = unsafe { chirp_voice_valid_source(binding, receipt, &mut id, &mut left) };
    (code, id, left)
}

#[test]
fn checked_source_ffi_uses_the_receipted_direction_and_clears_failures() {
    let (tx, rx) = pair();
    let (_, receipt) = rx.process(&send(&tx), &mut [0; 3]).unwrap();
    let denied = (Failure::Denied as i32, [0; 32], 0);
    assert_eq!(source(&*rx, receipt), (0, ROUND, 3000));
    assert_eq!(source(ptr::null(), receipt), denied);
    assert_eq!(source(&*tx, receipt), denied);
    assert_eq!(source(&*rx, Receipt::default()), denied);
    let (_, sender) = tx.process(&P, &mut [0; 33]).unwrap();
    assert_eq!(source(&*tx, sender), denied);
    assert_eq!(source(&*rx, sender), denied);
    let mut id = [9; 32];
    let mut left = 7;
    unsafe {
        assert_eq!(
            chirp_voice_valid_source(&*rx, receipt, ptr::null_mut(), &mut left),
            4
        );
        assert_eq!(
            chirp_voice_valid_source(&*rx, receipt, &mut id, ptr::null_mut()),
            4
        );
    }
    assert_eq!((id, left), ([0; 32], 0));
    {
        let _busy = rx.session.book.write().unwrap();
        assert_eq!(source(&*rx, receipt), (7, [0; 32], 0));
    }
    TIME.set(500 * MS + 1);
    grant(&rx.session, ROUND);
    assert_eq!(source(&*rx, receipt), (0, ROUND, 2499));
    let (ticket, _) = begin(&rx.session, ROUND);
    finish_one(&rx.session, ticket, 100, &V::Array(vec![V::Null]));
    assert_eq!(source(&*rx, receipt), (0, ROUND, 100));
    TIME.set(599 * MS + 1);
    assert_eq!(source(&*rx, receipt), (0, ROUND, 1));
    TIME.set(599 * MS + 2);
    assert!(rx.valid(receipt));
    assert_eq!(source(&*rx, receipt), denied);
    for reason in [
        "listen",
        "unbind",
        "replace",
        "revoke",
        "authorization",
        "clock",
        "panic",
    ] {
        let (tx, rx) = pair();
        let (_, receipt) = rx.process(&send(&tx), &mut [0; 3]).unwrap();
        match reason {
            "listen" => rx.session.intent(true, false).unwrap(),
            "unbind" => rx.cancel(),
            "replace" => {
                rx.session.bind(A, false).unwrap();
            }
            "revoke" => unsafe { chirp_voice_revoke(&*rx.session) },
            "authorization" => {
                rx.session.auth_begin().unwrap();
                rx.session.auth_finish(1).unwrap();
                TIME.set(MS);
            }
            "clock" => TIME.set(u64::MAX),
            _ => ON_READ.set(Some((1, Box::new(|| panic!("test clock panic"))))),
        }
        if matches!(reason, "clock" | "panic") {
            assert_eq!(source(&*rx, receipt), (6, [0; 32], 0));
            TIME.set(0);
            assert_closed(&rx);
        } else {
            assert_eq!(source(&*rx, receipt), denied, "{reason}");
        }
    }
}

#[test]
fn checked_source_previous_grace_never_inherits_new_permission() {
    let (tx, rx) = pair();
    let s = &rx.session;
    let (_, first) = rx.process(&send(&tx), &mut [0; 3]).unwrap();
    let late = send(&tx);
    let later = send(&tx);
    let next = [8; 32];
    s.activate(round(B, next, 4), Some(ROUND), SECOND).unwrap();
    assert_eq!(source(&*rx, first), (2, [0; 32], 0));
    TIME.set(100 * MS);
    let (_, old) = rx.process(&late, &mut [0; 3]).unwrap();
    assert_eq!(source(&*rx, old), (0, ROUND, 900));
    tx.session
        .activate(round(A, next, 4), Some(ROUND), SECOND)
        .unwrap();
    grant(s, next);
    grant(&tx.session, next);
    let (_, new) = rx.process(&send(&tx), &mut [0; 3]).unwrap();
    let (ticket, _) = begin(s, next);
    assert!(s.suspend(ROUND, true).is_err());
    assert_eq!(s.book.read().unwrap().ticket.unwrap().0, ticket);
    assert_eq!(source(&*rx, new), (0, next, 3000));
    assert_eq!(source(&*rx, old), (0, ROUND, 900));
    TIME.set(SECOND);
    assert_eq!(source(&*rx, old), (2, [0; 32], 0));
    assert_eq!(source(&*rx, new), (0, next, 2100));
    assert!(rx.process(&later, &mut [0; 3]).is_err());
    s.remove_member(A);
    assert_eq!(source(&*rx, new), (2, [0; 32], 0));
}

#[test]
fn rotation_audio_last_authenticated_never_restores_expired_display() {
    let matrix: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../../../../internal/testv6/testdata/room-security-v1/rotation-clock.json"
    ))
    .unwrap();
    let report = |seq, echo, state| Report {
        seq,
        echo,
        state,
        next: 0,
    };
    for c in matrix["evidence"].as_array().unwrap() {
        if c["trust"] == "reject" {
            continue;
        }
        let mut base = Fresh::default();
        let mut fresh = Fresh::default();
        let seq = c["last"][0].as_u64().unwrap();
        let state = c["last"][1].as_u64().unwrap() as u8;
        base.send(0).unwrap();
        base.receive(report(seq, 1, state), 0, 3 * SECOND);
        base.expire(3 * SECOND);
        assert!(base.display().is_none());
        if let Some(p) = c["box"].as_array() {
            fresh.install(
                &base,
                p[3].as_u64().unwrap(),
                p[2].as_u64().unwrap() as u8,
                4 * SECOND,
            );
        }
        assert_eq!(fresh.received, 0);
        assert_eq!(
            fresh.display().map_or(0, |v| v.0) as u64,
            c["audio"].as_u64().unwrap()
        );
        fresh.expire(4 * SECOND);
        assert_eq!(fresh.display(), None);
    }
    for state in [0, 3, 4] {
        let mut f = Fresh::default();
        f.install(&Fresh::default(), 0, 4, SECOND);
        f.send(0);
        f.receive(report(1, 0, state), MS, 4 * SECOND);
        let expected = (state == 4).then_some((4, SECOND));
        assert_eq!(f.display(), expected);
        f.receive(report(2, 0, 4), 2 * MS, 4 * SECOND);
        assert_eq!(f.display(), expected);
        f.receive(report(3, 1, 4), 3 * MS, 4 * SECOND);
        assert_eq!(f.display(), Some((4, 3 * SECOND + 3 * MS)));
        f.receive(report(4, 0, 4), 4 * MS, 4 * SECOND);
        assert!(f.display().is_none());
        f.receive(report(5, 1, 4), 5 * SECOND, 7 * SECOND);
        assert!(f.display().is_none());
    }
}

#[test]
fn suspended_base_cannot_send_or_renew_even_after_intent_changes() {
    for keep in [false, true] {
        let (tx, rx) = pair();
        let s = &rx.session;
        let local = s.bind(B, true).unwrap();
        let (_, receipt) = local.process(&P, &mut [0; 33]).unwrap();
        let late = send(&tx);
        let (ticket, boxes) = begin(s, ROUND);
        s.suspend(ROUND, keep).unwrap();
        s.intent(true, true).unwrap();
        assert!(!local.valid(receipt) && !local.permitted());
        assert!(local.process(&P, &mut [0; 33]).is_err());
        assert!(s.begin(ROUND, 0).is_err());
        assert!(s.finish(ROUND, ticket, 3000, 1000, &boxes).is_err());
        assert!(s.check_chat(ROUND, true).is_err());
        s.check_chat(ROUND, false).unwrap();
        assert_eq!(rx.permitted(), keep);
        let next = [8; 32];
        s.activate(round(B, next, 4), Some(ROUND), SECOND).unwrap();
        assert_eq!(rx.process(&late, &mut [0; 3]).is_ok(), keep);
        assert!(!local.permitted());
        grant(s, next);
        assert!(local.permitted());
    }
}
fn next(s: &Session) -> u32 {
    let book = s.book.read().unwrap();
    book.active
        .as_ref()
        .unwrap()
        .tx
        .as_ref()
        .unwrap()
        .lock()
        .unwrap()
        .next
}
fn report(s: &Session) -> Report {
    let (_, v) = begin(s, ROUND);
    Report::decode(
        &Secret::synthetic(&A),
        &[3; 48],
        &A,
        &B,
        bytes(&v.as_array().unwrap()[0]).unwrap(),
    )
    .unwrap()
}
#[test]
fn capacity_before_allocation_and_cancel_after_allocation() {
    let (tx, _) = pair();
    for _ in 0..10 {
        send(&tx);
    }
    assert!(matches!(tx.process(&P, &mut [0; 32]), Err(Failure::Buffer)));
    assert_eq!(next(&tx.session), 10);
    let old = tx.clone();
    // The third read is the post-encryption output check.
    ON_READ.set(Some((3, Box::new(move || old.cancel()))));
    let mut untouched = [99; 33];
    assert!(matches!(
        tx.process(&P, &mut untouched),
        Err(Failure::Denied)
    ));
    assert_eq!(untouched, [99; 33]);
    assert_eq!(report(&tx.session).next, 11);
    let replacement = tx.session.bind(A, true).unwrap();
    assert_eq!(&send(&replacement)[19..21], &[0, 11]);
    assert!(tx.process(&P, &mut untouched).is_err());
}
#[test]
fn abi_ownership_capacity_and_private_plaintext() {
    let (tx, rx) = pair();
    let mut w = [0u8; 33];
    let mut n = 42;
    let mut receipt = Receipt::default();
    // SAFETY: all pointers are live throughout. The deliberately overlapping
    // buffer is rejected before constructing any slice.
    unsafe {
        let raw = Arc::as_ptr(&tx);
        assert_eq!(
            chirp_voice_frame(
                raw,
                &ROUND,
                ptr::null(),
                3,
                w.as_mut_ptr(),
                33,
                &mut n,
                &mut receipt
            ),
            4
        );
        assert_eq!(n, 0);
        assert_eq!(
            chirp_voice_frame(
                raw,
                &ROUND,
                w.as_ptr(),
                3,
                w.as_mut_ptr(),
                33,
                &mut n,
                &mut receipt
            ),
            4
        );
        assert_eq!(
            chirp_voice_frame(
                raw,
                &ROUND,
                P.as_ptr(),
                3,
                w.as_mut_ptr(),
                32,
                &mut n,
                &mut receipt
            ),
            4
        );
        assert_eq!(n, 0);
        assert_eq!(next(&tx.session), 0);
        assert_eq!(
            chirp_voice_frame(
                raw,
                ptr::null(),
                P.as_ptr(),
                3,
                w.as_mut_ptr(),
                33,
                &mut n,
                &mut receipt
            ),
            Failure::Denied as i32
        );
        assert_eq!(n, 0);

        assert_eq!(
            chirp_voice_frame(
                raw,
                &ROUND,
                P.as_ptr(),
                3,
                w.as_mut_ptr(),
                33,
                &mut n,
                &mut receipt
            ),
            0
        );
        assert_eq!(n, 33);
        assert_eq!(chirp_voice_valid(raw, receipt), 1);
        let r = Arc::as_ptr(&rx);
        chirp_voice_binding_retain(r);
        let owner = rx.session.clone();
        drop(rx);
        let mut p = [91; 3];
        w[0] ^= 1;
        assert_eq!(
            chirp_voice_frame(
                r,
                ptr::null(),
                w.as_ptr(),
                33,
                p.as_mut_ptr(),
                3,
                &mut n,
                &mut receipt
            ),
            3
        );
        assert_eq!((n, p), (0, [91; 3]));
        w[0] ^= 1;
        assert_eq!(
            chirp_voice_frame(
                r,
                ptr::null(),
                w.as_ptr(),
                33,
                p.as_mut_ptr(),
                3,
                &mut n,
                &mut receipt
            ),
            0
        );
        assert_eq!((n, p), (3, P));
        chirp_voice_revoke(Arc::as_ptr(&owner));
        assert_eq!(chirp_voice_valid(r, receipt), 0);
        assert!(owner.book.read().unwrap().active.is_none());
        assert_eq!(
            chirp_voice_frame(
                r,
                ptr::null(),
                w.as_ptr(),
                33,
                p.as_mut_ptr(),
                3,
                &mut n,
                &mut receipt
            ),
            2
        );
        assert_eq!(n, 0);
        chirp_voice_binding_release(r);
    }
}
#[test]
fn simultaneous_duplicate_and_cancelled_authentication() {
    let (tx, rx) = pair();
    let w = send(&tx);
    let gate = Arc::new(Barrier::new(16));
    let jobs: Vec<_> = (0..16)
        .map(|_| {
            let rx = rx.clone();
            let gate = gate.clone();
            thread::spawn(move || {
                gate.wait();
                let mut out = [0; 3];
                let ok = rx.process(&w, &mut out).is_ok();
                assert_eq!(out, if ok { P } else { [0; 3] });
                ok
            })
        })
        .collect();
    assert_eq!(
        jobs.into_iter()
            .map(|j| usize::from(j.join().unwrap()))
            .sum::<usize>(),
        1
    );
    let w = send(&tx);
    let old = rx.clone();
    ON_READ.set(Some((3, Box::new(move || old.cancel()))));
    let mut out = [0; 3];
    assert!(rx.process(&w, &mut out).is_err());
    assert_eq!(out, [0; 3]);
    rx.session
        .bind(A, false)
        .unwrap()
        .process(&w, &mut out)
        .unwrap();
    assert_eq!(out, P);
}

fn assert_closed(binding: &Binding) {
    let s = &binding.session;
    assert!(s.closed.load(SeqCst));
    assert_eq!(binding.token.load(SeqCst), 0);
    {
        let book = s.book.read().unwrap();
        assert!(book.active.is_none() && book.old.is_none());
        assert!(book.ticket.is_none() && book.bindings.is_empty());
        assert!(!book.mic && !book.listen);
    }
    assert!(!binding.permitted());
    assert!(s.intent(true, true).is_err());
    assert!(s.bind(binding.entry, binding.tx()).is_err());
    assert!(s.activate(round(s.me, [9; 32], 5), None, 0).is_err());
}

fn assert_frame_error(binding: &Binding, captured: Option<&Id>, input: &[u8], expected: i32) {
    let mut out = [91; 33];
    let mut written = 42;
    let mut receipt = Receipt {
        generation: 1,
        until: 1,
    };
    // SAFETY: the binding is borrowed throughout and all buffers are disjoint.
    let status = unsafe {
        chirp_voice_frame(
            binding,
            captured.map_or(ptr::null(), ptr::from_ref),
            input.as_ptr(),
            input.len(),
            out.as_mut_ptr(),
            out.len(),
            &mut written,
            &mut receipt,
        )
    };
    assert_eq!(status, expected);
    assert_eq!((written, receipt.generation, receipt.until), (0, 0, 0));
    assert_eq!(out, [91; 33]);
}

#[test]
fn random_failure_wipes_active_and_grace_before_returning_six() {
    let (tx, _) = pair();
    let s = &tx.session;
    let new = [8; 32];
    s.activate(round(A, new, 4), Some(ROUND), SECOND).unwrap();
    grant(s, new);
    let rx = s.bind(B, false).unwrap();
    let (_, receipt) = tx.process(&P, &mut [0; 33]).unwrap();
    let _pending = begin(s, new);
    assert!(s.book.read().unwrap().old.is_some());
    assert!(tx.valid(receipt) && rx.permitted());

    FAIL_RANDOM.set(true);
    assert_frame_error(&tx, Some(&new), &P, 6);
    assert!(!FAIL_RANDOM.get());
    assert_closed(&tx);
    assert_closed(&rx);
    assert!(!tx.valid(receipt));
    assert_frame_error(&tx, Some(&new), &P, 2);
    assert_frame_error(&rx, None, &[0; 33], 2);
}

#[test]
fn clock_failure_at_frame_or_final_ffi_check_is_internal() {
    // Exercise every time sample, including receipt validation at the C boundary.
    for read in 1..=4 {
        let (tx, _) = pair();
        ON_READ.set(Some((read, Box::new(|| TIME.set(u64::MAX)))));
        assert_frame_error(&tx, Some(&ROUND), &P, 6);
        TIME.set(0);
        assert_closed(&tx);
        assert_frame_error(&tx, Some(&ROUND), &P, 2);
    }
    for read in 1..=6 {
        let (tx, rx) = pair();
        let wire = send(&tx);
        ON_READ.set(Some((read, Box::new(|| TIME.set(u64::MAX)))));
        assert_frame_error(&rx, None, &wire, 6);
        TIME.set(0);
        assert_closed(&rx);
        assert_frame_error(&rx, None, &wire, 2);
    }
}

#[test]
fn control_and_boolean_checks_also_retire_on_internal_failure() {
    let (tx, _) = pair();
    FAIL_RANDOM.set(true);
    assert_eq!(tx.session.begin(ROUND, 0), Err(VOICE_INTERNAL));
    assert_closed(&tx);

    let (tx, _) = pair();
    let (ticket, _) = begin(&tx.session, ROUND);
    ON_READ.set(Some((3, Box::new(|| TIME.set(u64::MAX)))));
    assert_eq!(
        tx.session
            .finish(ROUND, ticket, 3000, 1000, &V::Array(vec![V::Null])),
        Err(VOICE_INTERNAL)
    );
    TIME.set(0);
    assert_closed(&tx);

    let (tx, _) = pair();
    TIME.set(u64::MAX);
    assert!(!tx.permitted());
    TIME.set(0);
    assert_closed(&tx);

    let (tx, _) = pair();
    TIME.set(u64::MAX);
    assert_eq!(tx.session.time(), Err(VOICE_INTERNAL));
    TIME.set(0);
    assert_closed(&tx);
}

#[test]
fn poisoned_direction_is_internal_instead_of_busy() {
    let (tx, _) = pair();
    let s = tx.session.clone();
    let poisoned = thread::spawn(move || {
        let book = s.book.read().unwrap();
        let _direction = book
            .active
            .as_ref()
            .unwrap()
            .tx
            .as_ref()
            .unwrap()
            .lock()
            .unwrap();
        panic!("simulate failure while updating Tx");
    });
    assert!(poisoned.join().is_err());
    assert_frame_error(&tx, Some(&ROUND), &P, 6);
    assert_closed(&tx);
}

#[test]
fn tickets_are_one_shot_and_cannot_revive_or_shorten_a_new_round() {
    let s = host(A);
    let tx = s.bind(A, true).unwrap();
    let (lost, empty) = begin(&s, ROUND);
    assert_eq!(empty, V::Array(vec![V::Null]));
    assert!(!tx.permitted());
    TIME.set(SECOND);
    let (retry, again) = begin(&s, ROUND);
    assert_eq!(again, empty);
    let finish = |ticket, ttl| s.finish(ROUND, ticket, ttl, 1000, &empty);
    assert!(finish(lost, 3000).is_err());
    TIME.set(4 * SECOND);
    assert!(finish(retry, 3000).is_err());
    let (fresh, _) = begin(&s, ROUND);
    TIME.set(5 * SECOND);
    finish(fresh, 3000).unwrap();
    assert!(finish(fresh, 3000).is_err());
    assert_eq!(
        s.book.read().unwrap().active.as_ref().unwrap().grant,
        Some(7 * SECOND)
    );
    let (_, receipt) = tx.process(&P, &mut [0; 33]).unwrap();
    let (bad, _) = begin(&s, ROUND);
    assert!(s.finish(ROUND, bad, 3000, 1000, &V::Array(vec![])).is_err());
    assert!(finish(bad, 3000).is_err());
    let (short, _) = begin(&s, ROUND);
    finish(short, 500).unwrap();
    let (late, _) = begin(&s, ROUND);
    TIME.set(5500 * MS);
    assert!(!tx.valid(receipt));
    assert!(finish(late, 3000).is_err());
    assert!(s.begin(ROUND, 0).is_err());
    s.activate(round(A, [9; 32], 4), None, TIME.get() + SECOND)
        .unwrap();
    grant(&s, [9; 32]);
    assert!(finish(late, 3000).is_err());
    assert!(s.book.read().unwrap().old.is_none());
    assert!(!tx.permitted());
}
fn incoming(seq: u64, echo: u64, next: u32, state: u8) -> V {
    let packet = Report {
        seq,
        echo,
        next,
        state,
    }
    .encode(&Secret::synthetic(&A), &[3; 48], &A, &B)
    .unwrap();
    V::Array(vec![V::Bytes(packet)])
}

fn finish_one(s: &Session, ticket: Id, ttl: u64, packets: &V) -> V {
    let reply = decode(&s.finish(ROUND, ticket, ttl, 1000, packets).unwrap()).unwrap();
    let [states, reserved, retired] = fields(&reply).unwrap();
    assert_eq!(*reserved, V::Bool(false));
    assert_eq!(*retired, V::Array(vec![]));
    fields::<1>(states).unwrap()[0].clone()
}

#[test]
fn progress_prunes_while_muted_and_media_survives_missing_or_delayed_echo() {
    let (tx, rx) = pair();
    let s = &rx.session;
    s.intent(false, false).unwrap();
    let first = send(&tx);
    for _ in 0..39 {
        send(&tx);
    }
    let (ticket, _) = begin(s, ROUND);
    assert_eq!(finish_one(s, ticket, 3000, &incoming(1, 0, 40, 0)), V::Null);
    {
        let book = s.book.read().unwrap();
        let rx = book.active.as_ref().unwrap().rx[&A].lock().unwrap();
        assert_eq!(rx.tree.next, 40);
        assert_eq!(
            rx.tree.inspect(),
            (8..40).map(|n| (n, 500 * MS)).collect::<Vec<_>>()
        );
    }
    TIME.set(500 * MS);
    s.expire().unwrap();
    s.intent(true, true).unwrap();
    assert!(matches!(
        rx.process(&first, &mut [0; 3]),
        Err(Failure::Stale)
    ));

    // Keep renewing permits without any peer reports, well past both old cutoffs.
    for n in 1..=30 {
        TIME.set(n * SECOND);
        grant(s, ROUND);
        grant(&tx.session, ROUND);
        assert!(rx.permitted());
        if n == 10 || n == 30 {
            transform(&rx, &send(&tx), &mut [0; 3]);
        }
    }
    let skipped = send(&tx);
    for _ in 0..39 {
        send(&tx);
    }
    let last = send(&tx);
    let (ticket, _) = begin(s, ROUND);
    // Local sequence 26 was sent at 25s and is just outside the UI window.
    assert_eq!(
        finish_one(s, ticket, 3000, &incoming(2, 26, 83, 4)),
        V::Null
    );
    assert!(matches!(
        rx.process(&skipped, &mut [0; 3]),
        Err(Failure::Stale)
    ));
    transform(&rx, &last, &mut [0; 3]);
    let (_, wire) = begin(s, ROUND);
    let p = Report::decode(
        &Secret::synthetic(&B),
        &[3; 48],
        &B,
        &A,
        bytes(&fields::<1>(&wire).unwrap()[0]).unwrap(),
    )
    .unwrap();
    assert_eq!(p.echo, 2);
    assert!(rx.permitted());
}

#[test]
fn authenticated_progress_and_ui_have_independent_limits() {
    let (tx, rx) = pair();
    let s = &rx.session;
    let (ticket, _) = begin(s, ROUND);
    TIME.set(500 * MS);
    assert_eq!(
        finish_one(s, ticket, 1800, &incoming(1, 1, 1, 4)),
        V::Array(vec![4.into(), 1300.into()])
    );
    let first = send(&tx);
    transform(&rx, &first, &mut [0; 3]);
    let mut forged = incoming(2, 1, END, 1);
    if let V::Bytes(wire) = &mut forged.as_array_mut().unwrap()[0] {
        wire[36] ^= 1;
    }
    let wrong_direction = Report {
        seq: 2,
        echo: 1,
        next: END,
        state: 1,
    }
    .encode(&Secret::synthetic(&A), &[3; 48], &B, &A)
    .unwrap();
    TIME.set(SECOND);
    for rejected in [
        forged,
        V::Array(vec![b(wrong_direction)]),
        incoming(1, 1, END, 1),
        incoming(2, 1, 0, 1),
    ] {
        let (ticket, _) = begin(s, ROUND);
        assert_eq!(
            finish_one(s, ticket, 3000, &rejected),
            V::Array(vec![4.into(), 800.into()])
        );
    }
    transform(&rx, &send(&tx), &mut [0; 3]);
    let (ticket, _) = begin(s, ROUND);
    assert_eq!(
        finish_one(s, ticket, 3000, &incoming(2, 1, 1, 2)),
        V::Array(vec![2.into(), 3000.into()])
    );
    let (ticket, _) = begin(s, ROUND);
    assert_eq!(
        finish_one(s, ticket, 3000, &V::Array(vec![V::Null])),
        V::Null
    );
    assert!(rx.permitted());
    assert!(matches!(
        rx.process(&first, &mut [0; 3]),
        Err(Failure::Stale)
    ));
}

#[test]
fn progress_work_cannot_renew_a_permit_that_expired_during_commit() {
    let (_, rx) = pair();
    TIME.set(2 * SECOND);
    let (ticket, _) = begin(&rx.session, ROUND);
    ON_READ.set(Some((3, Box::new(|| TIME.set(3 * SECOND)))));
    assert!(
        rx.session
            .finish(ROUND, ticket, 3000, 1000, &incoming(1, 0, 3000, 4))
            .is_err()
    );
    assert!(!rx.permitted());
    assert!(rx.session.book.read().unwrap().active.is_none());
}

#[test]
fn ambiguous_overlap_commits_neither_and_valid_overlap_does_not_spend_failure_budget() {
    let (tx, rx) = pair();
    let s = &rx.session;
    // Only internal tests can put identical material in two rounds.
    s.activate(round(B, [8; 32], 3), Some(ROUND), TIME.get() + SECOND)
        .unwrap();
    grant(s, [8; 32]);
    let w = send(&tx);
    let mut out = [0; 3];
    assert!(matches!(rx.process(&w, &mut out), Err(Failure::Auth)));
    assert_eq!(out, [0; 3]);
    for r in [&s.book.read().unwrap().active, &s.book.read().unwrap().old] {
        let guard = r.as_ref().unwrap().rx[&A].lock().unwrap();
        assert!(guard.plain.iter().all(|byte| *byte == 0));
        let t = &guard.tree;
        assert_eq!(t.next, 0);
        assert!(t.inspect().is_empty());
    }
    TIME.set(SECOND);
    s.expire().unwrap();
    rx.process(&w, &mut out).unwrap();
    s.activate(round(B, [9; 32], 4), Some([8; 32]), TIME.get() + SECOND)
        .unwrap();
    tx.session
        .activate(round(A, [9; 32], 4), Some(ROUND), TIME.get() + SECOND)
        .unwrap();
    for session in [s, &tx.session] {
        grant(session, [9; 32]);
    }
    for _ in 0..100 {
        rx.process(&send(&tx), &mut out).unwrap();
    }
    let book = s.book.read().unwrap();
    let prev = book.old.as_ref().unwrap();
    assert!(prev.tx.is_none() && prev.rx[&A].lock().unwrap().channel.is_none());
}
#[test]
fn terminal_sender_stops_and_reports_full_width() {
    let (tx, _) = pair();
    {
        let book = tx.session.book.read().unwrap();
        let mut tree = book
            .active
            .as_ref()
            .unwrap()
            .tx
            .as_ref()
            .unwrap()
            .lock()
            .unwrap();
        tree.trial(END - 2, 0).unwrap();
        tree.commit(END - 2, 0, false, false);
    }
    assert_eq!(&send(&tx)[19..21], &[255, 255]);
    assert!(matches!(
        tx.process(&P, &mut [0; 33]),
        Err(Failure::TxExhausted)
    ));
    assert_frame_error(&tx, Some(&ROUND), &P, 5);
    assert_eq!(report(&tx.session).next, END);
    let (ticket, _) = begin(&tx.session, ROUND);
    let result = decode(
        &tx.session
            .finish(ROUND, ticket, 3000, 1000, &V::Array(vec![V::Null]))
            .unwrap(),
    )
    .unwrap();
    assert_eq!(
        result,
        V::Array(vec![
            V::Array(vec![V::Null]),
            V::Bool(false),
            V::Array(vec![])
        ])
    );
    assert!(!tx.permitted());
    assert!(tx.session.bind(B, false).unwrap().permitted());
    let new = [8; 32];
    tx.session
        .activate(round(A, new, 4), Some(ROUND), 0)
        .unwrap();
    grant(&tx.session, new);
    assert_eq!(&send(&tx)[19..21], &[0, 0]);
}
#[test]
fn terminal_status_retransmits_only_that_ciphertext_and_keeps_permits() {
    let hosts = group(3);
    let s = &hosts[0];
    {
        let book = s.book.read().unwrap();
        let mut rx = book.active.as_ref().unwrap().rx[&B].lock().unwrap();
        rx.channel
            .as_mut()
            .unwrap()
            .fresh
            .set_penultimate_sequence();
    }
    let tx = s.bind(A, true).unwrap();
    let rx = hosts[1].bind(A, false).unwrap();
    let (_, first) = begin(s, ROUND);
    let [last, other] = fields(&first).unwrap();
    let p = Report::decode(
        &Secret::synthetic(&A),
        &[3; 48],
        &A,
        &B,
        bytes(last).unwrap(),
    )
    .unwrap();
    assert_eq!(p.seq, u64::MAX);
    send(&tx);
    let (_, second) = begin(s, ROUND);
    let [same, newer] = fields(&second).unwrap();
    assert_eq!(last, same);
    assert_ne!(other, newer);
    assert!(boxes(&second, 2, true).is_ok());
    for n in 1..=5 {
        TIME.set(n * SECOND);
        renew_hosts(&hosts, ROUND);
        transform(&rx, &send(&tx), &mut [0; 3]);
    }
    let (_, response) = begin(&hosts[1], ROUND);
    let back = Report::decode(
        &Secret::synthetic(&B),
        &[3; 48],
        &B,
        &A,
        bytes(&fields::<2>(&response).unwrap()[0]).unwrap(),
    )
    .unwrap();
    assert_eq!(back.echo, u64::MAX);
    assert!(back.seq > 1);
}

#[test]
fn sleep_rollback_and_hard_deadlines_fail_closed() {
    let (tx, _) = pair();
    TIME.set(121 * SECOND);
    assert!(!tx.permitted());
    assert!(tx.session.expire().is_err());
    assert!(tx.session.book.read().unwrap().active.is_none());
    let (tx, _) = pair();
    TIME.set(SECOND);
    let (_, receipt) = tx.process(&P, &mut [0; 33]).unwrap();
    TIME.set(SECOND - 1);
    assert!(!tx.valid(receipt));
    TIME.set(SECOND + 1);
    assert!(tx.session.time().is_err());
    assert!(!tx.permitted());
    assert!(tx.session.book.read().unwrap().active.is_none());
    let s = host(A);
    s.auth_begin().unwrap();
    s.auth_finish(180000).unwrap();
    let new = [8; 32];
    let r = round(A, new, 4);
    TIME.set(30 * SECOND);
    s.activate(r, Some(ROUND), 0).unwrap();
    let tx = s.bind(A, true).unwrap();
    TIME.set(119 * SECOND);
    grant(&s, new);
    assert!(tx.permitted());
    TIME.set(120 * SECOND);
    assert!(!tx.permitted());
    s.expire().unwrap();
    assert!(s.book.read().unwrap().active.is_none());
}

#[test]
fn queued_capture_cannot_allocate_from_a_different_round() {
    let (tx, rx) = pair();
    let new = [8; 32];
    let mut out = [0; 33];
    let (_, receipt) = tx.process_for_round(&P, &mut out, Some(&ROUND)).unwrap();
    tx.session
        .activate(round(A, new, 4), Some(ROUND), SECOND)
        .unwrap();
    assert!(!tx.valid(receipt));
    assert!(tx.process_for_round(&P, &mut out, Some(&new)).is_err());
    grant(&tx.session, new);
    assert!(tx.process_for_round(&P, &mut out, Some(&ROUND)).is_err());
    assert_eq!(next(&tx.session), 0);
    tx.process_for_round(&P, &mut out, Some(&new)).unwrap();
    rx.session
        .activate(round(B, new, 4), Some(ROUND), SECOND)
        .unwrap();
    grant(&rx.session, new);
    assert!(rx.process_for_round(&out, &mut [0; 3], Some(&new)).is_err());
    let mut plain = [0; 3];
    rx.process(&out, &mut plain).unwrap();
    assert_eq!(plain, P);
}

#[test]
fn activation_rechecks_the_base_under_the_media_lock() {
    let (tx, _) = pair();
    let s = &tx.session;
    let new = [8; 32];
    for wrong in [None, Some([6; 32])] {
        assert!(s.activate(round(A, new, 4), wrong, 0).is_err());
        assert!(tx.permitted());
    }
    TIME.set(3 * SECOND);
    assert!(s.activate(round(A, new, 4), Some(ROUND), 0).is_err());
    assert!(s.begin(new, 0).is_err());
    assert!(!tx.permitted());
}

#[test]
fn grace_ends_at_the_earliest_bound_even_after_renewal_or_sleep() {
    let new = [8; 32];
    for bound in ["grace", "permit", "authorization", "hard", "sleep"] {
        let (tx, rx) = pair();
        let s = &rx.session;
        let end = 400 * MS;
        match bound {
            "permit" => {
                let (ticket, _) = begin(s, ROUND);
                finish_one(s, ticket, 400, &V::Array(vec![V::Null]));
            }
            "authorization" => {
                s.auth_begin().unwrap();
                s.auth_finish(400).unwrap();
            }
            "hard" => s.book.write().unwrap().active.as_mut().unwrap().hard = end,
            _ => (),
        }
        let grace = if matches!(bound, "grace" | "sleep") {
            end
        } else {
            SECOND
        };
        let (obsolete, _) = begin(s, ROUND);
        let before = send(&tx);
        let at = send(&tx);
        s.activate(round(B, new, 4), Some(ROUND), grace).unwrap();
        assert_eq!(s.expire().unwrap(), (end, Some(new)));
        assert!(s.book.read().unwrap().ticket.is_none());
        s.auth_begin().unwrap();
        s.auth_finish(120000).unwrap();
        let (ticket, boxes) = begin(s, new);
        assert_eq!(boxes, V::Array(vec![V::Null]));
        assert!(s.finish(ROUND, obsolete, 3000, 1000, &boxes).is_err());
        TIME.set(end - 1);
        let (_, receipt) = rx.process(&before, &mut [0; 3]).unwrap();
        assert_eq!(receipt.until, end);
        assert!(rx.valid(receipt));
        if bound == "sleep" {
            TIME.set(2 * SECOND);
        } else {
            s.finish(new, ticket, 3000, 1000, &boxes).unwrap();
            assert!(rx.valid(receipt));
            TIME.set(end);
        }
        // No sweep or incoming event between advancing time and delivery.
        assert!(!rx.valid(receipt), "{bound}");
        assert!(rx.process(&at, &mut [0; 3]).is_err(), "{bound}");
        assert_eq!(rx.permitted(), bound != "sleep");
        s.expire().unwrap();
        assert!(s.book.read().unwrap().old.is_none());
        if bound == "sleep" {
            s.finish(new, ticket, 3000, 1000, &boxes).unwrap();
            assert!(rx.permitted() && !rx.valid(receipt));
        }
    }
}

#[test]
fn two_switches_keep_the_gap_deadline_and_discard_the_oldest_receipts() {
    let (tx, rx) = pair();
    let s = &rx.session;
    let skipped = send(&tx);
    let duplicate = send(&tx);
    let oldest = send(&tx);
    let (_, original) = rx.process(&duplicate, &mut [0; 3]).unwrap();
    TIME.set(400 * MS);
    let second = [8; 32];
    for host in [&tx.session, s] {
        host.activate(round(host.me, second, 4), Some(ROUND), TIME.get() + SECOND)
            .unwrap();
    }
    assert!(!rx.valid(original));
    assert!(rx.process(&duplicate, &mut [0; 3]).is_err());
    TIME.set(500 * MS);
    assert!(rx.process(&skipped, &mut [0; 3]).is_err());
    let (_, delayed) = rx.process(&oldest, &mut [0; 3]).unwrap();
    grant(s, second);
    grant(&tx.session, second);
    let other = s.bind(B, true).unwrap();
    assert!(rx.valid(delayed) && !other.valid(delayed) && !tx.valid(delayed));
    let middle = send(&tx);
    let third = [9; 32];
    s.activate(round(B, third, 5), Some(second), TIME.get() + SECOND)
        .unwrap();
    assert!(!rx.valid(delayed));
    assert_eq!(s.book.read().unwrap().old.as_ref().unwrap().id, second);
    assert!(rx.process(&oldest, &mut [0; 3]).is_err());
    let (_, latest) = rx.process(&middle, &mut [0; 3]).unwrap();
    let replacement = s.bind(A, false).unwrap();
    assert!(!rx.valid(latest) && !replacement.valid(latest));
    assert!(replacement.process(&middle, &mut [0; 3]).is_err());
    assert!(replacement.permitted());
    s.remove_member(A);
    assert!(!replacement.permitted());
    let book = s.book.read().unwrap();
    assert!(book.active.is_none() && book.old.is_none() && book.bindings.is_empty());
}

#[test]
fn no_grace_preserves_intent_but_removal_and_replacement_clear_both_rounds() {
    for replacement in [false, true] {
        let (tx, rx) = pair();
        let s = &rx.session;
        let outgoing = s.bind(B, true).unwrap();
        s.intent(false, true).unwrap();
        let second = [8; 32];
        s.activate(round(B, second, 4), Some(ROUND), 0).unwrap();
        grant(s, second);
        assert!(!outgoing.permitted() && rx.permitted());
        assert!(rx.process(&send(&tx), &mut [0; 3]).is_err());
        let third = [9; 32];
        s.activate(round(B, third, 5), Some(second), SECOND)
            .unwrap();
        grant(s, third);
        assert!(s.book.read().unwrap().old.is_some());
        let mut changed = round(B, [10; 32], 6);
        let direction = changed.rx.remove(&A).unwrap();
        if replacement {
            changed.rx.insert([6; 32], direction);
        }
        assert!(s.activate(changed, Some(third), SECOND).is_err());
        let book = s.book.read().unwrap();
        assert!(book.active.is_none() && book.old.is_none() && book.bindings.is_empty());
        assert!(!book.mic && !book.listen);
    }
}

#[test]
fn in_flight_grace_cannot_cross_revocation_or_final_ffi_expiry() {
    let (tx, rx) = pair();
    let s = &rx.session;
    s.activate(round(B, [8; 32], 4), Some(ROUND), SECOND)
        .unwrap();
    let (_, held) = rx.process(&send(&tx), &mut [0; 3]).unwrap();
    let (start, wait) = std::sync::mpsc::channel();
    let owner = s.clone();
    let revoke = thread::spawn(move || {
        wait.recv().unwrap();
        owner.close();
    });
    let owner = s.clone();
    // The third sample follows authentication, before committing the leaf.
    let wire = send(&tx);
    ON_READ.set(Some((
        3,
        Box::new(move || {
            start.send(()).unwrap();
            while !owner.closed.load(SeqCst) {
                thread::yield_now();
            }
        }),
    )));
    assert_frame_error(&rx, None, &wire, Failure::Denied as i32);
    revoke.join().unwrap();
    assert_closed(&rx);
    assert!(!rx.valid(held));

    let (tx, rx) = pair();
    rx.session
        .activate(round(B, [8; 32], 4), Some(ROUND), SECOND)
        .unwrap();
    // The sixth sample is the final C handoff, after the private copy.
    let wire = send(&tx);
    ON_READ.set(Some((6, Box::new(|| TIME.set(SECOND)))));
    assert_frame_error(&rx, None, &wire, Failure::Denied as i32);
}

#[test]
fn idle_worker_drops_previous_receivers_while_the_new_permit_is_pending() {
    use std::time::{Duration, Instant};
    let room = crate::room::Room::new("idle", [9; 32], A, crate::tests::device(1)).unwrap();
    let s = room.media.clone();
    let _owner = crate::ffi::with_expiry_worker(room);
    s.auth_begin().unwrap();
    s.auth_finish(10000).unwrap();
    let now = s.time().unwrap();
    let mut old = round(A, ROUND, 3);
    old.hard = now + 10 * SECOND;
    s.activate(old, None, 0).unwrap();
    grant(&s, ROUND);
    let retained = s.bind(B, false).unwrap();
    s.intent(false, true).unwrap();
    let mut new = round(A, [8; 32], 4);
    new.hard = now + 10 * SECOND;
    s.activate(new, Some(ROUND), s.time().unwrap() + 200 * MS)
        .unwrap();
    assert!(s.book.read().unwrap().old.is_some());
    let stop = Instant::now() + Duration::from_secs(3);
    while s.book.read().unwrap().old.is_some() {
        assert!(Instant::now() < stop);
        thread::sleep(Duration::from_millis(10));
    }
    assert!(!retained.permitted());
    grant(&s, [8; 32]);
    assert!(retained.permitted());
}

#[test]
fn rejected_packets_in_the_permit_gap_cannot_exhaust_the_new_direction() {
    let (tx, rx) = pair();
    let new = [8; 32];
    let late = send(&tx);
    for s in [&tx.session, &rx.session] {
        s.activate(round(s.me, new, 4), Some(ROUND), SECOND)
            .unwrap();
    }
    grant(&tx.session, new);
    for _ in 0..64 {
        assert_frame_error(&rx, None, &send(&tx), Failure::Auth as i32);
    }
    assert_frame_error(&rx, None, &late, Failure::Busy as i32);
    grant(&rx.session, new);
    transform(&rx, &send(&tx), &mut [0; 3]);
    transform(&rx, &late, &mut [0; 3]);
}

#[test]
fn idle_worker_erases_without_a_followup_call_or_handle_release() {
    use std::time::{Duration, Instant};
    let room = crate::room::Room::new("idle", [9; 32], A, crate::tests::device(1)).unwrap();
    let s = room.media.clone();
    let _owner = crate::ffi::with_expiry_worker(room);
    let now = s.time().unwrap();
    s.auth_begin().unwrap();
    s.auth_finish(10000).unwrap();
    let mut r = round(A, ROUND, 3);
    r.hard = now + 10 * SECOND;
    r.ready(now);
    s.activate(r, None, 0).unwrap();
    let (ticket, _) = begin(&s, ROUND);
    s.finish(ROUND, ticket, 1200, 1000, &V::Array(vec![V::Null]))
        .unwrap();
    let retained = s.bind(B, false).unwrap();
    let skipped_at = s.time().unwrap();
    {
        let book = s.book.read().unwrap();
        let mut rx = book.active.as_ref().unwrap().rx[&B].lock().unwrap();
        rx.tree.progress(80, skipped_at);
        assert_eq!(rx.tree.inspect().len(), 32);
        s.notify();
    }
    // Observe only the fields. Neither poll calls expire or processes media.
    let stop = Instant::now() + Duration::from_secs(4);
    let mut saw_empty_cache = false;
    while Instant::now() < stop {
        {
            let book = s.book.read().unwrap();
            let Some(r) = &book.active else { break };
            let rx = r.rx[&B].lock().unwrap();
            saw_empty_cache |= rx.tree.inspect().is_empty();
        }
        thread::sleep(Duration::from_millis(10));
    }
    assert!(saw_empty_cache);
    assert!(s.book.read().unwrap().active.is_none());
    assert_eq!(retained.token.load(SeqCst), 0);
}

// Aggregate only. Exercise the public C handoff, including output lease checks.
fn transform(binding: &Binding, input: &[u8], output: &mut [u8]) -> u128 {
    let mut n = 0;
    let mut receipt = Receipt::default();
    let round = binding.tx().then(|| {
        binding
            .session
            .book
            .read()
            .unwrap()
            .active
            .as_ref()
            .unwrap()
            .id
    });
    let start = std::time::Instant::now();
    // SAFETY: the borrow holds the binding live and slices are disjoint.
    unsafe {
        assert_eq!(
            chirp_voice_frame(
                binding,
                round.as_ref().map_or(ptr::null(), ptr::from_ref),
                input.as_ptr(),
                input.len(),
                output.as_mut_ptr(),
                output.len(),
                &mut n,
                &mut receipt
            ),
            0
        );
        assert_eq!(chirp_voice_valid(binding, receipt), 1);
    }
    assert_eq!(n, output.len());
    start.elapsed().as_nanos()
}
fn stats(name: &str, mut ns: Vec<u128>) {
    ns.sort_unstable();
    eprintln!(
        "{name} n={} mean/p99/max ns={}/{}/{}",
        ns.len(),
        ns.iter().sum::<u128>() / ns.len() as u128,
        ns[ns.len() * 99 / 100],
        ns.last().unwrap()
    );
}
fn renew_hosts(hosts: &[Arc<Session>], round: Id) {
    let requests: Vec<_> = hosts.iter().map(|s| begin(s, round)).collect();
    for (i, s) in hosts.iter().enumerate() {
        let inbox = V::Array(
            requests
                .iter()
                .enumerate()
                .filter(|(j, _)| *j != i)
                .map(|(j, (_, row))| row.as_array().unwrap()[i - usize::from(j < i)].clone())
                .collect(),
        );
        let result = decode(&s.finish(round, requests[i].0, 3000, 1000, &inbox).unwrap()).unwrap();
        assert_eq!(
            result,
            V::Array(vec![
                V::Array(vec![V::Null; hosts.len() - 1]),
                V::Bool(false),
                V::Array(vec![])
            ])
        );
    }
}
fn group(size: usize) -> Vec<Arc<Session>> {
    TIME.set(0);
    let ids: Vec<_> = (1..=size as u8).map(|i| [i; 32]).collect();
    let hosts: Vec<_> = ids
        .iter()
        .map(|&me| {
            let s = Session::new(me, clock);
            s.auth_begin().unwrap();
            s.auth_finish(120000).unwrap();
            let mut r = MediaRound::new(ROUND, [3; 48], 120 * SECOND);
            for &id in &ids {
                let keys = (id != me).then(|| Pair {
                    send: Zeroizing::new(me),
                    recv: Zeroizing::new(id),
                });
                r.add(id, &id, keys);
            }
            s.activate(r, None, 0).unwrap();
            s.intent(true, true).unwrap();
            s
        })
        .collect();
    renew_hosts(&hosts, ROUND);
    hosts
}
#[test]
fn synthetic_delivery() {
    let long = std::env::var_os("CHIRP_VOICE_BENCH").is_some();
    let batches = if long { 1500 } else { 8 };
    let p = [248u8; 60];
    for (size, talkers) in [(2, 2), (5, 1), (5, 5), (10, 2), (10, 10)] {
        let hosts = group(size);
        let paths: Vec<_> = hosts
            .iter()
            .map(|s| {
                (
                    s.bind(s.me, true).unwrap(),
                    hosts
                        .iter()
                        .filter(|h| h.me != s.me)
                        .map(|h| h.bind(s.me, false).unwrap())
                        .collect::<Vec<_>>(),
                )
            })
            .collect();
        let mut up = vec![];
        let mut down = vec![];
        for i in 0..batches {
            TIME.set(i as u64 * 20 * MS);
            if i % 50 == 0 {
                renew_hosts(&hosts, ROUND)
            }
            for j in 0..talkers {
                let (tx, receivers) = &paths[(j + i / 50) % size];
                let mut wire = [0; 90];
                up.push(transform(tx, &p, &mut wire));
                for rx in receivers {
                    let mut plain = [0; 60];
                    down.push(transform(rx, &wire, &mut plain));
                    assert_eq!(plain, p);
                }
            }
        }
        eprintln!(
            "members={size} simultaneous_sources={talkers} input=60 uplink_bytes={} downlink_bytes={}",
            90 * up.len(),
            90 * down.len()
        );
        stats("tx", up);
        stats("rx", down);
    }
    // Nine concurrent callbacks on one host. Repeat across large gaps,
    // while the immediately previous round is still eligible. The synthetic
    // clock is held fixed for the timing sample, not for the lease tests.
    for jump in [false, true] {
        let hosts = group(10);
        let count = if long { 300 } else { 3 };
        let mut paths = vec![];
        for h in &hosts[1..] {
            paths.push((
                h.bind(h.me, true).unwrap(),
                hosts[0].bind(h.me, false).unwrap(),
            ));
        }
        if jump {
            for s in &hosts {
                let mut r = MediaRound::new([8; 32], [4; 48], 120 * SECOND);
                for h in &hosts {
                    r.add(
                        h.me,
                        &h.me,
                        (h.me != s.me).then(|| Pair {
                            send: Zeroizing::new(s.me),
                            recv: Zeroizing::new(h.me),
                        }),
                    );
                }
                s.activate(r, Some(ROUND), SECOND).unwrap();
            }
            renew_hosts(&hosts, [8; 32]);
        }
        let prepared: Vec<_> = paths
            .into_iter()
            .map(|(tx, rx)| {
                let packets: Vec<_> = (0..count)
                    .map(|_| {
                        let mut w = [0; 90];
                        if jump {
                            for _ in 0..100 {
                                tx.process(&p, &mut w).unwrap();
                            }
                        }
                        transform(&tx, &p, &mut w);
                        w
                    })
                    .collect();
                (rx, packets)
            })
            .collect();
        let barrier = Arc::new(Barrier::new(9));
        let jobs: Vec<_> = prepared
            .into_iter()
            .map(|(rx, packets)| {
                let gate = barrier.clone();
                thread::spawn(move || {
                    packets
                        .iter()
                        .map(|w| {
                            let mut out = [0; 60];
                            gate.wait();
                            let ns = transform(&rx, w, &mut out);
                            assert_eq!(out, p);
                            ns
                        })
                        .collect::<Vec<_>>()
                })
            })
            .collect();
        let times = jobs.into_iter().flat_map(|j| j.join().unwrap()).collect();
        stats(
            if jump {
                "nine concurrent +100 and overlap"
            } else {
                "nine concurrent sequential"
            },
            times,
        );
    }
    for loss in [0, 1, 5, 10, 100] {
        let hosts = group(2);
        let tx = hosts[0].bind(A, true).unwrap();
        let rx = hosts[1].bind(A, false).unwrap();
        let mut seed = 0xdaf1_2026u32;
        let (mut lost, mut delivered, mut duplicate) = (0, 0, 0);
        let mut held: Option<[u8; 90]> = None;
        let mut last_delivery = None;
        let mut largest_gap = 0;
        let mut play = |w: &[u8]| {
            let mut plain = [0; 60];
            transform(&rx, w, &mut plain);
            assert_eq!(plain, p);
            delivered += 1;
            let now = TIME.get();
            if let Some(last) = last_delivery.replace(now) {
                largest_gap = largest_gap.max(now - last);
            }
            assert!(rx.process(w, &mut plain).is_err());
            duplicate += 1;
        };
        let count = if long { 1000 } else { 150 };
        for i in 0..count {
            TIME.set(i as u64 * 20 * MS);
            if i % 50 == 0 {
                renew_hosts(&hosts, ROUND)
            }
            let previous = held.take();
            let mut w = [0; 90];
            transform(&tx, &p, &mut w);
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            if if loss == 100 {
                (25..125).contains(&i)
            } else {
                seed % 100 < loss
            } {
                lost += 1;
            } else if i % 13 == 1 && i + 1 < count {
                // Generate the next packet at its normal time. Swap delivery
                // immediately below on the following iteration.
                held = Some(w);
            } else {
                play(&w)
            }
            if let Some(old) = previous {
                play(&old)
            }
        }
        if let Some(w) = held {
            play(&w)
        }
        assert_eq!(delivered + lost, count);
        eprintln!(
            "loss_case={loss} (100=2s burst) sent={count} lost={lost} delivered={delivered} duplicates_rejected={duplicate} max_delivery_gap_ms={}",
            largest_gap / MS
        );
    }
}

#[test]
fn encoded_size_extremes_and_authentication_budget() {
    let (tx, rx) = pair();
    for n in [1, 4096] {
        let p = vec![248; n];
        let mut w = vec![0; n + 30];
        transform(&tx, &p, &mut w);
        let mut out = vec![0; n];
        transform(&rx, &w, &mut out);
        assert_eq!(out, p);
    }
    assert!(tx.process(&[1; 4097], &mut [0; 4127]).is_err());
    assert_eq!(next(&tx.session), 2);
    let good = send(&tx);
    let mut bad = good;
    bad[0] ^= 1;
    let mut out = [0; 3];
    for _ in 0..64 {
        assert!(matches!(rx.process(&bad, &mut out), Err(Failure::Auth)));
    }
    assert!(matches!(rx.process(&good, &mut out), Err(Failure::Busy)));
    assert_eq!(out, [0; 3]);
    TIME.set(SECOND);
    transform(&rx, &good, &mut out);
    assert_eq!(out, P);
}
