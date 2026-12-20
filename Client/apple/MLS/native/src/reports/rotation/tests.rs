use super::*;
use crate::{
    reports::tests::unhex,
    voice::{MediaRound, Session},
};
use serde_json::Value as Json;

#[test]
fn authenticated_invalid_fields_discard_the_entire_supplement() {
    for (i, (rev, mask, state)) in [(0u64, 2u16, 4u8), (2, 1, 4), (2, 4, 4), (2, 2, 5)]
        .into_iter()
        .enumerate()
    {
        let key = Direction::new(
            V::Array(vec![(i as u64).into()]),
            &Zeroizing::new([3; 32]),
            &Zeroizing::new([4; 32]),
            2,
        );
        let mut p = [0; 19];
        p[..8].copy_from_slice(&rev.to_be_bytes());
        p[8..10].copy_from_slice(&mask.to_be_bytes());
        p[10] = state;
        let ct = seal(key.key.as_slice(), [0; 12], &key.aad, &p).unwrap();
        assert!(key.open(&fixed(&ct).unwrap()).is_err());
    }
}

fn secret(from: usize, to: usize) -> Key {
    Zeroizing::new([0x45 + (10 * from + to) as u8; 32])
}

// The fixture fixes the exporter, pqKK secrets and random challenges. Feed
// the actual decoded inbound supplements into fresh media and ledger instances.
fn commit(me: Id, peers: &[Id], next: Id, init: Activation) -> Vec<u8> {
    let s = Session::new(me, || Ok(620 * MS));
    s.auth_begin().unwrap();
    s.auth_finish(30000).unwrap();
    let round = |id| {
        let mut r = MediaRound::new(id, [7; 48], 120 * SECOND);
        r.add(me, &me, None);
        for &p in peers {
            r.add(
                p,
                &p,
                Some(Pair {
                    send: Zeroizing::new(me),
                    recv: Zeroizing::new(p),
                }),
            );
        }
        let ready = Prepared::for_audio_test(me, peers.to_vec(), id);
        s.reports(|ledger, t| {
            ledger.prepare(id, ready.scope, 120 * SECOND);
            ledger.set(id, 0, t)
        })
        .unwrap();
        (r, ready)
    };
    let base = init.base;
    let (r, ready) = round(base);
    s.activate_verified(r, None, 0, ready, None).unwrap();
    let req = decode(&s.begin(base, 0).unwrap()).unwrap();
    let ticket = id(&fields::<3>(&req).unwrap()[0]).unwrap();
    let empty = V::Array(vec![V::Null; peers.len()]);
    s.finish_permit(base, ticket, 3000, 1000, &empty, &empty)
        .unwrap();
    let (r, ready) = round(next);
    s.activate_verified(r, Some(base), init.grace_until, ready, Some(init))
        .unwrap()
}

#[test]
fn rotation_bytes_all_directions_and_control_outputs() {
    let v: Json = serde_json::from_str(include_str!(
        "../../../../../../../internal/testv6/testdata/room-security-v1/rotation.json"
    ))
    .unwrap();
    assert_eq!(v["export_label"], ROTATE_EXPORT);
    let site = identity::Site::new(&[0x41; 32], b"https://fixture.test:443").unwrap();
    let mut directions = 0;
    for c in v["cases"].as_array().unwrap() {
        let abi = &c["abi"];
        let members = roster(&decode(&unhex(&c["roster_cbor"])).unwrap()).unwrap();
        let target = Target::parse(&decode(&unhex(&c["target_cbor"])).unwrap()).unwrap();
        let Kind::Rotate(base) = target.kind else {
            panic!()
        };
        let round = fixed(&unhex(&abi["op74"][0])).unwrap();
        let f = fixed(&unhex(&abi["op76"][1])).unwrap();
        let entries: Vec<_> = members.keys().copied().collect();
        let challenges = unhex(&abi["op75"][1]);
        let qs = decode(&challenges).unwrap();
        for (i, &me) in entries.iter().enumerate() {
            let ctx =
                Context::new(&site, "room_lab", [0x42; 32], round, &members, target, me).unwrap();
            assert_eq!(ctx.binding.as_slice(), unhex(&c["binding"]));
            assert_eq!(ctx.scope.rh.as_slice(), unhex(&c["rh"]));
            let q = id(&qs.as_array().unwrap()[i]).unwrap();
            let mut rotation = Rotation::new(
                base,
                Zeroizing::new(fixed(&unhex(&c["synthetic_export"])).unwrap()),
            );
            rotation.challenge = Some((q, 0));
            let keys: Vec<_> = ctx
                .scope
                .peers()
                .map(|j| Pair {
                    send: secret(i, j),
                    recv: secret(j, i),
                })
                .collect();
            let peers: Vec<_> = ctx
                .scope
                .peers()
                .zip(&keys)
                .map(|(j, pair)| (entries[j], pair))
                .collect();
            let sample = || Freeze {
                at: 300 * MS,
                granted: true,
                state: 4 - (i % 5) as u8,
                local: Row {
                    rev: i as u64 + 2,
                    mask: ctx.scope.allowed(i),
                },
                sequences: ctx.scope.peers().map(|j| (10 * i + j + 1) as u64).collect(),
            };
            let mine = i == entries.len() / 2;
            if mine {
                assert_eq!(
                    rotation.challenge(100 * MS).unwrap().as_slice(),
                    unhex(&abi["out74"])
                );
                if let Some(bad) = c["reject_75"].as_object() {
                    for value in bad.values() {
                        assert!(
                            rotation
                                .report(&ctx, &f, me, &peers, &unhex(value), sample())
                                .is_err()
                        );
                    }
                }
            }
            let row = rotation
                .report(&ctx, &f, me, &peers, &challenges, sample())
                .unwrap();
            assert!(rotation.export.is_none());
            assert_eq!(row, unhex(&c["outbound"][i]));
            let mut changed = sample();
            changed.state = (changed.state + 1) % 5;
            changed.at = 900 * MS;
            assert_eq!(
                rotation
                    .report(&ctx, &f, me, &peers, &challenges, changed)
                    .unwrap(),
                row
            );
            let wire = decode(&unhex(&c["inbound"][i])).unwrap();
            let receivers = &rotation.frozen.as_ref().unwrap().receivers;
            for ((j, key), packet) in ctx
                .scope
                .peers()
                .zip(receivers)
                .zip(wire.as_array().unwrap())
            {
                let p = key
                    .open(bytes(packet).unwrap().try_into().unwrap())
                    .unwrap();
                assert_eq!(
                    (p.row.rev, p.row.mask, p.state, p.sequence),
                    (
                        2 + j as u64,
                        ctx.scope.allowed(j),
                        4 - (j % 5) as u8,
                        (10 * j + i + 1) as u64
                    )
                );
                if i == 1 && j == 0 {
                    assert_eq!(key.key.as_slice(), unhex(&c["a_to_b"]["key"]));
                    assert_eq!(
                        hash(&[&key.aad]).as_slice(),
                        unhex(&c["a_to_b"]["aad_sha384"])
                    );
                }
                directions += 1;
            }
            if !mine {
                continue;
            }
            assert_eq!(row, unhex(&abi["out75"]));
            let grace = u64::from_be_bytes(fixed(&unhex(&abi["op76"][3])).unwrap());
            let decide = |init: &Json| rotation.decide(me, 600 * MS, grace, &unhex(init));
            let others: Vec<_> = peers.iter().map(|p| p.0).collect();
            for (init, out) in [
                (&abi["op76"][4], "out76"),
                (&abi["init_null"], "out76_null"),
                (&abi["init_reflected"], "out76_reflected"),
            ] {
                if !init.is_null() {
                    assert_eq!(
                        commit(me, &others, round, decide(init).unwrap()),
                        unhex(&abi[out])
                    );
                }
            }
            if let Some(bad) = c["reject_76"].as_object() {
                for value in bad.values() {
                    assert!(decide(value).is_err());
                }
            }
        }
    }
    assert_eq!(directions, 92);
}
