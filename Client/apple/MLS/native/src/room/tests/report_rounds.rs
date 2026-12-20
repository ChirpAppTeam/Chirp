use super::*;

const SEC: u64 = 1_000_000_000;
const MS: u64 = 1_000_000;
thread_local! { static NOW: Cell<u64> = const {Cell::new(0)}; }

fn fixture(n: usize) -> Vec<Room> {
    NOW.set(0);
    let mut group: Vec<_> = (0..n).map(member).collect();
    for room in &mut group {
        room.media = Session::new(room.entry, || Ok(NOW.get()));
    }
    start_all(&mut group);
    pair_missing(&mut group);
    establish(&mut group, 0);
    group
}

fn active(r: &Room) -> Id {
    r.active().as_ref().unwrap().id
}
fn view(r: &Room) -> V {
    let id = active(r);
    decode(&r.media.reports(|book, now| book.view(id, now)).unwrap()).unwrap()
}
fn row(r: &Room, i: usize) -> (u64, Option<u64>, u64, String) {
    let v = view(r);
    let [_, _, list] = fields(&v).unwrap();
    let [rev, mask, remaining, status] = fields(&list.as_array().unwrap()[i]).unwrap();
    (
        num(rev).unwrap(),
        num(mask).ok(),
        num(remaining).unwrap(),
        status.as_text().unwrap().into(),
    )
}
fn set(r: &Room, mask: u16) -> u64 {
    let id = active(r);
    r.media
        .reports(|book, now| book.set(id, mask, now))
        .unwrap()
}

fn verify(group: &mut [Room], stage: &Stage) {
    let (digest, ready, _, boxes) = stage;
    for (i, r) in group.iter_mut().enumerate() {
        r.verify_ready(digest, &incoming(ready, i), &boxes[i])
            .unwrap();
        r.trust_check().unwrap();
    }
}
fn switch(group: &mut [Room], stage: &Stage) {
    let (digest, ready, _, _) = stage;
    commit_group(group, digest, ready);
}
fn full_grant() -> V {
    V::Array(vec![3000.into(), 1000.into()])
}
fn activate_rotation(group: &mut [Room], stage: &Stage, init: &[Vec<u8>]) -> Vec<V> {
    group
        .iter_mut()
        .enumerate()
        .map(|(i, r)| {
            r.begin_switch().unwrap();
            let wire = r
                .rotate_activate(&stage.0, &incoming(&stage.1, i), 1000, &init[i])
                .unwrap();
            decode(&wire).unwrap()
        })
        .collect()
}

// Both directions have independent sequence numbers. Allow the test to
// withhold one row, replay an old one or damage it without touching audio.
fn exchange(group: &[Room], replace: Option<V>) -> Vec<V> {
    let requests: Vec<_> = group
        .iter()
        .map(|r| decode(&r.media.begin(active(r), 2).unwrap()).unwrap())
        .collect();
    let mut inbound = transpose(
        &requests
            .iter()
            .map(|req| fields::<3>(req).unwrap()[2].clone())
            .collect::<Vec<_>>(),
    );
    if let Some(packet) = replace {
        inbound[0] = array([packet]);
    }
    let audio = transpose(
        &requests
            .iter()
            .map(|req| fields::<3>(req).unwrap()[1].clone())
            .collect::<Vec<_>>(),
    );
    for (i, r) in group.iter().enumerate() {
        let ticket = id(&fields::<3>(&requests[i]).unwrap()[0]).unwrap();
        r.media
            .finish_permit(
                active(r),
                ticket,
                3000,
                1000,
                &decode(&audio[i]).unwrap(),
                &decode(&inbound[i]).unwrap(),
            )
            .unwrap();
    }
    inbound
        .iter()
        .map(|wire| decode(wire).unwrap().as_array().unwrap()[0].clone())
        .collect()
}

#[test]
fn rotation_native_anchors_bound_retries_and_ordinary_renewal_cannot_revive_proofs() {
    for (q_wait, a_wait, grant_ms, proof_ms) in
        [(0, 0, 3000, 1000), (5000, 0, 3000, 0), (0, 2000, 0, 0)]
    {
        let mut rooms = fixture(2);
        let staged = stage(&mut rooms, 0);
        for room in &mut rooms {
            room.rotate_challenge().unwrap();
        }
        verify(&mut rooms, &staged);
        NOW.set(q_wait * MS);
        exchange(&rooms, None);
        // The intervening exchange also sends state 2. A different value
        // would (correctly) veto this initial audio independently of its age.
        let init = freeze(&mut rooms, &[2, 2], full_grant());
        NOW.set((q_wait + a_wait) * MS);
        exchange(&rooms, None);
        let retry = freeze(&mut rooms, &[3, 3], full_grant());
        assert_eq!(retry, init);
        let output = activate_rotation(&mut rooms, &staged, &retry);
        let [grant, proof, _] = fields(&output[0]).unwrap();
        assert_eq!(
            (num(grant).unwrap(), num(proof).unwrap()),
            (grant_ms, proof_ms)
        );
        let room = &rooms[0];
        let next = active(room);
        for elapsed in [0, 999, 1000, 1001] {
            NOW.set((q_wait + a_wait + elapsed) * MS);
            let req = decode(&room.media.begin(next, 4).unwrap()).unwrap();
            let token = id(&fields::<3>(&req).unwrap()[0]).unwrap();
            let reply = decode(
                &room
                    .media
                    .finish(next, token, 3000, 1000, &V::Array(vec![V::Null]))
                    .unwrap(),
            )
            .unwrap();
            let left = proof_ms.saturating_sub(elapsed);
            assert_eq!(row(room, 1).2, left);
            let item = if left == 0 {
                V::Null
            } else {
                V::Array(vec![2.into(), left.into()])
            };
            assert_eq!(fields::<3>(&reply).unwrap()[0], V::Array(vec![item]));
        }
        NOW.set((q_wait + a_wait + 4001) * MS);
        assert!(room.media.begin(next, 0).is_err());
    }
}

#[test]
fn snapshot_at_49_sas_at_55_rotation_at_60_and_post_check_race() {
    for (verify_at, update_at, switch_at) in [(60, 55, 60), (49, 55, 60), (49, 50, 51)] {
        let mut r = fixture(2);
        let old = active(&r[0]);
        for s in 0..=48 {
            NOW.set(s * SEC);
            exchange(&r, None);
        }
        start_all(&mut r);
        NOW.set(49 * SEC);
        let staged = stage(&mut r, 0);
        if verify_at == 49 {
            verify(&mut r, &staged);
        }
        let mut previous = V::Null;
        for s in 49..=switch_at {
            NOW.set(s * SEC);
            if s == update_at {
                assert_eq!(set(&r[0], 2), 2);
                assert_eq!(set(&r[1], 1), 2);
            }
            previous = exchange(&r, None)[0].clone();
        }
        assert_eq!(row(&r[0], 1).1, Some(1));
        if verify_at == 60 {
            verify(&mut r, &staged);
        }
        for room in &mut r {
            let sealed = room.trust_ready().unwrap();
            assert_eq!(sealed, staged.3[usize::from(room.entry == entry(0))]);
        }
        let init = freeze(&mut r, &[4, 3], full_grant());
        let installed = activate_rotation(&mut r, &staged, &init);
        for (i, room) in r.iter().enumerate() {
            assert!(room.media.begin(old, 0).is_err());
            assert_eq!(row(room, i), (2, Some(1 << (1 - i)), 0, "local".into()));
            assert_eq!(row(room, 1 - i), (2, Some(1 << i), 1000, "fresh".into()));
            assert_eq!(
                installed[i],
                V::Array(vec![
                    3000.into(),
                    1000.into(),
                    V::Array(vec![(3 + i as u64).into()])
                ])
            );
        }
        let first = exchange(&r, Some(previous));
        assert_eq!(row(&r[0], 1).2, 1000);
        assert_eq!(
            u64::from_be_bytes(fixed(&bytes(&first[1]).unwrap()[..8]).unwrap()),
            1
        );
        exchange(&r, None);
        assert_eq!(row(&r[0], 1), (2, Some(1), 3000, "fresh".into()));
        exchange(&r, None);
        assert_eq!(row(&r[1], 0).1, Some(2));
    }
}

#[test]
fn late_readies_cannot_restart_the_challenge_or_the_permit() {
    for delta in [4999, 5000, 6000] {
        let mut r = fixture(2);
        // Only non-rotate activations can still use the offer challenge.
        for room in &mut r {
            room.retire();
        }
        let staged = stage_rows(&mut r, 0, &[2, 1]);
        NOW.set(delta * MS);
        verify(&mut r, &staged);
        verify(&mut r, &staged);
        switch(&mut r, &staged);
        let expected = if delta < 5000 {
            (Some(1), 1)
        } else {
            (None, 0)
        };
        let (_, mask, ms, _) = row(&r[0], 1);
        assert_eq!((mask, ms), expected);
        exchange(&r, None);
        assert_eq!(row(&r[0], 1).2, expected.1);
        NOW.set((delta + 1) * MS);
        assert_eq!(row(&r[0], 1).3, "pending");
        exchange(&r, None);
        assert_eq!(row(&r[0], 1).3, "fresh");
        let id = active(&r[0]);
        NOW.set((delta + 3001) * MS);
        assert!(r[0].media.reports(|book, t| book.view(id, t)).is_err());
        assert!(r[0].media.begin(id, 0).is_err());
    }
}

#[test]
fn aborted_higher_revision_recovery_and_membership_change() {
    let mut r = fixture(2);
    let old = view(&r[0]);
    let abandoned = stage_rows(&mut r, 0, &[2, 1]);
    let next = r[0].candidate.as_ref().unwrap().id;
    verify(&mut r, &abandoned);
    assert_eq!(view(&r[0]), old);
    for room in &mut r {
        room.discard();
        assert!(
            room.media
                .reports(|book, now| book.set(next, 0, now))
                .is_err()
        );
    }
    assert_eq!(view(&r[0]), old);
    assert_eq!(set(&r[0], 2), 2);
    assert_eq!(set(&r[1], 1), 2);
    exchange(&r, None);
    exchange(&r, None);
    assert_eq!(row(&r[0], 1).0, 2);
    for retire in [false, true, false] {
        if retire {
            for room in &mut r {
                room.retire();
            }
        }
        let s = stage_rows(&mut r, 0, &[2, 1]);
        verify(&mut r, &s);
        switch(&mut r, &s);
        assert_eq!(row(&r[0], 1).0, 2);
        assert_eq!(row(&r[1], 0).0, 2);
        assert_eq!(
            fields::<3>(&view(&r[0])).unwrap()[1],
            fields::<3>(&old).unwrap()[1]
        );
    }
    let mut third = member(2);
    third.media = Session::new(third.entry, || Ok(NOW.get()));
    r.push(third);
    start_all(&mut r);
    assert_eq!(pair_missing(&mut r), 2);
    establish(&mut r, 0);
    assert_eq!(row(&r[0], 1).0, 1);
    r.pop();
    for room in &mut r {
        room.remove(entry(2)).unwrap();
    }
    establish(&mut r, 0);
    let after = view(&r[0]);
    assert_ne!(
        fields::<3>(&after).unwrap()[1],
        fields::<3>(&old).unwrap()[1]
    );
    assert_eq!(row(&r[0], 1).0, 1);
    assert_eq!(row(&r[0], 1).1, Some(0));
}

#[test]
fn replay_and_withholding_do_not_refresh_or_poison_audio() {
    let r = fixture(2);
    set(&r[1], 1);
    exchange(&r, None);
    assert_eq!(row(&r[0], 1), (2, None, 0, "pending".into()));
    let valid = exchange(&r, None)[0].clone();
    assert_eq!(row(&r[0], 1).2, 3000);
    for s in 1..=9 {
        NOW.set(s * SEC);
        let packet = match s {
            1 => valid.clone(),
            2 => {
                let mut wrong = bytes(&valid).unwrap().to_vec();
                wrong[5] ^= 0x80;
                b(wrong)
            }
            _ => V::Null,
        };
        exchange(&r, Some(packet));
        assert_eq!(row(&r[0], 1).2, 3000u64.saturating_sub(s * 1000));
        assert_eq!(row(&r[0], 1).0, 2);
    }
    assert_eq!(row(&r[0], 1).3, "pending");
    exchange(&r, None);
    assert_eq!(row(&r[0], 1).1, Some(1));
    r[0].media.intent(false, true).unwrap();
    r[1].media.intent(true, false).unwrap();
    let rx = r[0].media.bind(entry(1), false).unwrap();
    let tx = r[1].media.bind(entry(1), true).unwrap();
    let mut packet = [0; 32];
    tx.process(&[248, 1], &mut packet).unwrap();
    rx.process(&packet, &mut [0; 2]).unwrap();
    assert!(rx.process(&packet, &mut [0; 2]).is_err());
    r[0].media.auth_begin().unwrap();
    r[0].media.auth_finish(120).unwrap();
    assert_eq!(row(&r[0], 1).2, 120);
    NOW.set(9 * SEC + 120 * MS);
    assert!(!rx.permitted());
    let id = active(&r[0]);
    assert!(r[0].media.reports(|book, t| book.view(id, t)).is_err());
}

#[test]
fn last_old_permit_and_cutover_share_one_commit_boundary() {
    use std::{sync::Barrier, thread};
    let mut r = fixture(2);
    exchange(&r, None);
    for n in 0..8 {
        let old = active(&r[0]);
        let mask = (n % 2) as u16;
        let staged = stage_rows(&mut r, 0, &[0, mask]);
        verify(&mut r, &staged);
        let init = freeze(&mut r, &[0, 0], full_grant());
        let expected = set(&r[1], mask ^ 1);
        let local = decode(&r[0].media.begin(old, 0).unwrap()).unwrap();
        let remote = decode(&r[1].media.begin(old, 0).unwrap()).unwrap();
        let ticket = id(&fields::<3>(&local).unwrap()[0]).unwrap();
        let [_, audio, trust] = fields(&remote).unwrap();
        let media = r[0].media.clone();
        let barrier = Barrier::new(2);
        let committed = thread::scope(|scope| {
            let permit = scope.spawn(|| {
                barrier.wait();
                media
                    .finish_permit(old, ticket, 3000, 1000, audio, trust)
                    .is_ok()
            });
            barrier.wait();
            activate_rotation(&mut r, &staged, &init);
            permit.join().unwrap()
        });
        let remote = row(&r[0], 1);
        if committed {
            assert_eq!(remote, (expected, None, 0, "pending".into()));
        } else {
            assert_eq!(remote.0, expected - 1);
            assert_eq!(remote.1, Some(u64::from(mask)));
        }
        assert!(
            media
                .finish_permit(old, ticket, 3000, 1000, audio, trust)
                .is_err()
        );
        assert!(media.reports(|l, t| l.set(old, 2, t)).is_err());
        assert!(media.reports(|l, t| l.view(old, t)).is_err());
        exchange(&r, None);
        exchange(&r, None);
        assert_eq!(row(&r[0], 1).0, expected);
        assert_eq!(row(&r[0], 1).1, Some(u64::from(mask ^ 1)));
    }
}

#[test]
fn rotation_clock_activation_through_room_operations() {
    let cases: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../../../../internal/testv6/testdata/room-security-v1/rotation-clock.json"
    ))
    .unwrap();
    let cases = cases["activation"].as_array().unwrap();
    assert_eq!(cases.len(), 26);
    for case in cases {
        let name = case["name"].as_str().unwrap();
        let h = 6000;
        let age = |i: usize| case["ages_ms"][i].as_u64().unwrap();
        let (qa, aa, sa) = (age(0), age(1), age(2));
        let auth = case["auth_ms"].as_u64().unwrap_or(30000);
        let hard = case["hard_ms"].as_u64().unwrap_or(108000);
        let base = case["base_ms"].as_u64().unwrap_or(2200);
        let delay = case["delay_ms"].as_u64().unwrap();
        let old_first = case["old_409_ms"].as_i64().is_some_and(|ms| ms < 0);
        let mut rooms = fixture(2);
        let old = active(&rooms[0]);
        let staged = stage(&mut rooms, 0);
        let next = rooms[0].candidate.as_ref().unwrap().id;
        NOW.set((h - qa.max(aa).min(5000)) * MS);
        for room in &mut rooms {
            room.test_call(74, &[&next]).unwrap();
        }
        verify(&mut rooms, &staged);
        NOW.set((h - aa) * MS);
        exchange(&rooms, None);
        let ttl = case["ttl_ms"]
            .as_u64()
            .map_or(V::Null, |ms| V::Array(vec![ms.into(), 1000.into()]));
        let init = freeze(&mut rooms, &[3, 4], ttl);
        let mut value = decode(&init[0]).unwrap();
        let input = value.as_array_mut().unwrap();
        let continuous = case["veto"] != true && case["recovery"] != true;
        input[4..].clone_from_slice(&[
            qa.into(),
            aa.into(),
            sa.into(),
            auth.min(hard).min(3000).into(),
            u8::from(continuous).into(),
        ]);
        let init = encode(&value);
        let tags = incoming(&staged.1, 0);
        let [local, remote] = rooms.as_mut_slice() else {
            unreachable!()
        };
        local
            .staged
            .as_mut()
            .unwrap()
            .media
            .set_hard_for_test((h + hard) * MS);
        NOW.set((h - 15) * MS);
        let s = local.media.clone();
        let request = decode(&s.begin(old, 3).unwrap()).unwrap();
        let token = id(&fields::<3>(&request).unwrap()[0]).unwrap();
        s.finish(old, token, base + 15, 1000, &V::Array(vec![V::Null]))
            .unwrap();
        s.intent(true, true).unwrap();
        let rx = s.bind(remote.entry, false).unwrap();
        let tx = s.bind(local.entry, true).unwrap();
        let (_, receipt) = tx.process(&[1], &mut [0; 31]).unwrap();
        let ticket = decode(&s.begin(old, 4).unwrap()).unwrap();
        let ticket = id(&fields::<3>(&ticket).unwrap()[0]).unwrap();
        remote.media.intent(true, true).unwrap();
        let mut late = [0; 31];
        remote
            .media
            .bind(remote.entry, true)
            .unwrap()
            .process(&[1], &mut late)
            .unwrap();
        if old_first {
            s.suspend(old, true).unwrap();
            assert!(!tx.permitted() && !tx.valid(receipt), "{name}");
        }
        NOW.set(h * MS);
        s.auth_begin().unwrap();
        s.auth_finish(auth).unwrap();
        local.test_call(68, &[&next]).unwrap();
        NOW.set((h + delay / 2) * MS);
        // An already expired authorization may not survive a repeated 68.
        if delay / 2 < auth.min(base).min(hard) {
            local.test_call(68, &[&next]).unwrap();
        }
        NOW.set((h + delay) * MS);
        let grace = 1000u64.saturating_sub(sa).to_be_bytes();
        let args: &[&[u8]] = &[&next, &staged.0, &tags, &grace, &init];
        let result = local.test_call(76, args);
        assert!(!tx.valid(receipt), "{name}");
        if case["result"] == "reject" {
            assert!(
                result.is_err() && !tx.permitted() && !rx.permitted(),
                "{name}"
            );
            assert!(
                local.staged.is_none() && local.candidate.is_none(),
                "{name}"
            );
            continue;
        }
        let expected = |i: usize| case["left_ms"][i].as_u64().unwrap();
        let (grant, proof, old_left) = (expected(0), expected(1), expected(2));
        assert_eq!(
            result.unwrap(),
            array([
                grant.into(),
                proof.into(),
                V::Array(vec![if proof > 0 { 4.into() } else { V::Null }])
            ]),
            "{name}"
        );
        assert_eq!(row(local, 1).2, proof, "{name}");
        assert_eq!(tx.permitted(), grant > 0, "{name}");
        assert!(
            local.test_call(76, args).is_err() && local.test_call(68, &[&next]).is_err(),
            "{name}"
        );
        assert_eq!(active(local), next, "{name}");
        let old_frame = rx.process(&late, &mut [0; 1]);
        if old_left > 0 {
            let (_, old_receipt) = old_frame.unwrap();
            let mut source = [0; 32];
            let mut left = 0;
            assert_eq!(
                unsafe { chirp_voice_valid_source(&*rx, old_receipt, &mut source, &mut left) },
                0
            );
            assert_eq!((source, left), (old, old_left), "{name}");
        } else {
            assert!(old_frame.is_err(), "{name}");
        }
        let request = decode(&s.begin(next, 3).unwrap()).unwrap();
        let [new_ticket, audio, _] = fields(&request).unwrap();
        assert_eq!(
            matches!(fields::<1>(audio).unwrap()[0], V::Null),
            grant == 0,
            "{name}"
        );
        let empty = V::Array(vec![V::Null]);
        assert!(s.finish(old, ticket, 3000, 1000, &empty).is_err());
        s.finish(next, id(new_ticket).unwrap(), 3000, 1000, &empty)
            .unwrap();
        assert!(tx.permitted(), "{name}");
        assert_eq!(row(local, 1).2, proof, "{name}");
    }
}
#[test]
fn mute_between_permit_and_rotation_samples_respects_allocated_sequences() {
    for mute_first in [false, true] {
        let mut rooms = fixture(2);
        for r in &rooms {
            grant(r);
        }
        let old = active(&rooms[0]);
        let staged = stage(&mut rooms, 0);
        verify(&mut rooms, &staged);
        let sender = rooms[1].media.clone();
        let receiver = rooms[0].media.clone();
        let tx = sender.bind(entry(1), true).unwrap();
        let (_, sent) = tx.process(&[1], &mut [0; 31]).unwrap();
        let packet = |s: &Session, state| decode(&s.begin(old, state).unwrap()).unwrap();
        for _ in 0..8 {
            packet(&sender, 4);
        }
        let incoming = packet(&receiver, 4);
        let token = id(&fields::<3>(&incoming).unwrap()[0]).unwrap();
        let mute = || {
            sender.intent(false, true).unwrap();
            assert!(!tx.valid(sent) && !tx.permitted());
            packet(&sender, 3)
        };
        let before = mute_first.then(mute);
        let state = if mute_first { 3 } else { 4 };
        let init = freeze(&mut rooms, &[4, state], full_grant());
        let ninth = before.unwrap_or_else(mute);
        let [_, audio, trust] = fields(&ninth).unwrap();
        let wire = bytes(&fields::<1>(audio).unwrap()[0]).unwrap();
        assert_eq!(&wire[..8], &9u64.to_be_bytes());
        // Receiving seq 9 without an echo gives no visible value. Its mute
        // must still veto the earlier snapshot of seq 8. 75 kept our ticket.
        let reply = decode(
            &receiver
                .finish_permit(old, token, 3000, 1000, audio, trust)
                .unwrap(),
        )
        .unwrap();
        assert_eq!(fields::<3>(&reply).unwrap()[0], V::Array(vec![V::Null]));
        let prior = packet(&receiver, 4);
        let old_ticket = id(&fields::<3>(&prior).unwrap()[0]).unwrap();
        let latest = set(&rooms[0], 2);
        let output = activate_rotation(&mut rooms, &staged, &init);
        let expected = if mute_first { 3.into() } else { V::Null };
        assert_eq!(
            fields::<3>(&output[0]).unwrap()[2],
            V::Array(vec![expected])
        );
        assert_eq!(row(&rooms[0], 0).0, latest);
        assert!(!tx.permitted());
        assert!(
            receiver
                .finish_permit(old, old_ticket, 3000, 1000, audio, trust)
                .is_err()
        );
        let new = active(&rooms[0]);
        let req = decode(&receiver.begin(new, 4).unwrap()).unwrap();
        let [ticket, boxes, _] = fields(&req).unwrap();
        assert_eq!(
            &bytes(&fields::<1>(boxes).unwrap()[0]).unwrap()[..8],
            &1u64.to_be_bytes()
        );
        let empty = V::Array(vec![V::Null]);
        let reply = decode(
            &receiver
                .finish(new, id(ticket).unwrap(), 3000, 1000, &empty)
                .unwrap(),
        )
        .unwrap();
        assert_eq!(
            fields::<3>(&reply).unwrap()[0],
            V::Array(vec![if mute_first {
                V::Array(vec![3.into(), 1000.into()])
            } else {
                V::Null
            }])
        );
    }
}

#[test]
fn rotation_cancellation_conflicting_retry_suspension_and_revocation() {
    let mut rooms = fixture(2);
    exchange(&rooms, None);
    let old = active(&rooms[0]);
    for what in ["discard", "different_q", "suspend"] {
        let staged = stage(&mut rooms, 0);
        verify(&mut rooms, &staged);
        let current = view(&rooms[0]);
        let next = rooms[0].candidate.as_ref().unwrap().id;
        let qs = rooms
            .iter_mut()
            .map(|r| b(r.test_call(74, &[&next]).unwrap()))
            .collect::<Vec<_>>();
        let mut challenges = array(qs);
        let args: &[&[u8]] = &[&next, &challenges, &[4]];
        let sent = rooms[0].test_call(75, args).unwrap();
        let mut other = next;
        other[0] ^= 1;
        for op in [74, 75, 76] {
            assert!(rooms[0].test_call(op, &[&other]).is_err());
        }
        assert_eq!(
            rooms[0].test_call(75, &[&next, &challenges, &[3]]).unwrap(),
            sent
        );
        match what {
            "discard" => {
                rooms[0].test_call(54, &[&next]).unwrap();
            }
            "different_q" => {
                *challenges.last_mut().unwrap() ^= 1;
                assert!(rooms[0].test_call(75, &[&next, &challenges, &[4]]).is_err());
            }
            _ => {
                rooms[0].media.suspend(old, true).unwrap();
                assert!(rooms[0].test_call(75, args).is_err());
            }
        }
        assert!(rooms[0].candidate.is_none() && rooms[0].staged.is_none());
        assert!(rooms[0].test_call(74, &[&next]).is_err());
        assert!(rooms[0].test_call(68, &[&next]).is_err());
        assert_eq!(active(&rooms[0]), old);
        if what != "suspend" {
            assert_eq!(view(&rooms[0]), current);
        }
        rooms[1].discard();
    }
    let mut rooms = fixture(2);
    exchange(&rooms, None);
    let staged = stage(&mut rooms, 0);
    verify(&mut rooms, &staged);
    let init = freeze(&mut rooms, &[4, 3], full_grant());
    let next = rooms[0].candidate.as_ref().unwrap().id;
    rooms[0].test_call(68, &[&next]).unwrap();
    rooms[0].remove(entry(1)).unwrap();
    assert!(
        rooms[0]
            .test_call(
                76,
                &[
                    &next,
                    &staged.0,
                    &incoming(&staged.1, 0),
                    &0u64.to_be_bytes(),
                    &init[0]
                ]
            )
            .is_err()
    );
    assert!(rooms[0].staged.is_none() && rooms[0].active().is_none());
}

#[test]
fn rotation_decision_rejects_bypass_malformed_and_wrong_targets_after_68() {
    for bad in [
        "53",
        "arity",
        "tags",
        "confirmation",
        "grace",
        "trailing",
        "noncanonical",
        "entry",
        "q",
        "slot",
        "grant",
        "continuous",
        "cap",
        "lost_cap",
        "denied",
    ] {
        let mut rooms = fixture(1);
        let old = active(&rooms[0]);
        grant(&rooms[0]);
        let tx = rooms[0].media.bind(entry(0), true).unwrap();
        let mut staged = stage(&mut rooms, 0);
        verify(&mut rooms, &staged);
        let mut init = decode(&freeze(&mut rooms, &[4], full_grant())[0]).unwrap();
        let r = &mut rooms[0];
        let next = r.candidate.as_ref().unwrap().id;
        r.test_call(68, &[&next]).unwrap();
        assert!(r.test_call(76, &[&old]).is_err());
        assert!(tx.permitted());
        let fields = init.as_array_mut().unwrap();
        match bad {
            "entry" => fields[0] = b(entry(1)),
            "q" => fields[1] = b([2; 32]),
            "slot" => fields[2] = V::Array(vec![V::Null]),
            "grant" => fields[3] = V::Array(vec![3000.into(), 999.into()]),
            "continuous" => fields[8] = V::Bool(true),
            "cap" => fields[7] = 0.into(),
            "lost_cap" => {
                fields[3] = V::Null;
                fields[7] = 10.into();
                NOW.set(10 * MS);
            }
            "denied" => r.media.suspend(old, false).unwrap(),
            "confirmation" => staged.0[0] ^= 1,
            _ => (),
        }
        let mut wire = encode(&init);
        if bad == "trailing" {
            wire.push(0);
        }
        if bad == "noncanonical" {
            wire.insert(wire.len() - 1, 0x18);
        }
        let tags = if bad == "tags" { &[1u8][..] } else { &[] };
        let grace = if bad == "grace" { 1001u64 } else { 0 };
        let args: &[&[u8]] = &[&next, &staged.0, tags, &grace.to_be_bytes(), &wire];
        let rejected = match bad {
            "53" => r.test_call(53, &args[..4]),
            "arity" => r.test_call(76, &args[..4]),
            _ => r.test_call(76, args),
        };
        assert!(rejected.is_err() && !tx.permitted(), "{bad}");
        assert!(
            r.active().is_none() && r.staged.is_none() && r.candidate.is_none(),
            "{bad}"
        );
        assert!(r.media.begin(old, 0).is_err() && r.media.begin(next, 0).is_err());
    }
}

#[test]
fn base_without_a_grant_at_freeze_cannot_install_later_or_claim_audio() {
    let mut rooms = fixture(2);
    permit(&rooms[0]);
    let staged = stage(&mut rooms, 0);
    verify(&mut rooms, &staged);
    let init = freeze(&mut rooms, &[4, 3], full_grant());
    permit(&rooms[1]);
    let result = activate_rotation(&mut rooms, &staged, &init);
    assert_eq!(
        result[0],
        V::Array(vec![3000.into(), 1000.into(), V::Array(vec![V::Null])])
    );
    assert_eq!(
        result[1],
        V::Array(vec![0.into(), 0.into(), V::Array(vec![V::Null])])
    );
    permit(&rooms[1]);
    assert_eq!(row(&rooms[1], 0).3, "pending");
}

#[test]
fn rotation_echo_traces_replace_the_initial_proofs_independently() {
    let data: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../../../../internal/testv6/testdata/room-security-v1/rotation-clock.json"
    ))
    .unwrap();
    let traces = data["echo"].as_array().unwrap();
    assert_eq!(traces.len(), 4);
    for case in traces {
        let mut rooms = fixture(2);
        exchange(&rooms, None);
        let staged = stage_rows(&mut rooms, 0, &[2, 1]);
        verify(&mut rooms, &staged);
        let init = freeze(&mut rooms, &[4, 4], full_grant());
        activate_rotation(&mut rooms, &staged, &init);
        let round = active(&rooms[0]);
        let trace = case["trace"].as_array().unwrap();
        let step = |k: usize, col: usize| trace[k][col].as_u64().unwrap();
        // At equal instants, complete the previous flight before issuing a
        // request. The two server arrivals are ordered by sender index.
        let mut events = Vec::new();
        for k in 0..trace.len() {
            for (phase, col) in [(0, 3), (1, 1), (2, 2)] {
                events.push((step(k, col), phase, step(k, 0) as usize, k));
            }
        }
        events.sort();
        let mut first = [None; 2];
        let mut mailbox: [Option<usize>; 2] = [None; 2];
        let mut requests = vec![V::Null; trace.len()];
        let mut replies = vec![None; trace.len()];
        let mut echo = [0; 2];
        for (ms, phase, i, k) in events {
            NOW.set(ms * MS);
            let r = &rooms[i];
            match phase {
                1 => {
                    let request = decode(&r.media.begin(round, 4).unwrap()).unwrap();
                    let [_, audio, trust] = fields(&request).unwrap();
                    for packets in [audio, trust] {
                        let packet = bytes(&fields::<1>(packets).unwrap()[0]).unwrap();
                        assert_eq!(u64::from_be_bytes(fixed(&packet[..8]).unwrap()), step(k, 4));
                    }
                    assert_eq!(echo[i], step(k, 5));
                    requests[k] = request;
                }
                2 => {
                    mailbox[i] = Some(k);
                    replies[k] = mailbox[1 - i];
                }
                _ => {
                    let ticket = id(&fields::<3>(&requests[k]).unwrap()[0]).unwrap();
                    let missing = V::Array(vec![V::Null]);
                    let (audio, trust) = if let Some(j) = replies[k] {
                        assert_eq!((step(j, 4), step(j, 5)), (step(k, 6), step(k, 7)));
                        let [_, a, t] = fields(&requests[j]).unwrap();
                        echo[i] = step(j, 4);
                        (a, t)
                    } else {
                        assert_eq!(step(k, 6), 0);
                        (&missing, &missing)
                    };
                    let result = decode(
                        &r.media
                            .finish_permit(round, ticket, 3000, 1000, audio, trust)
                            .unwrap(),
                    )
                    .unwrap();
                    let [slots, _, _] = fields(&result).unwrap();
                    let [state, left] = fields(&fields::<1>(slots).unwrap()[0]).unwrap();
                    assert_eq!(num(state).unwrap(), 4);
                    let proof = row(r, 1 - i);
                    assert_eq!(proof.3, "fresh");
                    assert_eq!(proof.2, num(left).unwrap());
                    if proof.2 > 1000 {
                        first[i].get_or_insert(ms);
                    } else {
                        assert_eq!(proof.2, 1000 - ms);
                    }
                }
            }
        }
        assert_eq!(
            first,
            [case["first_ms"][0].as_u64(), case["first_ms"][1].as_u64()]
        );
    }
}
