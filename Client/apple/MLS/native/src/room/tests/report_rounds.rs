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
    for (i, r) in group.iter_mut().enumerate() {
        r.begin_switch().unwrap();
        r.activate(digest, &incoming(ready, i), 0).unwrap();
    }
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
        switch(&mut r, &staged);
        for (i, room) in r.iter().enumerate() {
            assert!(room.media.begin(old, 0).is_err());
            assert_eq!(row(room, i), (2, Some(1 << (1 - i)), 0, "local".into()));
            assert_eq!(row(room, 1 - i), (2, None, 0, "pending".into()));
        }
        let first = exchange(&r, Some(previous));
        assert_eq!(row(&r[0], 1).3, "pending");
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
    for n in 0..8 {
        let old = active(&r[0]);
        let mask = (n % 2) as u16;
        let staged = stage_rows(&mut r, 0, &[0, mask]);
        verify(&mut r, &staged);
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
            switch(&mut r, &staged);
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
