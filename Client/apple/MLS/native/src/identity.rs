use super::{crypto::*, *};
use coset::{CoseSign1, CoseSign1Builder, HeaderBuilder, TaggedCborSerializable, iana};
use std::collections::BTreeSet;

// Origins are already normalized by the host. Never silently rewrite the
// bytes that are signed, included in the backup AAD or exported by TLS.
pub fn host(origin: &str) -> Result<&str> {
    let authority = origin.strip_prefix("https://").ok_or(INVALID)?;
    if !authority.is_ascii()
        || authority.is_empty()
        || authority.contains(['/', '?', '#', '@', '%', '\\'])
    {
        return Err(INVALID);
    }
    let (name, port) = if let Some(ip) = authority.strip_prefix('[') {
        let (name, end) = ip.split_once(']').ok_or(INVALID)?;
        name.parse::<std::net::Ipv6Addr>().map_err(|_| INVALID)?;
        (
            name,
            if end.is_empty() {
                None
            } else {
                Some(end.strip_prefix(':').ok_or(INVALID)?)
            },
        )
    } else if let Some((name, port)) = authority.split_once(':') {
        (name, Some(port))
    } else {
        (authority, None)
    };
    if let Some(port) = port
        && (port.is_empty()
            || !port.bytes().all(|x| x.is_ascii_digit())
            || port.parse::<u16>().unwrap_or(0) == 0)
    {
        return Err(INVALID);
    }
    if !name.contains(':')
        && (name.len() > 253
            || name.split('.').any(|s| {
                s.is_empty()
                    || s.len() > 63
                    || s.starts_with('-')
                    || s.ends_with('-')
                    || !s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
            }))
    {
        return Err(INVALID);
    }
    Ok(name)
}

#[derive(Clone, PartialEq, Eq)]
pub struct Site {
    pub sid: Id,
    pub origin: String,
}
impl Site {
    pub fn new(sid: &[u8], origin: &[u8]) -> Result<Self> {
        let origin = std::str::from_utf8(origin).map_err(|_| INVALID)?;
        host(origin)?;
        Ok(Self {
            sid: fixed(sid)?,
            origin: origin.into(),
        })
    }
    pub fn context(&self) -> Vec<u8> {
        array([b(self.sid), self.origin.as_str().into()])
    }
    fn payload(&self, kind: &str, rest: impl IntoIterator<Item = V>) -> Vec<u8> {
        let mut v = vec![
            6.into(),
            kind.into(),
            b(self.sid),
            self.origin.as_str().into(),
        ];
        v.extend(rest);
        array(v)
    }
}
fn signed(seed: &[u8], payload: Vec<u8>) -> Result<Vec<u8>> {
    let protected = HeaderBuilder::new()
        .algorithm(iana::Algorithm::ML_DSA_87)
        .build();
    CoseSign1Builder::new()
        .protected(protected)
        .payload(payload)
        .try_create_signature(&[], |msg| sign(seed, msg))?
        .build()
        .to_tagged_vec()
        .map_err(|_| INVALID)
}
fn verified(site: &Site, kind: &str, pk: &[u8], wire: &[u8]) -> Result<Vec<V>> {
    // coset preserves protected bytes. Check those bytes exactly, including
    // the unique deterministic encoding of {1: -50}, before verifying.
    let V::Tag(18, inner) = decode(wire)? else {
        return Err(INVALID);
    };
    let [alg, headers, payload, sig] = fields(&inner)?;
    if bytes(alg)? != [0xa1, 1, 0x38, 0x31]
        || headers != &V::Map(vec![])
        || bytes(sig)?.len() != 4627
    {
        return Err(INVALID);
    }
    let doc = CoseSign1::from_tagged_slice(wire).map_err(|_| INVALID)?;
    doc.verify_signature(&[], |sig, msg| verify(pk, msg, sig))?;
    let V::Array(mut f) = decode(bytes(payload)?)? else {
        return Err(INVALID);
    };
    if f.len() < 4
        || num(&f[0])? != 6
        || f[1].as_text() != Some(kind)
        || id(&f[2])? != site.sid
        || f[3].as_text() != Some(&site.origin)
    {
        return Err(AUTH);
    }
    Ok(f.split_off(4))
}

pub fn delegation(
    site: &Site,
    root_seed: &[u8],
    generation: u64,
    start: u64,
    end: u64,
    online: &[u8],
) -> Result<Vec<u8>> {
    verifying(online)?;
    if start >= end || public(root_seed)? == online {
        return Err(INVALID);
    }
    signed(
        root_seed,
        site.payload(
            "delegation",
            [generation.into(), start.into(), end.into(), b(online)],
        ),
    )
}
pub fn manifest(
    site: &Site,
    online_seed: &[u8],
    generation: u64,
    delegation: &[u8],
) -> Result<Vec<u8>> {
    signed(
        online_seed,
        site.payload("manifest", [generation.into(), b(hash(&[delegation]))]),
    )
}
pub struct ServerKey {
    pub online: Vec<u8>,
    pub generation: u64,
    pub expires: u64,
}
pub fn server(
    site: &Site,
    pin: &[u8],
    root: &[u8],
    delegation: &[u8],
    manifest: &[u8],
    minimum: u64,
    time: u64,
) -> Result<ServerKey> {
    check(pin, &hash(&[root]))?;
    let d = verified(site, "delegation", root, delegation)?;
    let [generation, start, end, online] = d.as_slice() else {
        return Err(INVALID);
    };
    let (generation, end, online) = (num(generation)?, num(end)?, bytes(online)?);
    if generation < minimum || time < num(start)? || time >= end || root == online {
        return Err(AUTH);
    }
    let m = verified(site, "manifest", online, manifest)?;
    let [g, digest] = m.as_slice() else {
        return Err(INVALID);
    };
    if num(g)? != generation || bytes(digest)? != hash(&[delegation]) {
        return Err(AUTH);
    }
    Ok(ServerKey {
        online: online.to_vec(),
        generation,
        expires: end,
    })
}

pub fn certificates(value: &V) -> Result<Vec<Vec<u8>>> {
    let certs = value.as_array().ok_or(INVALID)?;
    if certs.len() > 8 {
        return Err(INVALID);
    }
    certs.iter().map(|v| Ok(bytes(v)?.to_vec())).collect()
}

impl ServerKey {
    pub fn verify_status(
        &self,
        site: &Site,
        wire: &[u8],
        expected: (Id, Id, &[u8], Id),
        floor: u64,
        time: u64,
    ) -> Result<Vec<u8>> {
        const CLOCK_SKEW: u64 = 5;
        let (account, device, root, nonce) = expected;
        let f = verified(site, "device-status", &self.online, wire)?;
        let [
            generation,
            challenge,
            issued,
            refresh,
            expiry,
            revision,
            a,
            r,
            d,
            certs,
            banned,
            revoked,
            evidence,
        ] = f.as_slice()
        else {
            return Err(INVALID);
        };
        let (g, start, next, end, rev) = (
            num(generation)?,
            num(issued)?,
            num(refresh)?,
            num(expiry)?,
            num(revision)?,
        );
        // Only the root delegation can advance the online key generation.
        // Skew is allowed only at issuance. Neither deadline can be extended.
        if g == 0
            || g != self.generation
            || rev == 0
            || rev < floor
            || id(challenge)? != nonce
            || id(a)? != account
            || id(d)? != device
            || bytes(r)? != root
            || time < start.saturating_sub(CLOCK_SKEW)
            || time >= end
            || end > self.expires
            || next.checked_sub(start) != Some(20)
            || end <= next
            || end - start > 60
        {
            return Err(AUTH);
        }
        let blocked = banned.as_bool().ok_or(INVALID)?;
        let removed = revoked.as_bool().ok_or(INVALID)?;
        let target = chain(site, account, root, &certificates(certs)?)?;
        if target.device != device {
            return Err(AUTH);
        }
        let signer = if *evidence == V::Null {
            V::Null
        } else {
            if !removed {
                return Err(AUTH);
            }
            let [statement, issuer_chain] = fields(evidence)?;
            let issuer = chain(site, account, root, &certificates(issuer_chain)?)?;
            if issuer.device == target.device {
                return Err(AUTH);
            }
            verify_revocation(&issuer, &target, bytes(statement)?)?;
            b(issuer.fingerprint)
        };
        Ok(array([
            g.into(),
            rev.into(),
            start.into(),
            next.into(),
            end.into(),
            blocked.into(),
            removed.into(),
            V::Array(vec![b(account), b(root), certs.clone()]),
            signer,
        ]))
    }
}

#[derive(Clone)]
pub struct Device {
    pub site: Site,
    pub account: Id,
    pub device: Id,
    pub sig: Vec<u8>,
    pub login: Vec<u8>,
    pub peer: Vec<u8>,
    pub fingerprint: Hash,
    root: Hash,
}
impl Device {
    pub fn description(&self) -> Vec<u8> {
        array([
            b(self.account),
            b(self.device),
            b(&self.sig),
            b(&self.login),
            b(&self.peer),
            b(self.fingerprint),
        ])
    }
    pub fn peer_seed(&self, seed: &[u8]) -> Result<()> {
        check(&kem_public(seed)?, &self.peer)
    }
    pub fn login_response(&self, seed: &[u8], ct: &[u8], binding: &Hash) -> Result<Hash> {
        check(&kem_public(seed)?, &self.login)?;
        let k = decapsulate(seed, ct)?;
        Ok(mac(
            k.as_ref(),
            &[
                b"chirp-v6-login",
                &self.site.sid,
                &self.account,
                &self.device,
                binding,
            ],
        ))
    }
}
pub fn issue(
    site: &Site,
    account: Id,
    root: &[u8],
    parents: &[Vec<u8>],
    seed: &[u8],
    device: Id,
    keys: [&[u8]; 3],
) -> Result<Vec<u8>> {
    if parents.len() >= 8 {
        return Err(INVALID);
    }
    let (issuer, parent) = if parents.is_empty() {
        (root.to_vec(), hash(&[root]))
    } else {
        let p = chain(site, account, root, parents)?;
        (p.sig, p.fingerprint)
    };
    check(&public(seed)?, &issuer)?;
    let cert = signed(
        seed,
        site.payload(
            "device",
            [
                b(account),
                b(device),
                b(parent),
                b(keys[0]),
                b(keys[1]),
                b(keys[2]),
            ],
        ),
    )?;
    let mut all = parents.to_vec();
    all.push(cert.clone());
    chain(site, account, root, &all)?;
    Ok(cert)
}
pub fn chain(site: &Site, account: Id, root: &[u8], certs: &[Vec<u8>]) -> Result<Device> {
    if !(1..=8).contains(&certs.len()) {
        return Err(INVALID);
    }
    let mut seen = BTreeSet::from([hash(&[root])]);
    let mut issuer = root.to_vec();
    let mut parent = hash(&[root]);
    let mut leaf = None;
    for cert in certs {
        let f = verified(site, "device", &issuer, cert)?;
        let [a, d, p, s, l, k] = f.as_slice() else {
            return Err(INVALID);
        };
        let (device, sig, login, peer) = (id(d)?, bytes(s)?, bytes(l)?, bytes(k)?);
        if id(a)? != account
            || bytes(p)? != parent
            || [&device[..], sig, login, peer]
                .iter()
                .any(|x| !seen.insert(hash(&[x])))
        {
            return Err(AUTH);
        }
        verifying(sig)?;
        ek(login)?;
        ek(peer)?;
        issuer = sig.to_vec();
        parent = hash(&[cert]);
        leaf = Some(Device {
            site: site.clone(),
            account,
            device,
            sig: issuer.clone(),
            login: login.to_vec(),
            peer: peer.to_vec(),
            fingerprint: parent,
            root: hash(&[root]),
        });
    }
    leaf.ok_or(INVALID)
}
pub fn revoke(signer: &Device, seed: &[u8], target: &Device) -> Result<Vec<u8>> {
    if signer.site != target.site
        || signer.root != target.root
        || signer.account != target.account
        || public(seed)? != signer.sig
    {
        return Err(AUTH);
    }
    signed(
        seed,
        signer.site.payload(
            "revoke",
            [
                b(signer.account),
                b(signer.fingerprint),
                b(target.device),
                b(target.fingerprint),
            ],
        ),
    )
}
pub fn verify_revocation(signer: &Device, target: &Device, wire: &[u8]) -> Result<()> {
    if signer.site != target.site || signer.root != target.root || signer.account != target.account
    {
        return Err(AUTH);
    }
    let f = verified(&signer.site, "revoke", &signer.sig, wire)?;
    if f != [
        b(signer.account),
        b(signer.fingerprint),
        b(target.device),
        b(target.fingerprint),
    ] {
        return Err(AUTH);
    }
    Ok(())
}

#[cfg(test)]
mod status_tests {
    use super::*;
    use crate::tests::{site, vectors};

    fn revoked_status(v: &[Vec<u8>], root: &[u8]) -> Vec<V> {
        vec![
            7.into(),
            b([9; 32]),
            1000.into(),
            1020.into(),
            1060.into(),
            3.into(),
            b([4; 32]),
            b(root),
            b([6; 32]),
            V::Array(vec![b(&v[2]), b(&v[3])]),
            false.into(),
            true.into(),
            V::Array(vec![b(&v[4]), V::Array(vec![b(&v[2])])]),
        ]
    }

    #[test]
    fn permanent_denials_match_the_delegated_generation() {
        let v = vectors();
        let site = site();
        let root = public(&[3; 32]).unwrap();
        let key = ServerKey {
            online: public(&[2; 32]).unwrap(),
            generation: 7,
            expires: 1060,
        };
        let expect = ([4; 32], [6; 32], root.as_slice(), [9; 32]);
        let fields = revoked_status(&v, &root);
        let certs = V::Array(vec![b(&v[2]), b(&v[3])]);
        let sign = |f: Vec<V>| signed(&[2; 32], site.payload("device-status", f)).unwrap();
        let wire = sign(fields.clone());
        for time in [995, 1000, 1020, 1059] {
            let result = key.verify_status(&site, &wire, expect, 3, time).unwrap();
            assert_eq!(
                result,
                array([
                    7.into(),
                    3.into(),
                    1000.into(),
                    1020.into(),
                    1060.into(),
                    false.into(),
                    true.into(),
                    V::Array(vec![b([4; 32]), b(&root), certs.clone()]),
                    b(hash(&[&v[2]]))
                ])
            );
        }
        let mut ban = fields;
        ban[0] = 8.into();
        ban[10] = true.into();
        ban[12] = V::Null;
        let wire = sign(ban);
        assert!(key.verify_status(&site, &wire, expect, 3, 1000).is_err());
        let current = ServerKey {
            generation: 8,
            ..key
        };
        assert!(current.verify_status(&site, &wire, expect, 3, 1000).is_ok());
    }

    #[test]
    fn signed_status_enforces_both_clocks_pins_and_revocation_evidence() {
        let v = vectors();
        let site = site();
        let root = public(&[3; 32]).unwrap();
        let key = ServerKey {
            online: public(&[2; 32]).unwrap(),
            generation: 7,
            expires: 1060,
        };
        let expect = ([4; 32], [6; 32], root.as_slice(), [9; 32]);
        let fields = revoked_status(&v, &root);
        let certs = V::Array(vec![b(&v[2]), b(&v[3])]);
        let sign = |f: Vec<V>| signed(&[2; 32], site.payload("device-status", f)).unwrap();
        let wire = sign(fields.clone());
        for time in [994, 1060, u64::MAX] {
            assert!(key.verify_status(&site, &wire, expect, 3, time).is_err());
        }
        assert!(key.verify_status(&site, &wire, expect, 4, 1000).is_err());
        let expired = ServerKey {
            online: key.online.clone(),
            generation: 7,
            expires: 1059,
        };
        assert!(
            expired
                .verify_status(&site, &wire, expect, 0, 1000)
                .is_err()
        );
        let mut forged = v[4].clone();
        *forged.last_mut().unwrap() ^= 1;
        for (index, value) in [
            (0, 6.into()),
            (1, b([0; 32])),
            (2, u64::MAX.into()),
            (3, 1021.into()),
            (4, 1061.into()),
            (4, 1020.into()),
            (5, 0.into()),
            (6, b([0; 32])),
            (7, b(&key.online)),
            (8, b([5; 32])),
            (9, V::Array(vec![b(&v[2])])),
            (9, V::Array(vec![b(&v[3])])),
            (10, 1.into()),
            (11, false.into()),
            (12, b(&v[4])),
            (12, V::Array(vec![b(forged), V::Array(vec![b(&v[2])])])),
            (12, V::Array(vec![b(&v[4]), certs])),
        ] {
            let mut bad = fields.clone();
            bad[index] = value;
            assert!(
                key.verify_status(&site, &sign(bad), expect, 0, 1000)
                    .is_err(),
                "accepted field {index}"
            );
        }
    }
}
