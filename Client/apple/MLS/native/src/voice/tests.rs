use super::*;
use progress::*;
use serde_json::Value as J;
use tree::Tree;
fn vectors() -> J {
    serde_json::from_str(include_str!(
        "../../../../../../docs/voice-frame-ratchet-vectors.json"
    ))
    .unwrap()
}
fn states() -> J {
    serde_json::from_str(include_str!(
        "../../../../../../docs/voice-frame-state-vectors.json"
    ))
    .unwrap()
}
fn list(v: &J) -> &[J] {
    v.as_array().unwrap()
}
fn n(v: &J) -> u64 {
    v.as_u64().unwrap()
}
fn hex(v: &J) -> Vec<u8> {
    let s = v.as_str().unwrap();
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap())
        .collect()
}
fn h<const N: usize>(v: &J) -> [u8; N] {
    fixed(&hex(v)).unwrap()
}

#[test]
fn secret_slots_wipe_and_cannot_be_cloned_or_formatted() {
    fn wipes<T: Zeroize + zeroize::ZeroizeOnDrop>() {}
    wipes::<Secret>();
    // Inference becomes ambiguous if Secret gains Clone (required for Copy)
    // or Debug. This check needs no additional dependency.
    trait Check<T> {
        fn unique() {}
    }
    impl<T> Check<()> for T {}
    impl<T: Clone> Check<u8> for T {}
    impl<T: std::fmt::Debug> Check<u16> for T {}
    <Secret as Check<_>>::unique();
    let mut key = Secret::synthetic(&[42; 32]);
    key.zeroize();
    assert!(key.bytes() == [0; 32]);
}

#[test]
fn join_and_boxes() {
    let v = states();
    assert_eq!(v["profile"], PROFILE);
    for j in list(&v["join_contexts"]) {
        let m: Roster = list(&j["members"])
            .iter()
            .map(|x| {
                (
                    h(&x["entry_hex"]),
                    (h(&x["device_id_hex"]), h(&x["verified_cert_hash_hex"])),
                )
            })
            .collect();
        let site = identity::Site::new(
            &hex(&j["sid_hex"]),
            j["origin"].as_str().unwrap().as_bytes(),
        )
        .unwrap();
        let d = join_bytes(
            &site,
            j["room_id"].as_str().unwrap(),
            h(&j["session_hex"]),
            h(&j["candidate_id_hex"]),
            &m,
        );
        assert_eq!(d, hex(&j["expected_join_cbor_hex"]));
        let digest = hash(&[&d]);
        assert_eq!(digest, h(&j["expected_j_hex"]));
        assert_eq!(*m.keys().next().unwrap(), h(&j["creator_entry_hex"]));
        assert_eq!(
            array(m.values().map(|(_, f)| b(f)).collect::<Vec<_>>()),
            hex(&j["expected_roster_cbor_hex"])
        );
    }
    for a in list(&v["audio_boxes"]) {
        let d = decode(&hex(&a["field_value_cbor_hex"])).unwrap();
        assert_eq!(
            boxes(&d, n(&a["peer_count"]) as usize, a["kind"] == "request").is_ok(),
            a["accept_shape"],
            "{}",
            a["id"]
        );
    }
}
#[test]
fn media_and_control_bytes() {
    let v = vectors();
    assert_eq!(v["profile"], PROFILE);
    let mut count = 0;
    for case in list(&v["cases"]) {
        let c = h(&case["confirmation_hex"]);
        let s = h(&case["sender_entry_hex"]);
        for f in list(&case["frames"]) {
            let mut t = Tree::new(c, s, &hex(&case["content_export_hex"]));
            assert!(t.root() == hex(&case["root_hex"]));
            let i = n(&f["n"]) as u32;
            let iv = h(&f["nonce_hex"]);
            let p = hex(&f["encoded_hex"]);
            let k = t.trial(i, 0).unwrap();
            assert!(k.bytes() == hex(&f["frame_key_hex"]));
            let mut wire = vec![0; p.len() + 30];
            frame::seal(k, &c, &s, i, iv, &p, &mut wire).unwrap();
            assert_eq!(wire, hex(&f["wire_hex"]));
            assert_eq!(&wire[1..p.len()], hex(&f["ciphertext_hex"]));
            assert_eq!(&wire[p.len()..p.len() + 16], hex(&f["gcm_tag_hex"]));
            assert_eq!(
                frame::aad(&c, &s, p[0], &wire[p.len() + 16..]).as_slice(),
                hex(&f["aad_hex"])
            );
            let mut out = vec![0; p.len()];
            frame::open(k, &c, &s, &wire, &mut out).unwrap();
            assert_eq!(p, out);
            count += 1;
        }
    }
    assert_eq!(count, 12);
    let g = &v["control"];
    let case = &v["cases"][n(&g["case_index"]) as usize];
    let c = h(&case["confirmation_hex"]);
    let s = h(&case["sender_entry_hex"]);
    let r = h(&g["recipient_entry_hex"]);
    let pair = hex(&g["ordinary_pair_direction_hex"]);
    assert_eq!(
        &mac(&pair, &[b"round_ready", &c, &s, &r])[..32],
        hex(&g["ready_tag_hex"])
    );
    let derived = status_key(&hex(&g["status_export_hex"]), &pair, &c, &s, &r);
    let key = Secret::synthetic(derived.as_ref());
    assert!(key.bytes() == hex(&g["status_key_hex"]));
    assert_eq!(list(&g["boxes"]).len(), 3);
    for x in list(&g["boxes"]) {
        let report = Report {
            seq: n(&x["status_seq"]),
            echo: n(&x["echo"]),
            next: n(&x["sent_next"]) as u32,
            state: n(&x["state"]) as u8,
        };
        let wire = report.encode(&key, &c, &s, &r).unwrap();
        assert_eq!(wire, hex(&x["box_hex"]));
        assert_eq!(Report::decode(&key, &c, &s, &r, &wire).unwrap(), report);
        for i in 0..wire.len() {
            let mut bad = wire.clone();
            bad[i] ^= 1;
            assert!(Report::decode(&key, &c, &s, &r, &bad).is_err());
        }
        assert!(Report::decode(&key, &c, &r, &s, &wire).is_err());
    }
}
#[test]
fn state_traces() {
    let v = states();
    let mut steps = 0;
    for trace in list(&v["receive_model"]["traces"]) {
        let mut t = Tree::new([1; 48], [2; 32], &[3; 32]);
        for step in list(&trace["steps"]) {
            let now = n(&step[0]) * MS;
            let i = step[2].as_u64().unwrap_or_default() as u32;
            t.expire(now);
            let result = match step[1].as_str().unwrap() {
                "tick" => "expire",
                "progress" => {
                    if t.progress(i, now) {
                        "advance"
                    } else {
                        "unchanged"
                    }
                }
                event => {
                    if t.trial(i, now).is_some() && event == "media" {
                        t.commit(i, now, true, false);
                        "deliver"
                    } else {
                        t.cancel();
                        "drop"
                    }
                }
            };
            assert_eq!(result, step[3]);
            assert_eq!(t.next as u64, n(&step[4]));
            let mut cache = vec![];
            for span in list(&step[5]) {
                for i in n(&span[0])..n(&span[1]) {
                    cache.push((i as u32, n(&span[2]) * MS));
                }
            }
            assert_eq!(t.inspect(), cache, "{step}");
            steps += 1;
        }
    }
    for trace in list(&v["freshness_model"]["traces"]) {
        let mut f = Fresh::default();
        let mut tree = Tree::new([1; 48], [2; 32], &[3; 32]);
        for step in list(&trace["steps"]) {
            let now = n(&step[0]) * MS;
            f.expire(now);
            tree.expire(now);
            match step[1].as_str().unwrap() {
                "local_send" => assert_eq!(f.send(now).unwrap(), n(&step[2])),
                "report" => {
                    let x = &step[2];
                    let p = Report {
                        seq: n(&x[0]),
                        echo: n(&x[1]),
                        next: n(&x[2]) as u32,
                        state: n(&x[3]) as u8,
                    };
                    if let Some(next) = f.receive(p, now, n(&x[4]) * MS) {
                        tree.progress(next, now);
                    }
                }
                "tick" => (),
                _ => unreachable!(),
            }
            assert_eq!(f.received, n(&step[3]), "{step}");
            assert_eq!(u64::from(tree.next), n(&step[4]), "{step}");
            assert!(tree.inspect().len() <= 32);
            let ui = step[5].as_array().map(|x| (n(&x[0]) as u8, n(&x[1]) * MS));
            assert_eq!(f.visible, ui, "{step}");
            steps += 1;
        }
    }
    assert_eq!(steps, 54);
}

// Independent set model. No subtree arithmetic or ring slots. Compare every
// boundary and original expiration, including unsuccessful speculative work.
#[derive(Default)]
struct Model {
    next: u32,
    late: std::collections::BTreeMap<u32, u64>,
}
impl Model {
    fn step(&mut self, t: &mut Tree, now: u64, i: u32, op: u32) {
        self.late.retain(|_, d| now < *d);
        t.expire(now);
        let progress = op == 1;
        let eligible = i < END && (i >= self.next || self.late.contains_key(&i));
        if progress {
            assert_eq!(t.progress(i, now), i > self.next && i <= END);
        } else {
            assert_eq!(t.trial(i, now).is_some(), eligible);
            if eligible && op == 0 {
                t.commit(i, now, true, false)
            } else {
                t.cancel()
            }
        }
        if (progress && i > self.next && i <= END) || (op == 0 && eligible && i >= self.next) {
            for k in self.next..i {
                self.late.insert(k, now + 500 * MS);
            }
            self.late.retain(|k, _| *k + 32 >= i);
            self.next = i + u32::from(!progress);
        } else if op == 0 {
            self.late.remove(&i);
        }
        assert_eq!(self.next, t.next);
        assert_eq!(
            t.inspect(),
            self.late.iter().map(|(&i, &d)| (i, d)).collect::<Vec<_>>()
        );
    }
}
#[test]
fn exhaustive_four_leaf_orders_and_mixed_full_depth() {
    // All four-event strings of receipt or progress for a two-level suffix,
    // including repeated, backwards and overlapping requests.
    for mut path in 0..8u32.pow(4) {
        let mut t = Tree::new([1; 48], [2; 32], &[3; 32]);
        let mut model = Model::default();
        for n in 0..4 {
            let op = path % 2;
            model.step(&mut t, n * 200 * MS, path / 2 % 4 + op, op);
            path /= 8;
        }
    }
    let mut seed = 0x426d_7e91_u32;
    let mut now = 0;
    for _ in 0..8 {
        let mut t = Tree::new([1; 48], [2; 32], &[3; 32]);
        let mut model = Model::default();
        while model.next < END {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            now += u64::from(seed % 151) * MS;
            let i = (model.next + ((seed >> 10) % 99))
                .saturating_sub(40)
                .min(END - 1);
            model.step(&mut t, now, i, (seed >> 20) % 3);
        }
        model.step(&mut t, now + 500 * MS, END, 0);
    }
}
#[test]
fn every_leaf_once_and_terminal_late_cache() {
    let mut tx = Tree::new([1; 48], [2; 32], &[3; 32]);
    let mut rx = Tree::new([1; 48], [2; 32], &[3; 32]);
    for i in 0..END {
        let mut k = Secret::default();
        let n = tx.allocate(&mut k).unwrap();
        assert_eq!(n, i);
        assert!(k.bytes() == rx.trial(i, 0).unwrap().bytes());
        rx.commit(i, 0, true, false);
        assert!(tx.inspect().is_empty() && rx.inspect().is_empty());
        assert!(rx.trial(0, 0).is_none() && rx.trial(i, 0).is_none());
    }
    assert!(tx.allocate(&mut Secret::default()).is_none() && rx.trial(END, 0).is_none());
    let mut t = Tree::new([1; 48], [2; 32], &[3; 32]);
    assert!(t.progress(END, 0));
    for i in (END - 32..END).rev() {
        assert!(t.trial(i, 499 * MS).is_some());
        t.commit(i, 499 * MS, true, false);
        assert!(t.trial(i, 499 * MS).is_none());
    }
    assert!(t.inspect().is_empty());
}
#[test]
fn echo_history_is_bounded_and_monotone() {
    let mut f = Fresh::default();
    for i in 1..=9 {
        assert_eq!(f.send(i * MS), Some(i));
    }
    let mut p = Report {
        seq: 1,
        echo: 1,
        next: 10,
        state: 4,
    };
    assert_eq!(f.receive(p, 10 * MS, 4 * SECOND), Some(10)); // evicted
    assert_eq!(f.received, 1);
    assert_eq!(f.visible, None);
    p.seq = 2;
    p.echo = 9;
    p.next = 9;
    assert_eq!(f.receive(p, 10 * MS, 4 * SECOND), None);
    assert_eq!(f.received, 1);
    p.next = 10;
    assert_eq!(f.receive(p, 10 * MS, 4 * SECOND), Some(10));
    assert_eq!(f.visible, Some((4, 3010 * MS)));
    p.seq += 1;
    p.next = END;
    p.state = 0;
    assert_eq!(f.receive(p, SECOND, 4 * SECOND), Some(END));
    assert!(f.visible.is_none());
    p.seq += 1;
    p.echo = 8;
    p.state = 4;
    assert_eq!(f.receive(p, SECOND, 4 * SECOND), Some(END));
    assert_eq!(f.visible, None);
}
