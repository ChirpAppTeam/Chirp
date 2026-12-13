//! All handshake transitions consume the previous state, including on error.
use super::{crypto::*, identity::Device, *};
use zeroize::{Zeroize, Zeroizing};

type Seed = Zeroizing<[u8; 64]>;
fn peers(a: &Device, z: &Device) -> Result<()> {
    if a.site != z.site || a.device == z.device || a.peer == z.peer {
        return Err(AUTH);
    }
    Ok(())
}

// Both sides fix their KEM contributions before the nonce opening. Otherwise
// the last sender could search fresh encapsulations for a chosen short code.
struct SasContext {
    tx: Id,
    pairing: Option<Id>,
    a: Hash,
    z: Hash,
}
impl SasContext {
    fn commit(&self, ek: &[u8], ra: &Id) -> Hash {
        hash(&[b"sas-commit", &self.tx, &self.a, &self.z, ek, ra])
    }
    fn finish(&self, initiator: bool, ra: &Id, rb: &Id, keys: [Key; 3]) -> Sas {
        let mut ikm = Zeroizing::new([0; 96]);
        for (dst, k) in ikm.as_chunks_mut::<32>().0.iter_mut().zip(keys) {
            dst.copy_from_slice(k.as_ref())
        }
        let salt = [ra.as_slice(), rb].concat();
        let mut context = [self.tx.as_slice(), &self.a, &self.z].concat();
        if let Some(session) = self.pairing {
            context.extend_from_slice(b"chirp-v6-device-pair");
            context.extend_from_slice(&session);
        }
        let box_key = self.pairing.map(|_| {
            derive::<32>(
                &salt,
                ikm.as_ref(),
                &[b"chirp-v6-pair-box".as_slice(), &context].concat(),
            )
        });
        let raw = derive::<5>(
            &salt,
            ikm.as_ref(),
            &[b"chirp-v6-sas-code", &context[..]].concat(),
        );
        let n = raw.iter().fold(0u64, |x, y| (x << 8) | u64::from(*y)) >> 1;
        let code = format!("{:04}-{:04}-{:04}", n >> 26, (n >> 13) & 8191, n & 8191);
        let confirm = |label: &[u8]| {
            let key = derive::<32>(&salt, ikm.as_ref(), &[label, &context].concat());
            mac(key.as_ref(), &[&context, &salt, code.as_bytes()])
        };
        let (a, z) = (confirm(b"chirp-v6-sas-I"), confirm(b"chirp-v6-sas-R"));
        let (send, recv, peer) = if initiator {
            (a, z, self.z)
        } else {
            (z, a, self.a)
        };
        Sas(Phase::Compare {
            code,
            box_key,
            send: Zeroizing::new(send),
            recv: Zeroizing::new(recv),
            peer,
        })
    }
}
// A candidate is never a Device and cannot be used for login, trust or room operations.
fn candidate_peer(site: &identity::Site, wire: &[u8], issuer: &Device) -> Result<(Hash, Vec<u8>)> {
    let input = decode(wire)?;
    let [v, kind, sid, origin, device, sig, login, peer] = fields(&input)?;
    if num(v)? != 6
        || kind.as_text() != Some("pair-candidate")
        || id(sid)? != site.sid
        || origin.as_text() != Some(&site.origin)
        || id(device)? == issuer.device
        || bytes(login)? == bytes(peer)?
        || bytes(sig)? == issuer.sig
        || [bytes(login)?, bytes(peer)?]
            .iter()
            .any(|k| *k == issuer.peer || *k == issuer.login)
    {
        return Err(AUTH);
    }
    verifying(bytes(sig)?)?;
    ek(bytes(login)?)?;
    ek(bytes(peer)?)?;
    Ok((hash(&[wire]), bytes(peer)?.to_vec()))
}
pub struct Sas(Phase);
enum Phase {
    Reply {
        ctx: SasContext,
        ra: Key,
        eph: Seed,
        own: Seed,
        ct: Vec<u8>,
        ab: Key,
    },
    Reveal {
        ctx: SasContext,
        commit: Hash,
        ek: Vec<u8>,
        ab_hash: Hash,
        rb: Id,
        own: Seed,
        cts: Vec<u8>,
        sas: Key,
        ba: Key,
    },
    Ciphertexts {
        ctx: SasContext,
        ra: Key,
        rb: Id,
        eph: Seed,
        own: Seed,
        ab: Key,
        expected: Hash,
    },
    Compare {
        box_key: Option<Key>,
        code: String,
        send: Zeroizing<Hash>,
        recv: Zeroizing<Hash>,
        peer: Hash,
    },
    Confirmed {
        box_key: Option<Key>,
        recv: Zeroizing<Hash>,
        peer: Hash,
    },
}
impl Sas {
    pub fn start(a: &Device, z: &Device, seed: &[u8]) -> Result<(Self, Vec<u8>)> {
        peers(a, z)?;
        a.peer_seed(seed)?;
        Self::start_inner(a.fingerprint, z, seed, None)
    }
    pub fn candidate_start(
        site: &identity::Site,
        candidate: &[u8],
        z: &Device,
        seed: &[u8],
        session: Id,
    ) -> Result<(Self, Vec<u8>)> {
        let (a, pk) = candidate_peer(site, candidate, z)?;
        check(&kem_public(seed)?, &pk)?;
        Self::start_inner(a, z, seed, Some(session))
    }
    fn start_inner(
        a: Hash,
        z: &Device,
        seed: &[u8],
        pairing: Option<Id>,
    ) -> Result<(Self, Vec<u8>)> {
        let ctx = SasContext {
            tx: random()?,
            a,
            z: z.fingerprint,
            pairing,
        };
        let ra = Zeroizing::new(random()?);
        let eph = Zeroizing::new(random::<64>()?);
        let ek = kem_public(eph.as_ref())?;
        let (ct, ab) = encapsulate(&z.peer)?;
        let first = array([
            b(ctx.tx),
            b(ctx.a),
            b(ctx.z),
            b(ctx.commit(&ek, &ra)),
            b(&ek),
            b(hash(&[&ct])),
        ]);
        Ok((
            Sas(Phase::Reply {
                ctx,
                ra,
                eph,
                own: Zeroizing::new(fixed(seed)?),
                ct,
                ab,
            }),
            first,
        ))
    }
    pub fn respond(z: &Device, a: &Device, seed: &[u8], first: &[u8]) -> Result<(Self, Vec<u8>)> {
        peers(a, z)?;
        z.peer_seed(seed)?;
        Self::reply_inner(z, a.fingerprint, &a.peer, seed, first, None)
    }
    pub fn candidate_reply(
        z: &Device,
        candidate: &[u8],
        seed: &[u8],
        first: &[u8],
        session: Id,
    ) -> Result<(Self, Vec<u8>)> {
        let (a, pk) = candidate_peer(&z.site, candidate, z)?;
        z.peer_seed(seed)?;
        Self::reply_inner(z, a, &pk, seed, first, Some(session))
    }
    fn reply_inner(
        z: &Device,
        a: Hash,
        candidate_pk: &[u8],
        seed: &[u8],
        first: &[u8],
        pairing: Option<Id>,
    ) -> Result<(Self, Vec<u8>)> {
        let v = decode(first)?;
        let [tx, fa, fz, commit, pk, ab] = fields(&v)?;
        let ctx = SasContext {
            tx: id(tx)?,
            a,
            pairing,
            z: z.fingerprint,
        };
        if bytes(fa)? != ctx.a || bytes(fz)? != ctx.z {
            return Err(AUTH);
        }
        let ek = bytes(pk)?.to_vec();
        let rb = random::<32>()?;
        let (c, sas) = encapsulate(&ek)?;
        let (d, ba) = encapsulate(candidate_pk)?;
        let cts = array([b(ctx.tx), b(c), b(d)]);
        let reply = array([b(ctx.tx), b(rb), b(hash(&[&cts]))]);
        Ok((
            Sas(Phase::Reveal {
                ctx,
                commit: fixed(bytes(commit)?)?,
                ek,
                ab_hash: fixed(bytes(ab)?)?,
                rb,
                own: Zeroizing::new(fixed(seed)?),
                cts,
                sas,
                ba,
            }),
            reply,
        ))
    }
    pub fn receive(self, wire: &[u8]) -> Result<(Self, Vec<u8>)> {
        let v = decode(wire)?;
        match self.0 {
            Phase::Reply {
                ctx,
                ra,
                eph,
                own,
                ct,
                ab,
            } => {
                let [tx, rb, digest] = fields(&v)?;
                check(bytes(tx)?, &ctx.tx)?;
                let reveal = array([b(ctx.tx), b(kem_public(eph.as_ref())?), b(*ra), b(ct)]);
                Ok((
                    Sas(Phase::Ciphertexts {
                        ctx,
                        ra,
                        rb: id(rb)?,
                        eph,
                        own,
                        ab,
                        expected: fixed(bytes(digest)?)?,
                    }),
                    reveal,
                ))
            }
            Phase::Reveal {
                ctx,
                commit,
                ek,
                ab_hash,
                rb,
                own,
                cts,
                sas,
                ba,
            } => {
                let [tx, pk, ra, ct] = fields(&v)?;
                let ra = id(ra)?;
                check(bytes(tx)?, &ctx.tx)?;
                check(bytes(pk)?, &ek)?;
                check(&ctx.commit(&ek, &ra), &commit)?;
                check(&hash(&[bytes(ct)?]), &ab_hash)?;
                let ab = decapsulate(own.as_ref(), bytes(ct)?)?;
                Ok((ctx.finish(false, &ra, &rb, [sas, ab, ba]), cts))
            }
            Phase::Ciphertexts {
                ctx,
                ra,
                rb,
                eph,
                own,
                ab,
                expected,
            } => {
                check(&hash(&[wire]), &expected)?;
                let [tx, c, d] = fields(&v)?;
                check(bytes(tx)?, &ctx.tx)?;
                let sas = decapsulate(eph.as_ref(), bytes(c)?)?;
                let ba = decapsulate(own.as_ref(), bytes(d)?)?;
                Ok((ctx.finish(true, &ra, &rb, [sas, ab, ba]), vec![]))
            }
            _ => Err(STATE),
        }
    }
    pub fn code(&self) -> Result<&str> {
        match &self.0 {
            Phase::Compare { code, .. } => Ok(code),
            _ => Err(STATE),
        }
    }
    pub fn confirm(self, compared: &[u8]) -> Result<(Self, Vec<u8>)> {
        let Phase::Compare {
            code,
            box_key,
            send,
            recv,
            peer,
        } = self.0
        else {
            return Err(STATE);
        };
        check(code.as_bytes(), compared)?;
        Ok((
            Sas(Phase::Confirmed {
                recv,
                peer,
                box_key,
            }),
            send.to_vec(),
        ))
    }
    pub fn finish(self, tag: &[u8]) -> Result<Vec<u8>> {
        let Phase::Confirmed {
            recv,
            peer,
            box_key,
        } = self.0
        else {
            return Err(STATE);
        };
        check(recv.as_ref(), tag)?;
        let mut verified = peer.to_vec();
        if let Some(key) = box_key {
            verified.extend_from_slice(key.as_ref());
        }
        Ok(verified)
    }
}

// Chirp's three-message pqKK transcript. Each MixKey replaces the chaining
// key and supplies a fresh AEAD key used exactly once with nonce zero.
struct Noise {
    h: Hash,
    ck: Zeroizing<Hash>,
}
impl Noise {
    // pqKK binds the raw 32-byte room session, site, both entry IDs,
    // verified certificate fingerprints and static peer keys.
    // Each round binds the profile, room ID, candidate ID and roster through
    // J in the consent digest, allowing the same pair to serve later rounds.
    fn new(session: &Id, i: (&Device, Id), r: (&Device, Id)) -> Result<Self> {
        let (a, ai) = i;
        let (z, zi) = r;
        peers(a, z)?;
        if a.device >= z.device || ai == zi {
            return Err(AUTH);
        }
        let ck = hash(&[b"Chirp-v6-pqKK-MLKEM1024-AESGCM-SHA384"]);
        let h = hash(&[
            &ck,
            &a.site.context(),
            session,
            &ai,
            &zi,
            &a.fingerprint,
            &z.fingerprint,
            &a.peer,
            &z.peer,
        ]);
        Ok(Self {
            h,
            ck: Zeroizing::new(ck),
        })
    }
    fn mix(&mut self, data: &[u8]) {
        self.h = hash(&[&self.h, data])
    }
    fn key(&mut self, k: Key) -> Key {
        let out = derive::<96>(self.ck.as_ref(), k.as_ref(), &[]);
        self.ck.copy_from_slice(&out[..48]);
        Zeroizing::new(out[48..80].try_into().expect("32 bytes"))
    }
    fn encrypt(&mut self, k: Key, msg: &[u8]) -> Result<Vec<u8>> {
        let c = seal(k.as_ref(), [0; 12], &self.h, msg)?;
        self.mix(&c);
        Ok(c)
    }
    fn decrypt(&mut self, k: Key, c: &[u8]) -> Result<Vec<u8>> {
        let p = open(k.as_ref(), [0; 12], &self.h, c)?;
        self.mix(c);
        Ok(p)
    }
    fn last(&self) -> Vec<u8> {
        let k = derive::<32>(&self.h, self.ck.as_ref(), b"chirp-v6-pqKK-finish-I");
        [&self.h[..], &mac(k.as_ref(), &[&self.h])[..32]].concat()
    }
    fn split(&mut self, initiator: bool, last: &[u8]) -> Pair {
        self.mix(last);
        let a = derive(&self.h, self.ck.as_ref(), b"chirp-v6-pqKK-I-to-R");
        let z = derive(&self.h, self.ck.as_ref(), b"chirp-v6-pqKK-R-to-I");
        if initiator {
            Pair { send: a, recv: z }
        } else {
            Pair { send: z, recv: a }
        }
    }
}
pub struct Pair {
    pub send: Key,
    pub recv: Key,
}
pub struct Initiator {
    noise: Noise,
    eph: Seed,
    own: Seed,
}
pub struct Responder(Noise);
impl Initiator {
    pub fn start(
        session: &Id,
        i: (&Device, Id),
        r: (&Device, Id),
        seed: &[u8],
    ) -> Result<(Box<Self>, Vec<u8>)> {
        let mut noise = Noise::new(session, i, r)?;
        i.0.peer_seed(seed)?;
        let (c, k1) = encapsulate(&r.0.peer)?;
        noise.mix(&c);
        let eph = Zeroizing::new(random::<64>()?);
        let key = noise.key(k1);
        let e = noise.encrypt(key, &kem_public(eph.as_ref())?)?;
        Ok((
            Box::new(Self {
                noise,
                eph,
                own: Zeroizing::new(fixed(seed)?),
            }),
            array([b(c), b(e)]),
        ))
    }
    pub fn finish(mut self: Box<Self>, second: &[u8]) -> Result<(Pair, Vec<u8>)> {
        let v = decode(second)?;
        let [e, c, t] = fields(&v)?;
        let k2 = decapsulate(self.eph.as_ref(), bytes(e)?)?;
        self.eph.zeroize();
        self.noise.mix(bytes(e)?);
        let key = self.noise.key(k2);
        let ct = self.noise.decrypt(key, bytes(c)?)?;
        let k3 = decapsulate(self.own.as_ref(), &ct)?;
        let key = self.noise.key(k3);
        if !self.noise.decrypt(key, bytes(t)?)?.is_empty() {
            return Err(AUTH);
        }
        let last = self.noise.last();
        Ok((self.noise.split(true, &last), last))
    }
}
impl Responder {
    pub fn respond(
        session: &Id,
        i: (&Device, Id),
        r: (&Device, Id),
        seed: &[u8],
        first: &[u8],
    ) -> Result<(Box<Self>, Vec<u8>)> {
        let mut n = Noise::new(session, i, r)?;
        r.0.peer_seed(seed)?;
        let v = decode(first)?;
        let [c, e] = fields(&v)?;
        let k1 = decapsulate(seed, bytes(c)?)?;
        n.mix(bytes(c)?);
        let key = n.key(k1);
        let epk = n.decrypt(key, bytes(e)?)?;
        let (e, k2) = encapsulate(&epk)?;
        n.mix(&e);
        let (ct, k3) = encapsulate(&i.0.peer)?;
        let key = n.key(k2);
        let c = n.encrypt(key, &ct)?;
        let key = n.key(k3);
        let t = n.encrypt(key, &[])?;
        Ok((Box::new(Self(n)), array([b(e), b(c), b(t)])))
    }
    pub fn finish(mut self: Box<Self>, last: &[u8]) -> Result<Pair> {
        let noise = &mut self.as_mut().0;
        check(&noise.last(), last)?;
        Ok(noise.split(false, last))
    }
}

#[test]
fn go_sas_code_and_confirmation_known_answers() {
    let vectors = crate::tests::vectors();
    let v = decode(&vectors[12]).unwrap();
    let [code, i, r] = fields(&v).unwrap();
    let ctx = SasContext {
        pairing: None,
        tx: [1; 32],
        a: [2; 48],
        z: [3; 48],
    };
    let state = ctx.finish(
        true,
        &[4; 32],
        &[5; 32],
        [6, 7, 8].map(|n| Zeroizing::new([n; 32])),
    );
    assert_eq!(state.code().unwrap().as_bytes(), bytes(code).unwrap());
    let (state, tag) = state.confirm(bytes(code).unwrap()).unwrap();
    assert_eq!(tag, bytes(i).unwrap());
    assert_eq!(state.finish(bytes(r).unwrap()).unwrap(), [3; 48]);
}
