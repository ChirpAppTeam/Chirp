use super::{crypto::*, identity::*, security::*, *};
pub(super) fn site() -> Site {
    Site::new(&[9; 32], b"https://fixture.test:443").unwrap()
}
pub(super) fn device(n: u8) -> Device {
    let root = public(&[80; 32]).unwrap();
    let pk = public(&[n; 32]).unwrap();
    let login = kem_public(&[n + 60; 64]).unwrap();
    let peer = kem_public(&[n; 64]).unwrap();
    let c = issue(
        &site(),
        [n; 32],
        &root,
        &[],
        &[80; 32],
        [n; 32],
        [&pk, &login, &peer],
    )
    .unwrap();
    chain(&site(), [n; 32], &root, &[c]).unwrap()
}
fn flip(mut v: Vec<u8>) -> Vec<u8> {
    *v.last_mut().unwrap() ^= 1;
    v
}

#[test]
fn pqkk_three_messages_bind_both_identities_room_and_directions() {
    let (a, z) = (device(1), device(2));
    let (i, r) = ((&a, [11; 32]), (&z, [12; 32]));
    assert!(Initiator::start(&[3; 32], r, i, &[2; 64]).is_err());
    assert!(Initiator::start(&[3; 32], i, r, &[61; 64]).is_err());
    let (alice, m1) = Initiator::start(&[3; 32], i, r, &[1; 64]).unwrap();
    assert!(Responder::respond(&[4; 32], i, r, &[2; 64], &m1).is_err());
    assert!(Responder::respond(&[3; 32], i, r, &[2; 64], &flip(m1.clone())).is_err());
    let (bob, m2) = Responder::respond(&[3; 32], i, r, &[2; 64], &m1).unwrap();
    let (other, _) = Responder::respond(&[3; 32], i, r, &[2; 64], &m1).unwrap();
    let (ka, m3) = alice.finish(&m2).unwrap();
    assert!(other.finish(&m3).is_err());
    let kb = bob.finish(&m3).unwrap();
    assert!(ka.send == kb.recv && ka.recv == kb.send && ka.send != ka.recv);
    let (alice, m1) = Initiator::start(&[3; 32], i, r, &[1; 64]).unwrap();
    let (_, m2) = Responder::respond(&[3; 32], i, r, &[2; 64], &m1).unwrap();
    assert!(alice.finish(&flip(m2)).is_err());
}
fn compare(a: &Device, z: &Device) -> (Sas, Sas) {
    let (i, one) = Sas::start(a, z, &[1; 64]).unwrap();
    assert!(i.code().is_err());
    let (r, two) = Sas::respond(z, a, &[2; 64], &one).unwrap();
    let (i, three) = i.receive(&two).unwrap();
    let (r, four) = r.receive(&three).unwrap();
    let (i, empty) = i.receive(&four).unwrap();
    assert!(empty.is_empty());
    (i, r)
}
#[test]
fn pq_sas_requires_manual_match_and_both_directional_confirmations() {
    let (a, z) = (device(1), device(2));
    let (i, r) = compare(&a, &z);
    let code = i.code().unwrap().to_owned();
    assert_eq!(code, r.code().unwrap());
    assert_eq!(code.split('-').count(), 3);
    assert!(
        code.split('-')
            .all(|s| s.len() == 4 && s.parse::<u16>().unwrap() < 8192)
    );
    let (i, x) = i.confirm(code.as_bytes()).unwrap();
    let (r, y) = r.confirm(code.as_bytes()).unwrap();
    assert_ne!(x, y);
    assert_eq!(i.finish(&y).unwrap(), z.fingerprint);
    assert_eq!(r.finish(&x).unwrap(), a.fingerprint);
    let (i, r) = compare(&a, &z);
    assert!(i.confirm(b"wrong").is_err());
    let code = r.code().unwrap().to_owned();
    let (r, tag) = r.confirm(code.as_bytes()).unwrap();
    assert!(r.finish(&tag).is_err());
}
#[test]
fn pq_sas_rejects_changed_commitment_opening_and_late_ciphertext_substitution() {
    let (a, z) = (device(1), device(2));
    for step in 0..3 {
        let (i, mut one) = Sas::start(&a, &z, &[1; 64]).unwrap();
        if step == 0 {
            let mut v = decode(&one).unwrap();
            v.as_array_mut().unwrap()[3] = b([0; 48]);
            one = encode(&v);
        }
        let (r, two) = Sas::respond(&z, &a, &[2; 64], &one).unwrap();
        let (i, mut three) = i.receive(&two).unwrap();
        if step == 1 {
            let mut v = decode(&three).unwrap();
            v.as_array_mut().unwrap()[2] = b([0; 32]);
            three = encode(&v);
        }
        let result = r.receive(&three);
        if step < 2 {
            assert!(result.is_err())
        } else {
            assert!(i.receive(&flip(result.unwrap().1)).is_err())
        }
    }
}

fn corpus(input: &[u8]) -> Vec<Vec<u8>> {
    decode(input)
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|x| bytes(x).unwrap().to_vec())
        .collect()
}
#[test]
fn nist_fips203_and_204_known_answers() {
    let v = corpus(include_bytes!(
        "../../../../../internal/identity/testdata/nist.cbor"
    ));
    assert!(kem_public(&v[0]).unwrap() == v[1]);
    let (ct, k) = ek(&v[2])
        .unwrap()
        .encapsulate_deterministic(v[3].as_slice().try_into().unwrap());
    assert!(ct.as_slice() == v[4] && k.as_slice() == v[5]);
    assert!(public(&v[6]).unwrap() == v[7]);
    verify(&v[8], &v[9], &v[10]).unwrap();
    assert!(verify(&v[8], &v[9], &flip(v[10].clone())).is_err());
}
pub(super) fn vectors() -> Vec<Vec<u8>> {
    let v = corpus(include_bytes!(
        "../../../../../internal/identity/testdata/v6.cbor"
    ));
    assert_eq!(v.len(), 15);
    v
}
#[test]
fn go_cose_chain_revocation_and_login_known_answers() {
    let v = vectors();
    let s = site();
    let root = public(&[1; 32]).unwrap();
    let key = server(&s, &hash(&[&root]), &root, &v[0], &v[1], 7, 1700000000).unwrap();
    assert!(key.online == public(&[2; 32]).unwrap() && key.generation == 7);
    assert_eq!(s.context(), v[11]);
    let root = public(&[3; 32]).unwrap();
    let a = chain(&s, [4; 32], &root, &v[2..3]).unwrap();
    let z = chain(&s, [4; 32], &root, &v[2..4]).unwrap();
    verify_revocation(&a, &z, &v[4]).unwrap();
    assert!(verify_revocation(&z, &a, &v[4]).is_err());
    assert!(chain(&s, [4; 32], &root, &v[3..4]).is_err());
    let binding = fixed(&v[7]).unwrap();
    assert_eq!(
        a.login_response(&[11; 64], &v[5], &binding)
            .unwrap()
            .as_slice(),
        v[8]
    );
    assert!(a.login_response(&[12; 64], &v[5], &binding).is_err());
    assert_eq!(decapsulate(&[11; 64], &v[5]).unwrap().as_slice(), v[6]);
    assert_ne!(
        decapsulate(&[11; 64], &flip(v[5].clone()))
            .unwrap()
            .as_slice(),
        v[6]
    );
    // Re-encodings must fail even with the original valid signature.
    let mut nonminimal = vec![0xd8, 18];
    nonminimal.extend_from_slice(&v[2][1..]);
    let mut trailing = v[2].clone();
    trailing.push(0);
    let mut wrong_alg = v[2].clone();
    wrong_alg[6] ^= 1;
    for bad in [
        nonminimal,
        trailing,
        wrong_alg,
        flip(v[2].clone()),
        v[2][1..].to_vec(),
    ] {
        assert!(chain(&s, [4; 32], &root, &[bad]).is_err());
    }
}
#[test]
fn recovery_v2_matches_go_and_rejects_wrong_binding_and_v1() {
    let v = vectors();
    let s = site();
    let pw = b"fixture password";
    for (kind, secret, n, index) in [
        ("chirpkey", [[3; 32], [32; 32], [4; 32]].concat(), 40, 9),
        ("chirproot", vec![1; 32], 42, 10),
    ] {
        let file = recovery::pack(&s, kind, pw, &secret, [n; 16], [n + 1; 12]).unwrap();
        assert_eq!(file, v[index]);
        assert_eq!(recovery::decrypt(&s, kind, pw, &file).unwrap(), secret);
        let mut other = s.clone();
        other.sid[0] ^= 1;
        assert!(recovery::decrypt(&other, kind, pw, &file).is_err());
        let mut old = file.clone();
        old[1] = 1;
        assert!(recovery::decrypt(&s, kind, pw, &old).is_err());
        assert!(recovery::decrypt(&s, kind, &[0; 15], &file).is_err());
        assert!(recovery::decrypt(&s, kind, &[0; 1025], &file).is_err());
        assert!(recovery::decrypt(&s, kind, pw, b"CHIRPKEY\0\x01").is_err());
    }
}
#[test]
fn binary_abi_rejects_null_and_oversized_slices() {
    use std::ptr::{null, null_mut};
    let input = |x: &[u8]| ChirpBytes {
        ptr: x.as_ptr(),
        len: x.len(),
    };
    let ctx = unsafe { chirp_mls_new(input(&[9; 32]), input(b"https://fixture.test:443")) };
    assert!(!ctx.is_null());
    for arg in [
        ChirpBytes {
            ptr: null(),
            len: 1,
        },
        ChirpBytes {
            ptr: b"x".as_ptr(),
            len: MAX_OBJECT + 1,
        },
    ] {
        let mut out = ChirpBuffer {
            ptr: null_mut(),
            len: 0,
            capacity: 0,
        };
        assert_eq!(unsafe { chirp_mls_call(ctx, 3, &arg, 1, &mut out) }, -1);
        unsafe { chirp_mls_buffer_free(out) };
    }
    unsafe { chirp_mls_free(ctx) };
}

#[test]
fn candidate_sas_separates_relay_sessions_and_exports_box_only_after_mutual_confirmation() {
    let (new, old) = (device(3), device(4));
    let candidate = array([
        6.into(),
        "pair-candidate".into(),
        b(site().sid),
        site().origin.into(),
        b(new.device),
        b(&new.sig),
        b(&new.login),
        b(&new.peer),
    ]);
    let run = |session| {
        let (a, first) =
            Sas::candidate_start(&site(), &candidate, &old, &[3; 64], [1; 32]).unwrap();
        assert!(Sas::respond(&old, &new, &[4; 64], &first).is_err());
        let (z, reply) = Sas::candidate_reply(&old, &candidate, &[4; 64], &first, session).unwrap();
        let (a, reveal) = a.receive(&reply).unwrap();
        let (z, ciphertexts) = z.receive(&reveal).unwrap();
        let (a, _) = a.receive(&ciphertexts).unwrap();
        let ac = a.code().unwrap().to_owned();
        let zc = z.code().unwrap().to_owned();
        let (a, x) = a.confirm(ac.as_bytes()).unwrap();
        let (z, y) = z.confirm(zc.as_bytes()).unwrap();
        (a.finish(&y), z.finish(&x))
    };
    let (a, z) = run([1; 32]);
    let a = a.unwrap();
    let z = z.unwrap();
    assert_eq!(a.len(), 80);
    assert_eq!(&a[48..], &z[48..]);
    assert_eq!(&a[..48], &old.fingerprint);
    assert_eq!(&z[..48], hash(&[&candidate]));
    let (a, z) = run([2; 32]);
    assert!(a.is_err() && z.is_err());
    assert!(Sas::candidate_start(&site(), &candidate, &old, &[63; 64], [1; 32]).is_err());
}
