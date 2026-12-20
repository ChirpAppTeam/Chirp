use super::*;

// A fixture for the voice-only state machine tests. Real room tests always
// obtain both phases from MLS and pqKK through Room::build.
impl Prepared {
    pub(crate) fn for_audio_test(me: Id, peers: Vec<Id>, id: Id) -> Self {
        let scope = Scope {
            revision: 2,
            rh: [42; 48],
            me: peers.partition_point(|p| *p < me),
            count: peers.len() + 1,
        };
        let mut p = Self::new(scope, 0);
        let key = Zeroizing::new(id);
        let rows = vec![Row { rev: 1, mask: 0 }; scope.count];
        for peer in peers {
            let channel = |a: Id, z: Id| Direction::new(V::Array(vec![b(a), b(z)]), &key, &key);
            p.active.push(Directions {
                send: channel(me, peer),
                recv: channel(peer, me),
            });
        }
        p.verified = Some(Snapshot {
            inbound: [0; 48],
            rows,
        });
        p
    }
    pub(crate) fn scope_for_test(&self) -> Scope {
        self.scope
    }
}

use serde_json::Value as Json;

pub(super) fn unhex(v: &Json) -> Vec<u8> {
    v.as_str()
        .unwrap()
        .as_bytes()
        .as_chunks::<2>()
        .0
        .iter()
        .map(|x| u8::from_str_radix(std::str::from_utf8(x).unwrap(), 16).unwrap())
        .collect()
}

#[test]
fn independent_go_vectors_both_directions_and_transpose() {
    let v: Json = serde_json::from_str(include_str!(
        "../../../../../../internal/testv6/testdata/room-security-v1/reports.json"
    ))
    .unwrap();
    let three: Json = serde_json::from_str(include_str!(
        "../../../../../../internal/testv6/testdata/room-security-v1/three.json"
    ))
    .unwrap();
    let site = identity::Site::new(&[0x41; 32], b"https://fixture.test:443").unwrap();
    let f: Hash = fixed(&unhex(&v["confirmation"])).unwrap();
    let e = Zeroizing::new(fixed(&unhex(&v["synthetic_export"])).unwrap());
    for c in v["cases"].as_array().unwrap() {
        let members = roster(&decode(&unhex(&c["roster_cbor"])).unwrap()).unwrap();
        let target = Target::parse(&decode(&unhex(&c["target_cbor"])).unwrap()).unwrap();
        assert_eq!(encode(&target.value()), unhex(&c["target_cbor"]));
        target.validate(&members, None, None).unwrap();
        let round = fixed(&unhex(&c["round"])).unwrap();
        let entries: Vec<_> = members.keys().copied().collect();
        let n = entries.len();
        let ctx = Context::new(
            &site, "room_lab", [0x42; 32], round, &members, target, entries[0],
        )
        .unwrap();
        assert_eq!(
            encode(
                &ctx.direction(&f, "candidate", &entries[0], &entries[0])
                    .as_array()
                    .unwrap()[0]
            ),
            unhex(&v["site_cbor"])
        );
        assert_eq!(ctx.binding.as_slice(), unhex(&c["context_hash"]));
        assert_eq!(ctx.scope.rh.as_slice(), unhex(&c["roster_hash"]));
        if c["name"] == "ab" {
            let inputs = &three["input_cbor"];
            assert_eq!(inputs["site"], v["site_cbor"]);
            assert_eq!(inputs["roster"], c["roster_cbor"]);
            assert_eq!(inputs["add"], c["target_cbor"]);
            assert_eq!(three["roster_hash"], c["roster_hash"]);
            assert_eq!(three["add_context_hash"], c["context_hash"]);
        }
        let masks: Vec<_> = c["masks"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| m.as_u64().unwrap() as u16)
            .collect();
        let mut pairs = 0;
        for (i, mask) in masks.iter().enumerate() {
            assert_eq!(mask & !ctx.scope.allowed(i), 0);
            for (j, other) in masks.iter().enumerate().take(i) {
                if mask & (1 << j) != 0 && other & (1 << i) != 0 {
                    pairs += 1;
                }
            }
        }
        assert_eq!(c["pairs"], pairs);
        for (p, phase) in ["candidate", "active"].into_iter().enumerate() {
            let mut at_last = vec![];
            let field = format!("{phase}_rows_cbor");
            for (i, a) in entries.iter().enumerate() {
                let encoded = decode(&unhex(&c[&field][i])).unwrap();
                let boxes = encoded.as_array().unwrap();
                assert_eq!(boxes.len(), n - 1);
                for (j, z) in entries.iter().enumerate().filter(|(j, _)| *j != i) {
                    let d = Zeroizing::new([0x45 + (10 * i + j) as u8; 32]);
                    let channel = Direction::new(ctx.direction(&f, phase, a, z), &e, &d);
                    let packet = bytes(&boxes[j - usize::from(i < j)]).unwrap();
                    let (mask, seq, echo) = if p == 0 {
                        (masks[i], 0, 0)
                    } else {
                        (c["active_masks"][i].as_u64().unwrap() as u16, 7, 5)
                    };
                    let row = Row {
                        rev: 1 + u64::from(mask != masks[i]),
                        mask,
                    };
                    assert_eq!(channel.seal(row, seq, echo).unwrap(), packet);
                    assert!(
                        channel.open(packet, p == 1, ctx.scope.allowed(i)).unwrap()
                            == (row, seq, echo)
                    );
                    if j == n - 1 {
                        at_last.push(b(packet));
                    }
                    if c["name"] == "ab" && i == 0 && j == 1 {
                        let reference = &three[format!("{phase}_ab")];
                        let known = unhex(&reference["box"]);
                        assert_eq!(packet, known);
                        let (received, _, _) = channel.open(&known, p == 1, 6).unwrap();
                        assert_eq!(received.mask, if p == 0 { 2 } else { 6 });
                        assert_eq!(
                            hash(&[&channel.aad(seq)]).as_slice(),
                            unhex(&reference["aad_sha384"])
                        );
                        let x = ctx.direction(&f, phase, a, z);
                        for field in 0..7 {
                            let mut wrong = x.clone();
                            wrong.as_array_mut().unwrap()[field] = V::Null;
                            assert!(
                                Direction::new(wrong, &e, &d)
                                    .open(packet, p == 1, 6)
                                    .is_err()
                            );
                        }
                        for wrong in [
                            ctx.direction(&f, phase, z, a),
                            ctx.direction(&f, phase, a, &entries[2]),
                            ctx.direction(&f, if p == 0 { "active" } else { "candidate" }, a, z),
                        ] {
                            assert!(
                                Direction::new(wrong, &e, &d)
                                    .open(packet, p == 1, 6)
                                    .is_err()
                            );
                        }
                        let mut changed = packet.to_vec();
                        changed[0] ^= 1;
                        assert!(channel.open(&changed, p == 1, 6).is_err());
                    }
                }
            }
            assert_eq!(array(at_last), unhex(&c["inbound_at_last_cbor"][p]));
        }
    }
    let first = &v["cases"][0];
    let members = roster(&decode(&unhex(&first["roster_cbor"])).unwrap()).unwrap();
    let target = Target::parse(&decode(&unhex(&first["target_cbor"])).unwrap()).unwrap();
    let (a, z) = ([1; 32], [2; 32]);
    let ctx = Context::new(
        &site, "room_lab", [0x42; 32], [0x43; 32], &members, target, z,
    )
    .unwrap();
    let d = Zeroizing::new([0x46; 32]);
    for case in v["negative"].as_array().unwrap() {
        let wire = unhex(&case["input_cbor"]);
        let value = decode(&wire).unwrap();
        match case["reject"].as_str().unwrap() {
            "unordered" => assert!(roster(&value).is_err()),
            "short_target"
            | "long_target"
            | "unknown_kind"
            | "add_base"
            | "zero_target_revision" => {
                assert!(Target::parse(&value).is_err());
            }
            "missing" | "missing_candidate_slot" => {
                let mut ready = Prepared::new(ctx.scope, 0);
                for peer in ctx.scope.peers() {
                    ready.add(
                        &ctx,
                        &f,
                        &e,
                        &Pair {
                            send: d.clone(),
                            recv: d.clone(),
                        },
                        &z,
                        &[peer as u8 + 1; 32],
                    );
                }
                ready.ready(Row { rev: 1, mask: 0 }).unwrap();
                assert!(ready.verify(&wire).is_err());
                assert!(ready.verified.is_none());
            }
            "zero_seq" => assert!(packets(&value, 1).is_err()),
            reason @ ("ciphertext" | "tag" | "zero_revision" | "self_bit" | "outside") => {
                let active = !matches!(reason, "ciphertext" | "tag");
                let phase = if active { "active" } else { "candidate" };
                let channel = Direction::new(ctx.direction(&f, phase, &a, &z), &e, &d);
                let packet = bytes(&fields::<1>(&value).unwrap()[0]).unwrap();
                assert!(channel.open(packet, active, 6).is_err(), "{reason}");
            }
            reason => panic!("unknown negative case: {reason}"),
        }
    }
}

#[test]
fn target_and_roster_cannot_be_substituted() {
    for (kind, name, base) in [
        (Kind::First, "first", V::Null),
        (Kind::Add, "add", V::Null),
        (Kind::Rotate([3; 32]), "rotate", b([3; 32])),
        (Kind::Rebuild, "rebuild", V::Null),
    ] {
        let target = Target { kind, revision: 2 };
        let value = V::Array(vec![name.into(), base, 2.into()]);
        assert_eq!(target.value(), value);
        assert!(Target::parse(&value).unwrap() == target);
        let mut bad = value;
        bad.as_array_mut().unwrap()[1] = if name == "rotate" {
            V::Null
        } else {
            b([3; 32])
        };
        assert!(Target::parse(&bad).is_err());
    }
    for fields in [
        vec![1.into(), V::Null, 2.into()],
        vec!["first".into(), V::Null, true.into()],
        vec!["rotate".into(), b([3; 31]), 2.into()],
    ] {
        assert!(Target::parse(&V::Array(fields)).is_err());
    }
    let row = |n| V::Array(vec![b([n; 32]), b([n; 32]), b([n; 32]), b([n; 48])]);
    for i in 0..3 {
        let mut other = row(2);
        other.as_array_mut().unwrap()[i] = b([1; 32]);
        assert!(roster(&V::Array(vec![row(1), other])).is_err());
    }
    let r = roster(&V::Array(vec![row(1), row(2)])).unwrap();
    let old = (3, r.clone());
    let id = [3; 32];
    for (kind, revision) in [
        (Kind::First, 2),
        (Kind::Rotate([7; 32]), 3),
        (Kind::Rotate(id), 2),
        (Kind::Rotate(id), 4),
        (Kind::Rebuild, 3),
        (Kind::Add, 4),
    ] {
        assert!(
            Target { kind, revision }
                .validate(&r, Some(&old), Some(id))
                .is_err()
        );
    }
    assert!(
        Target {
            kind: Kind::Rebuild,
            revision: 4
        }
        .validate(&r, Some(&old), None)
        .is_err()
    );
}
