//! In-process experiment on fresh, local fixture identities. The reviewer gets
//! pinned public bundles, the coalition's own randomness and its saved MLS
//! join state. It never receives the designated member's static secret.
//! Passing the same checks does not prove distributional indistinguishability.
use super::*;
use std::collections::HashMap;

const N: usize = 10;
const ROOM_ID: &str = "friends";
const VICTIM: usize = 4;
const VERIFIER: usize = 9;
type Seed = [u8; 64];

#[derive(Clone)]
struct Bundle {
    account: Id,
    root: Vec<u8>,
    chain: Vec<Vec<u8>>,
}
impl Bundle {
    fn verify(&self, site: &identity::Site) -> Result<Device> {
        identity::chain(site, self.account, &self.root, &self.chain)
    }
}
struct Fixture {
    bundle: Bundle,
    seed: Zeroizing<Seed>,
}
fn fixture(site: &identity::Site, index: usize) -> Result<Fixture> {
    let root_seed = Zeroizing::new(random::<32>()?);
    let root = public(root_seed.as_ref())?;
    let account = random()?;
    let seed = Zeroizing::new(random::<64>()?);
    let cert = identity::issue(
        site,
        account,
        &root,
        &[],
        root_seed.as_ref(),
        [index as u8; 32],
        [
            &public(&random::<32>()?)?,
            &kem_public(&random::<64>()?)?,
            &kem_public(seed.as_ref())?,
        ],
    )?;
    Ok(Fixture {
        bundle: Bundle {
            account,
            root,
            chain: vec![cert],
        },
        seed,
    })
}

// Independent transcript reader for the three wire flights.
#[derive(Clone)]
struct Chain {
    h: Hash,
    ck: Hash,
}
impl Chain {
    fn new(session: &Id, i: (&Device, Id), r: (&Device, Id)) -> Self {
        let ck = hash(&[b"Chirp-v6-pqKK-MLKEM1024-AESGCM-SHA384"]);
        Self {
            h: hash(&[
                &ck,
                &i.0.site.context(),
                session,
                &i.1,
                &r.1,
                &i.0.fingerprint,
                &r.0.fingerprint,
                &i.0.peer,
                &r.0.peer,
            ]),
            ck,
        }
    }
    fn mix(&mut self, b: &[u8]) {
        self.h = hash(&[&self.h, b])
    }
    fn key(&mut self, k: &Key) -> Key {
        let v = derive::<96>(&self.ck, k.as_ref(), &[]);
        self.ck.copy_from_slice(&v[..48]);
        Zeroizing::new(v[48..80].try_into().unwrap())
    }
    fn encrypt(&mut self, k: &Key, p: &[u8]) -> Result<Vec<u8>> {
        let k = self.key(k);
        let ct = seal(k.as_ref(), [0; 12], &self.h, p)?;
        self.mix(&ct);
        Ok(ct)
    }
    fn decrypt(&mut self, k: &Key, ct: &[u8]) -> Result<Vec<u8>> {
        let k = self.key(k);
        let p = open(k.as_ref(), [0; 12], &self.h, ct)?;
        self.mix(ct);
        Ok(p)
    }
    fn finish(&self) -> Vec<u8> {
        let k = derive::<32>(&self.h, &self.ck, b"chirp-v6-pqKK-finish-I");
        [&self.h[..], &mac(k.as_ref(), &[&self.h])[..32]].concat()
    }
    fn split(mut self, last: &[u8]) -> Result<(Key, Key)> {
        check(&self.finish(), last)?;
        self.mix(last);
        Ok((
            derive(&self.h, &self.ck, b"chirp-v6-pqKK-I-to-R"),
            derive(&self.h, &self.ck, b"chirp-v6-pqKK-R-to-I"),
        ))
    }
}
fn encap(pk: &[u8], coins: &Id) -> Result<(Vec<u8>, Key)> {
    let (ct, k) = ek(pk)?.encapsulate_deterministic(coins.into());
    Ok((ct.to_vec(), Zeroizing::new(k.into())))
}
fn first(c: &mut Chain, pk: &[u8], coins: &Id, eph: &Seed) -> Result<Vec<u8>> {
    let (ct, k) = encap(pk, coins)?;
    c.mix(&ct);
    Ok(array([b(ct), b(c.encrypt(&k, &kem_public(eph)?)?)]))
}
fn open_first(c: &mut Chain, sk: &Seed, wire: &[u8]) -> Result<Vec<u8>> {
    let m = decode(wire)?;
    let [ct, enc] = fields(&m)?;
    let ct = bytes(ct)?;
    let k = decapsulate(sk, ct)?;
    c.mix(ct);
    c.decrypt(&k, bytes(enc)?)
}
fn second(c: &mut Chain, eph: &[u8], pk: &[u8], x: &Id, y: &Id) -> Result<Vec<u8>> {
    let (e, k2) = encap(eph, x)?;
    let (ct, k3) = encap(pk, y)?;
    c.mix(&e);
    Ok(array([
        b(e),
        b(c.encrypt(&k2, &ct)?),
        b(c.encrypt(&k3, &[])?),
    ]))
}
fn open_second(c: &mut Chain, sk: &Seed, eph: &Seed, wire: &[u8]) -> Result<()> {
    let m = decode(wire)?;
    let [e, ct, tag] = fields(&m)?;
    let e = bytes(e)?;
    c.mix(e);
    let k2 = decapsulate(eph, e)?;
    let k3 = decapsulate(sk, &c.decrypt(&k2, bytes(ct)?)?)?;
    check(&c.decrypt(&k3, bytes(tag)?)?, &[])
}
// Only the designated cooperating endpoint opens its coins. No witness here
// requires information held exclusively by the absent party.
#[derive(Clone)]
enum Opening {
    I(Id, Seed),
    R(Id, Id),
}
#[derive(Clone)]
struct Flights {
    i: usize,
    r: usize,
    m1: Vec<u8>,
    m2: Vec<u8>,
    m3: Vec<u8>,
    opening: Opening,
}
struct Members {
    round: Id,
    devices: Vec<Device>,
    entries: Vec<Id>,
    session: Id,
}
type Secrets<'a> = BTreeMap<Id, &'a Seed>;
impl Members {
    fn roster(&self) -> Roster {
        self.entries
            .iter()
            .copied()
            .zip(self.devices.iter().map(Identity::from))
            .collect()
    }
    fn target(&self, base: Option<Id>) -> Result<Target> {
        let (kind, previous) = match base {
            Some(id) => ("rotate", b(id)),
            None => ("add", V::Null),
        };
        reports::Target::parse(&decode(&array([kind.into(), previous, 11.into()]))?)
    }
    fn members(&self) -> V {
        V::Array(
            self.entries
                .iter()
                .zip(&self.devices)
                .map(|(e, d)| V::Array(vec![b(e), b(d.account), b(d.device), b(d.fingerprint)]))
                .collect(),
        )
    }
    fn join_input(&self) -> Vec<u8> {
        let rows = self
            .entries
            .iter()
            .zip(&self.devices)
            .map(|(e, d)| V::Array(vec![b(e), b(d.device), b(d.fingerprint)]))
            .collect();
        let site = &self.devices[0].site;
        array([
            "chirp-voice-tree-v2".into(),
            b(site.sid),
            site.origin.as_str().into(),
            ROOM_ID.into(),
            b(self.session),
            b(self.round),
            V::Array(rows),
        ])
    }
    fn join(&self) -> Hash {
        hash(&[&self.join_input()])
    }
    fn chain(&self, i: usize, r: usize) -> Chain {
        Chain::new(
            &self.session,
            (&self.devices[i], self.entries[i]),
            (&self.devices[r], self.entries[r]),
        )
    }
    fn rooms(&self) -> Vec<Room> {
        self.devices
            .iter()
            .enumerate()
            .map(|(i, d)| {
                let mut r = Room::new(ROOM_ID, self.session, self.entries[i], d.clone()).unwrap();
                r.media.auth_begin().unwrap();
                r.media.auth_finish(600000).unwrap();
                r.start(self.round, self.roster(), self.target(None).unwrap())
                    .unwrap();
                r
            })
            .collect()
    }
}
fn secret<'a>(keys: &Secrets<'a>, d: &Device) -> Result<&'a Seed> {
    keys.get(&d.device).copied().ok_or(AUTH)
}
fn inspect_pair(m: &Members, f: &Flights, keys: &Secrets) -> Result<(Key, Key)> {
    let mut c = m.chain(f.i, f.r);
    let (a, z) = (&m.devices[f.i], &m.devices[f.r]);
    match &f.opening {
        Opening::I(coins, eph) => {
            check(&first(&mut c, &z.peer, coins, eph)?, &f.m1)?;
            open_second(&mut c, secret(keys, a)?, eph, &f.m2)?;
        }
        Opening::R(x, y) => {
            let epk = open_first(&mut c, secret(keys, z)?, &f.m1)?;
            check(&second(&mut c, &epk, &a.peer, x, y)?, &f.m2)?;
        }
    }
    c.split(&f.m3)
}
fn install(r: &mut Room, peer: &Device, entry: Id, send: Key, recv: Key, f: &Flights) {
    // Match the public retry records kept by a native endpoint in this role.
    let (connect, finish) = if r.own.device < peer.device {
        (
            Flight {
                input: hash(&[&[0]]),
                output: f.m1.clone(),
            },
            Flight {
                input: hash(&[&f.m2]),
                output: f.m3.clone(),
            },
        )
    } else {
        (
            Flight {
                input: hash(&[&[1], &f.m1]),
                output: f.m2.clone(),
            },
            Flight {
                input: hash(&[&f.m3]),
                output: vec![],
            },
        )
    };
    assert!(
        r.links
            .insert(
                entry,
                Link {
                    identity: Identity::from(peer),
                    pair: Box::new(Pair { send, recv }),
                    connect,
                    finish,
                }
            )
            .is_none()
    );
}
fn record_pairs(
    m: &Members,
    rooms: &mut [Room],
    keys: &Secrets,
    live: Option<&Seed>,
) -> Result<Vec<Flights>> {
    let mut log = vec![];
    for i in 0..N {
        for r in i + 1..N {
            let (a, z) = (&m.devices[i], &m.devices[r]);
            let (ai, zi) = (m.entries[i], m.entries[r]);
            let (coins, eph, x, y) = (random()?, random()?, random()?, random()?);
            let mut c = m.chain(i, r);
            // Exercise the actual shared core at the endpoint opposite the
            // recording colluder. For pairs touching the victim this is the victim.
            let witness_i = r == VICTIM || (i != VICTIM && (i + r) % 2 == 0);
            let (m1, m2, m3);
            if let Some(victim_seed) = live {
                if witness_i {
                    let sk = if r == VICTIM {
                        victim_seed
                    } else {
                        secret(keys, z)?
                    };
                    m1 = first(&mut c, &z.peer, &coins, &eph)?;
                    m2 = rooms[r].connect(ai, a, sk, Some(&m1))?;
                    open_second(&mut c, secret(keys, a)?, &eph, &m2)?;
                    m3 = c.finish();
                    rooms[r].complete(ai, &m3)?;
                } else {
                    let sk = if i == VICTIM {
                        victim_seed
                    } else {
                        secret(keys, a)?
                    };
                    m1 = rooms[i].connect(zi, z, sk, None)?;
                    let epk = open_first(&mut c, secret(keys, z)?, &m1)?;
                    m2 = second(&mut c, &epk, &a.peer, &x, &y)?;
                    m3 = rooms[i].complete(zi, &m2)?;
                    check(&c.finish(), &m3)?;
                }
            } else {
                // In an offline execution the simulator chooses the ephemeral
                // key and encapsulations. Every static target is the original
                // pinned public key, including both roles of the absent member.
                m1 = first(&mut c, &z.peer, &coins, &eph)?;
                m2 = second(&mut c, &kem_public(&eph)?, &a.peer, &x, &y)?;
                m3 = c.finish();
            }
            let f = Flights {
                i,
                r,
                m1,
                m2,
                m3,
                opening: if witness_i {
                    Opening::I(coins, eph)
                } else {
                    Opening::R(x, y)
                },
            };
            let (iz, zi_key) = if live.is_none() {
                // Both encapsulations and the temporary key were sampled here.
                // No participant's static secret is needed to derive these keys.
                c.split(&f.m3)?
            } else {
                inspect_pair(m, &f, keys)?
            };
            if live.is_none() || witness_i {
                install(&mut rooms[i], z, zi, iz.clone(), zi_key.clone(), &f)
            }
            if live.is_none() || !witness_i {
                install(&mut rooms[r], a, ai, zi_key, iz, &f)
            }
            log.push(f);
        }
    }
    Ok(log)
}

#[derive(Clone)]
struct Transcript {
    base: Option<Id>,
    challenges: Vec<u8>,
    supplements: Vec<Vec<u8>>,
    round: Id,
    session: Id,
    entries: Vec<Id>,
    flights: Vec<Flights>,
    offers: Vec<u8>,
    packages: Vec<Vec<u8>>,
    consent: Vec<Vec<u8>>,
    welcome: Vec<u8>,
    confirmation: Hash,
    ready: Vec<Vec<u8>>,
    chat: Vec<Vec<u8>>,
    file_ciphertext: Vec<u8>,
    voice: Vec<u8>,
    progress: Vec<u8>,
    candidate_box: Vec<u8>,
    active_box: Vec<u8>,
    // A cooperating joiner retains its own one-use MLS decryption state.
    join_state: HashMap<Vec<u8>, Vec<u8>>,
}
fn inbox(rows: &[Vec<u8>], to: usize) -> Vec<u8> {
    let mut out = vec![];
    for (i, row) in rows.iter().enumerate() {
        if i != to {
            let at = 32 * (to - usize::from(i < to));
            out.extend_from_slice(&row[at..at + 32])
        }
    }
    out
}
fn hex(value: &[u8]) -> String {
    value.iter().map(|x| format!("{x:02x}")).collect()
}
// AttachmentCrypto.swift binds this six-field prefix to the chat's sender
// and original room snapshot. RoomAudience hashes ordered binary triples,
// separately from the certificate fingerprints used by the MLS intent.
const FILE_PART: usize = 256 << 10;
fn file_context(
    sid: Id,
    session: Id,
    sender: Id,
    members: impl IntoIterator<Item = [Id; 3]>,
) -> [V; 6] {
    let roster = array(
        members
            .into_iter()
            .map(|row| V::Array(row.map(b).into()))
            .collect::<Vec<_>>(),
    );
    [
        6.into(),
        b(sid),
        b(session),
        ROOM_ID.into(),
        hex(&sender).into(),
        b(hash(&[&roster])),
    ]
}
impl Members {
    fn file_context(&self, site: &identity::Site, sender: usize) -> [V; 6] {
        file_context(
            site.sid,
            self.session,
            self.entries[sender],
            self.entries
                .iter()
                .zip(&self.devices)
                .map(|(&entry, d)| [entry, d.account, d.device]),
        )
    }
}
fn file_aad(context: &[V; 6], id: &str, size: u64, index: V) -> Vec<u8> {
    let mut aad = context.to_vec();
    aad.extend([id.into(), size.into(), index]);
    array(aad)
}
fn file_nonce(index: usize) -> [u8; 12] {
    let mut nonce = [0; 12];
    nonce[4..].copy_from_slice(&(index as u64).to_be_bytes());
    nonce
}

fn sample_file(
    context: &[V; 6],
    file_id: &str,
    file_key: &Key,
) -> Result<(Zeroizing<Vec<u8>>, Vec<u8>)> {
    // Cross the record boundary so both the counter and short final record matter.
    let file = Zeroizing::new(vec![0x5a; FILE_PART + 1]);
    let size = file.len() as u64;
    let mut file_ciphertext = vec![];
    for (i, part) in file.chunks(FILE_PART).enumerate() {
        let aad = file_aad(context, file_id, size, (i as u64).into());
        file_ciphertext.extend(seal(file_key.as_ref(), file_nonce(i), &aad, part)?);
    }
    let mut descriptor = context.to_vec();
    descriptor.extend([
        file_id.into(),
        "example.bin".into(),
        "application/octet-stream".into(),
        size.into(),
        b(hash(&[&file_ciphertext])),
        b(file_key.as_ref()),
        V::Null,
    ]);
    Ok((Zeroizing::new(array(descriptor)), file_ciphertext))
}

fn review_file(context: &[V; 6], packet: &[u8], ciphertext: &[u8]) -> Result<()> {
    let value = decode(packet)?;
    let descriptor = fields::<13>(&value)?;
    if descriptor[..6] != context[..] {
        return Err(AUTH);
    }
    let [.., id, name, mime, size, digest, key, thumbnail] = descriptor;
    let id = id.as_text().ok_or(INVALID)?;
    let name = name.as_text().ok_or(INVALID)?;
    let mime = mime.as_text().ok_or(INVALID)?;
    let size = num(size)?;
    let key = bytes(key)?;
    let image = matches!(
        mime,
        "image/jpeg" | "image/png" | "image/heic" | "image/heif" | "image/webp" | "image/gif"
    );
    if id.len() != 32
        || !id.bytes().all(|c| matches!(c, b'0'..=b'9' | b'a'..=b'f'))
        || name.is_empty()
        || name.len() > 255
        || matches!(name, "." | "..")
        || name.chars().any(|c| {
            c.is_ascii_control() || matches!(c, '/' | '\\' | '\u{85}' | '\u{2028}' | '\u{2029}')
        })
        || mime.len() > 100
        || size > 100 << 20
        || (image && size > 20 << 20)
        || key.len() != 32
    {
        return Err(INVALID);
    }
    // RoomAttachmentController authenticates a present CryptoKit combined box.
    if !matches!(thumbnail, V::Null) {
        let box_bytes = bytes(thumbnail)?;
        if !(28..=6144).contains(&box_bytes.len()) {
            return Err(INVALID);
        }
        let subkey = derive::<32>(id.as_bytes(), key, b"chirp-v6-attachment-thumbnail");
        let aad = file_aad(context, id, size, "thumbnail".into());
        let _thumb = Zeroizing::new(open(
            subkey.as_ref(),
            fixed(&box_bytes[..12])?,
            &aad,
            &box_bytes[12..],
        )?);
    }
    // Even an empty file has one tag. Exact length excludes trailing records.
    let records = (size as usize).div_ceil(FILE_PART).max(1);
    if ciphertext.len() != size as usize + 16 * records {
        return Err(INVALID);
    }
    check(bytes(digest)?, &hash(&[ciphertext]))?;
    for (i, part) in ciphertext.chunks(FILE_PART + 16).enumerate() {
        let aad = file_aad(context, id, size, (i as u64).into());
        let _plain = Zeroizing::new(open(key, file_nonce(i), &aad, part)?);
    }
    Ok(())
}

// Exercise the very same reviewer on bytes checked by AttachmentTests.swift.
// Mutate inside the chat payload so an outer MAC failure cannot mask a missing
// descriptor, thumbnail or file check.
fn check_apple_attachment() -> Result<()> {
    let vector = decode(include_bytes!("testdata/attachment.cbor"))?;
    let [packet, ciphertext, two_records] = fields(&vector)?;
    let (packet, ciphertext) = (bytes(packet)?, bytes(ciphertext)?);
    let members = [[[3; 32], [4; 32], [5; 32]], [[6; 32], [7; 32], [8; 32]]];
    let context = file_context([1; 32], [2; 32], members[0][0], members);
    // Match our transcript encoder byte-for-byte against Swift. The digest
    // covers both records without storing another 256 KiB in the vector.
    let (encoded, body) = sample_file(&context, &"b".repeat(32), &Zeroizing::new([10; 32]))?;
    check(&encoded, bytes(two_records)?)?;
    review_file(&context, bytes(two_records)?, &body)?;

    review_file(&context, packet, ciphertext)?;
    let value = decode(packet)?;
    let d = fields::<13>(&value)?;
    let mut thumb = bytes(&d[12])?.to_vec();
    *thumb.last_mut().ok_or(INVALID)? ^= 1;
    for (index, replacement) in [
        (0, 5.into()),
        (1, b([0; 32])),
        (2, b([0; 32])),
        (3, "other".into()),
        (4, hex(&members[1][0]).into()),
        (5, b([0; 48])),
        (6, "A".repeat(32).into()),
        (7, "../file".into()),
        (8, b("image/png")),
        (9, (num(&d[9])? + 1).into()),
        (10, b([0; 48])),
        (10, hex(bytes(&d[10])?).into()),
        (11, b([0; 32])),
        (12, b(thumb)),
    ] {
        let mut changed = d.clone();
        changed[index] = replacement;
        assert!(
            review_file(&context, &array(changed), ciphertext).is_err(),
            "accepted changed attachment field {index}"
        );
    }
    let legacy = array([
        d[6].clone(),
        d[7].clone(),
        d[9].clone(),
        d[11].clone(),
        hex(bytes(&d[10])?).into(),
    ]);
    assert!(review_file(&context, &legacy, ciphertext).is_err());
    let mut corrupt = ciphertext.to_vec();
    *corrupt.last_mut().ok_or(INVALID)? ^= 1;
    let mut changed = d.clone();
    changed[10] = b(hash(&[&corrupt]));
    assert!(
        review_file(&context, &array(changed), &corrupt).is_err(),
        "accepted invalid GCM tag with matching digest"
    );
    Ok(())
}

fn record(
    site: &identity::Site,
    bundles: &[Bundle],
    keys: &Secrets,
    live: Option<&Seed>,
) -> Result<[Transcript; 2]> {
    let mut entries = (0..N).map(|_| random::<32>()).collect::<Result<Vec<_>>>()?;
    entries.sort();
    let mut m = Members {
        devices: bundles
            .iter()
            .map(|b| b.verify(site))
            .collect::<Result<_>>()?,
        entries,
        session: random()?,
        round: random()?,
    };
    let mut rooms = m.rooms();
    let flights = record_pairs(&m, &mut rooms, keys, live)?;
    // Replace the candidate before making offers. The archived flights belong
    // to this session, while consent and confirmation bind the new round.
    m.round = random()?;
    let initial = record_round(site, &m, &mut rooms, &flights, live.is_some(), None)?;
    let base = m.round;
    m.round = random()?;
    let next = record_round(site, &m, &mut rooms, &flights, live.is_some(), Some(base))?;
    Ok([initial, next])
}

fn record_round(
    site: &identity::Site,
    m: &Members,
    rooms: &mut [Room],
    flights: &[Flights],
    live: bool,
    base: Option<Id>,
) -> Result<Transcript> {
    for r in rooms.iter_mut() {
        r.start(m.round, m.roster(), m.target(base)?)?;
    }
    let mut offers = vec![];
    let mut packages = vec![];
    for (i, r) in rooms.iter_mut().enumerate() {
        let v = decode(&r.prepare(m.entries[0])?)?;
        let [o, p] = fields(&v)?;
        offers.push(o.clone());
        if i != 0 {
            packages.push(bytes(p)?.to_vec())
        }
    }
    let join_state = rooms[1]
        .pending
        .as_ref()
        .ok_or(STATE)?
        .provider
        .storage()
        .values
        .read()
        .unwrap()
        .clone();
    let offers = array(offers);
    let consent = rooms
        .iter_mut()
        .map(|r| r.consent(&offers))
        .collect::<Result<Vec<_>>>()?;
    let intent = rooms[0]
        .pending
        .as_ref()
        .unwrap()
        .intent
        .as_ref()
        .unwrap()
        .digest;
    if live {
        bad_tags(rooms, m, b"round_consent", &intent, &consent)?
    }
    let mut ready = vec![];
    let mut welcome = vec![];
    let mut confirmation = [0; 48];
    for (i, r) in rooms.iter_mut().enumerate() {
        let packages = array(packages.iter().map(b).collect::<Vec<_>>());
        let v = decode(&r.build(
            &inbox(&consent, i),
            if i == 0 { &packages } else { &welcome },
        )?)?;
        let [w, h, t] = fields(&v)?;
        if i == 0 {
            welcome = bytes(w)?.to_vec();
            confirmation = fixed(bytes(h)?)?
        }
        check(bytes(h)?, &confirmation)?;
        ready.push(bytes(t)?.to_vec())
    }
    let mut matrix = vec![];
    for r in rooms.iter_mut() {
        r.media.reports(|ledger, now| ledger.set(m.round, 0, now))?;
        matrix.push(decode(&r.trust_ready()?)?);
    }
    let candidate_box = bytes(&matrix[0].as_array().ok_or(INVALID)?[0])?.to_vec();
    let boxes = |to: usize| {
        array(
            matrix
                .iter()
                .enumerate()
                .filter(|(i, _)| *i != to)
                .map(|(from, row)| row.as_array().unwrap()[to - usize::from(from < to)].clone())
                .collect::<Vec<_>>(),
        )
    };
    if live {
        let original = inbox(&ready, VERIFIER);
        // Substitute each genuine tag for another recipient into the
        // victim's slot at the verifier.
        for i in (0..N).filter(|i| *i != VICTIM && *i != VERIFIER) {
            let mut wrong = original.clone();
            let src = 32 * (i - usize::from(i > VICTIM));
            let dst = 32 * (VICTIM - usize::from(VERIFIER < VICTIM));
            wrong[dst..dst + 32].copy_from_slice(&ready[VICTIM][src..src + 32]);
            if rooms[VERIFIER]
                .verify_ready(&confirmation, &wrong, &boxes(VERIFIER))
                .is_ok()
            {
                return Err(AUTH);
            }
        }
    }
    let mut qs = vec![];
    if base.is_some() {
        for r in rooms.iter_mut() {
            qs.push(b(r.rotate_challenge()?));
        }
    }
    let challenges = array(qs.clone());
    let mut supplements = vec![];
    for (i, r) in rooms.iter_mut().enumerate() {
        r.verify_ready(&confirmation, &inbox(&ready, i), &boxes(i))?;
        r.trust_check()?;
        if base.is_some() {
            supplements.push(r.rotate_report(&challenges, 2)?);
        }
    }
    let empty = V::Array(vec![V::Null; N - 1]);
    for (i, r) in rooms.iter_mut().enumerate() {
        r.begin_switch()?;
        if base.is_some() {
            let mut incoming = vec![];
            for (j, wire) in supplements.iter().enumerate() {
                if j != i {
                    let row = decode(wire)?;
                    incoming.push(row.as_array().ok_or(INVALID)?[i - usize::from(j < i)].clone());
                }
            }
            let init = array([
                b(m.entries[i]),
                qs[i].clone(),
                V::Array(incoming),
                V::Array(vec![3000.into(), 1000.into()]),
                0.into(),
                0.into(),
                0.into(),
                3000.into(),
                1.into(),
            ]);
            let out = decode(&r.rotate_activate(&confirmation, &inbox(&ready, i), 0, &init)?)?;
            let [grant, proof, audio] = fields(&out)?;
            if num(grant)? <= 1000 || num(proof)? == 0 || audio != &V::Array(vec![2.into(); N - 1])
            {
                return Err(AUTH);
            }
        } else {
            r.activate(&confirmation, &inbox(&ready, i), 0)?;
            if i != 0 {
                let req = decode(&r.media.begin(m.round, 2)?)?;
                let token = id(&fields::<3>(&req)?[0])?;
                r.media
                    .finish_permit(m.round, token, 3000, 1000, &empty, &empty)?;
            }
        }
    }
    // The same production state machine generates a frame and a progress
    // report for the independent Go calculation. All identities are synthetic.
    let media = &rooms[0].media;
    let mut first = None;
    if base.is_none() {
        let req = decode(&media.begin(m.round, 0)?)?;
        let [ticket, audio, trust] = fields(&req)?;
        first = Some(trust.clone());
        media.finish_permit(m.round, id(ticket)?, 3000, 1000, audio, audio)?;
    }
    media.intent(true, false)?;
    let tx = media.bind(m.entries[0], true)?;
    let mut voice = vec![0; 33];
    let (n, receipt) = tx
        .process_for_round(&[248, 1, 2], &mut voice, Some(&m.round))
        .map_err(|_| AUTH)?;
    if n != voice.len() || !tx.valid(receipt) {
        return Err(AUTH);
    }
    let next = decode(&media.begin(m.round, 2)?)?;
    let [_, boxes, trust] = fields(&next)?;
    let active_box =
        bytes(&first.as_ref().unwrap_or(trust).as_array().ok_or(INVALID)?[0])?.to_vec();
    let progress = bytes(&boxes.as_array().ok_or(INVALID)?[0])?.to_vec();
    let (descriptor, file_ciphertext) = sample_file(
        &m.file_context(site, VICTIM),
        &hex(&random::<16>()?),
        &Zeroizing::new(random()?),
    )?;
    let mut chat = vec![];
    for (from, kind, plain) in [
        (VICTIM, 0, b"first".as_slice()),
        (1, 0, b"reply"),
        (VICTIM, 1, descriptor.as_slice()),
        (VICTIM, 0, b"last"),
    ] {
        let source = &rooms[from];
        let msg = source.chat.message(&source.media, Some(kind), plain)?;
        if live && (chat.is_empty() || kind == 1) {
            bad_chat(rooms, m, &msg, kind)?
        }
        for (i, r) in rooms.iter_mut().enumerate() {
            if i != from {
                let opened = Zeroizing::new(r.chat.message(&r.media, None, &msg)?);
                check(&opened[..32], &m.entries[from])?;
                check(&opened[32..33], &[kind as u8])?;
                check(&opened[33..], plain)?
            }
        }
        chat.push(msg);
    }
    Ok(Transcript {
        base,
        challenges,
        supplements,
        session: m.session,
        round: m.round,
        entries: m.entries.clone(),
        flights: flights.to_vec(),
        offers,
        packages,
        consent,
        welcome,
        confirmation,
        ready,
        chat,
        file_ciphertext,
        voice,
        progress,
        candidate_box,
        active_box,
        join_state,
    })
}
// Generation takes only public certificate bundles, even for the coalition.
// A reviewer may subsequently obtain the cooperating endpoints' private state.
#[allow(non_snake_case)]
fn SimulateTranscript(
    site: &identity::Site,
    victim_public: &Bundle,
    colluders: &[Bundle],
) -> Result<[Transcript; 2]> {
    let mut public = colluders.to_vec();
    public.insert(VICTIM, victim_public.clone());
    record(site, &public, &Secrets::new(), None)
}
fn inputs<'a>(victim: &Bundle, colluders: &[&'a Fixture]) -> (Vec<Bundle>, Secrets<'a>) {
    let mut bundles: Vec<_> = colluders.iter().map(|f| f.bundle.clone()).collect();
    bundles.insert(VICTIM, victim.clone());
    let keys = colluders
        .iter()
        .zip((0..N).filter(|i| *i != VICTIM))
        .map(|(f, i)| ([i as u8; 32], &*f.seed))
        .collect();
    (bundles, keys)
}

fn bad_tags(
    rooms: &[Room],
    m: &Members,
    label: &[u8],
    digest: &Hash,
    rows: &[Vec<u8>],
) -> Result<()> {
    let original = inbox(rows, VERIFIER);
    for i in 0..N {
        if i == VICTIM || i == VERIFIER {
            continue;
        }
        let k = &rooms[i].pair(&m.entries[VICTIM])?.recv;
        let mut wrong = original.clone();
        let slot = 32 * VICTIM;
        wrong[slot..slot + 32].copy_from_slice(
            &mac(
                k.as_ref(),
                &[label, digest, &m.entries[VICTIM], &m.entries[VERIFIER]],
            )[..32],
        );
        if rooms[VERIFIER].verify_tags(label, digest, &wrong).is_ok() {
            return Err(AUTH);
        }
    }
    Ok(())
}
fn bad_chat(rooms: &mut [Room], m: &Members, wire: &[u8], kind: u64) -> Result<()> {
    let v = decode(wire)?;
    let [h, original, tags] = fields(&v)?;
    let h = bytes(h)?;
    for i in 0..N {
        if i == VICTIM || i == VERIFIER {
            continue;
        }
        let active = rooms[i].chat.lock()?;
        let sender = &active.as_ref().unwrap().senders[&m.entries[VICTIM]];
        let ct = if kind == 1 {
            // Keep the valid descriptor intact to isolate the recipient MAC.
            bytes(original)?.to_vec()
        } else {
            let (_, key) = sender.step()?;
            seal(key.as_ref(), [0; 12], h, b"coalition fixture")?
        };
        let tag = mac(
            sender.keys.as_ref().unwrap().recv.as_ref(),
            &[h, &ct, &[VERIFIER as u8]],
        );
        let mut tags = bytes(tags)?.to_vec();
        let end = tags.len();
        tags[end - 32..].copy_from_slice(&tag[..32]);
        let receiver = &rooms[VERIFIER];
        if receiver
            .chat
            .message(&receiver.media, None, &array([b(h), b(ct), b(tags)]))
            .is_ok()
        {
            return Err(AUTH);
        }
    }
    Ok(())
}

// Consume only archived wire data, the pinned bundles and the coalition's
// disclosed state. In particular the confirmation and chat keys are derived
// anew by joining the actual Welcome, never copied from the generator.
fn review(
    site: &identity::Site,
    bundles: &[Bundle],
    keys: &Secrets,
    t: &Transcript,
    cross_check: bool,
) -> Result<[usize; 8]> {
    if bundles.len() != N
        || t.entries.len() != N
        || !t.entries.windows(2).all(|w| w[0] < w[1])
        || t.flights.len() != N * (N - 1) / 2
        || t.packages.len() != N - 1
        || t.consent.len() != N
        || t.ready.len() != N
    {
        return Err(INVALID);
    }
    let m = Members {
        devices: bundles
            .iter()
            .map(|b| b.verify(site))
            .collect::<Result<_>>()?,
        entries: t.entries.clone(),
        session: t.session,
        round: t.round,
    };
    for d in &m.devices {
        if let Some(seed) = keys.get(&d.device) {
            d.peer_seed(&seed[..])?
        }
    }
    let mut pairs = BTreeMap::new();
    for f in &t.flights {
        if f.i >= f.r || f.r >= N {
            return Err(INVALID);
        }
        let (forward, back) = inspect_pair(&m, f, keys)?;
        if pairs.insert((f.i, f.r), forward).is_some() {
            return Err(INVALID);
        }
        pairs.insert((f.r, f.i), back);
    }
    let provider = OpenMlsRustCrypto::default();
    *provider.storage().values.write().unwrap() = t.join_state.clone();
    let v = decode(&t.offers)?;
    let offers = v.as_array().ok_or(INVALID)?;
    if offers.len() != N {
        return Err(INVALID);
    }
    let mut challenges = BTreeSet::new();
    let mut leaves = BTreeMap::new();
    let mut refs = BTreeSet::new();
    for (i, o) in offers.iter().enumerate() {
        let [entry, challenge, pk, reference] = fields(o)?;
        let e = id(entry)?;
        let pk = bytes(pk)?;
        let reference = bytes(reference)?;
        verifying(pk)?;
        if e != m.entries[i]
            || !challenges.insert(id(challenge)?)
            || leaves.values().any(|v: &Vec<u8>| v == pk)
        {
            return Err(AUTH);
        }
        leaves.insert(e, pk.to_vec());
        if i == 0 {
            check(reference, &[])?;
            continue;
        }
        let raw = &t.packages[i - 1];
        if raw.len() > MAX_PACKAGE || !refs.insert(reference.to_vec()) {
            return Err(INVALID);
        }
        check(reference, &package_reference(&provider, raw)?)?;
        let kp = KeyPackageIn::tls_deserialize_exact(raw)
            .map_err(|_| INVALID)?
            .validate(provider.crypto(), ProtocolVersion::Mls10)
            .map_err(|_| AUTH)?;
        let leaf = kp.leaf_node();
        let life = kp.life_time();
        if kp.ciphersuite() != SUITE
            || !matches!(
                life.not_after().checked_sub(life.not_before()),
                Some(1..=120)
            )
            || leaf.capabilities().ciphersuites() != capabilities().ciphersuites()
        {
            return Err(AUTH);
        }
        check(
            BasicCredential::try_from(leaf.credential().clone())
                .map_err(|_| AUTH)?
                .identity(),
            &e,
        )?;
        check(leaf.signature_key().as_slice(), pk)?;
    }
    let roster = array(
        m.devices
            .iter()
            .map(|d| b(d.fingerprint))
            .collect::<Vec<_>>(),
    );
    let s = V::Array(vec![
        "chirp-room-security-v1".into(),
        b(site.sid),
        site.origin.as_str().into(),
        ROOM_ID.into(),
        b(m.session),
    ]);
    let binding = hash(&[&array([
        "round".into(),
        s.clone(),
        b(m.round),
        m.target(t.base)?.value(),
        m.members(),
        b(m.join()),
    ])]);
    let intent = hash(&[
        b"chirp-room-security-v1/intent",
        &binding,
        &m.entries[0],
        &roster,
        &t.offers,
    ]);
    let tags = |matrix: &[Vec<u8>], label: &[u8], digest: &Hash| -> Result<()> {
        for (i, row) in matrix.iter().enumerate() {
            if row.len() != 32 * (N - 1) {
                return Err(INVALID);
            }
            for j in 0..N {
                if j != i {
                    let tag = mac(
                        pairs.get(&(i, j)).ok_or(AUTH)?.as_ref(),
                        &[label, digest, &m.entries[i], &m.entries[j]],
                    );
                    let at = 32 * (j - usize::from(i < j));
                    check(&tag[..32], &row[at..at + 32])?;
                }
            }
        }
        Ok(())
    };
    tags(&t.consent, b"round_consent", &intent)?;
    if t.welcome.len() > MAX_OBJECT {
        return Err(INVALID);
    }
    let MlsMessageBodyIn::Welcome(w) = MlsMessageIn::tls_deserialize_exact(&t.welcome)
        .map_err(|_| INVALID)?
        .extract()
    else {
        return Err(AUTH);
    };
    if w.ciphersuite() != SUITE || w.secrets().len() != N - 1 {
        return Err(AUTH);
    }
    for s in w.secrets() {
        if !refs.remove(s.new_member().as_slice()) {
            return Err(AUTH);
        }
    }
    if !refs.is_empty() {
        return Err(AUTH);
    }
    let staged = StagedWelcome::new_from_welcome(
        &provider,
        &MlsGroupJoinConfig::builder().max_past_epochs(0).build(),
        w,
        None,
    )
    .map_err(|_| AUTH)?;
    if staged.welcome_sender_index().u32() != 0 {
        return Err(AUTH);
    }
    let group = staged.into_group(&provider).map_err(|_| AUTH)?;
    if group.ciphersuite() != SUITE || group.epoch().as_u64() != 1 {
        return Err(AUTH);
    }
    check(group.group_id().as_slice(), &intent)?;
    for member in group.members() {
        let cred = BasicCredential::try_from(member.credential).map_err(|_| AUTH)?;
        let e: Id = fixed(cred.identity())?;
        if (member.index.u32() == 0) != (e == m.entries[0]) {
            return Err(AUTH);
        }
        check(&leaves.remove(&e).ok_or(AUTH)?, &member.signature_key)?;
    }
    if !leaves.is_empty() {
        return Err(AUTH);
    }
    let confirmation = hash(&[
        b"chirp-v6-confirmation",
        &intent,
        group.epoch_authenticator().as_slice(),
    ]);
    check(&t.confirmation, &confirmation)?;
    tags(&t.ready, b"round_ready", &confirmation)?;
    let export = |label: &str, context: &[u8]| -> Result<Key> {
        let key = group
            .export_secret(provider.crypto(), label, context, 32)
            .map_err(|_| AUTH)?;
        Ok(Zeroizing::new(fixed(key.as_ref())?))
    };
    // The independent recipient reconstructed the directional secret from
    // the three flights and joined the Welcome from its saved state. Check
    // both reports without calling the production report codec or exporting
    // any verification key from the standalone reviewer.
    let salt = export("chirp-room-security-v1/trust", &confirmation)?;
    for (phase, seq, wire) in [
        ("candidate", 0u64, &t.candidate_box),
        ("active", 1, &t.active_box),
    ] {
        let x = V::Array(vec![
            s.clone(),
            b(binding),
            b(confirmation),
            b(m.round),
            phase.into(),
            b(m.entries[0]),
            b(m.entries[1]),
        ]);
        let key = derive::<32>(
            salt.as_slice(),
            pairs[&(0, 1)].as_slice(),
            &array(["trust-key".into(), x.clone()]),
        );
        let aad = array(["trust-aad".into(), x, seq.into()]);
        let mut iv = [0; 12];
        iv[11] = seq as u8;
        let ct = if seq == 0 {
            wire.as_slice()
        } else {
            check(wire.get(..8).ok_or(INVALID)?, &seq.to_be_bytes())?;
            &wire[8..]
        };
        let mut expected = vec![0; if seq == 0 { 10 } else { 18 }];
        expected[7] = 1;
        check(&open(key.as_slice(), iv, &aad, ct)?, &expected)?;
    }
    // Reconstruct all 90 directed reports from the archived second Welcome.
    // The first sender allocated one base audio sequence. All other senders
    // only requested their first (null audio) lease before the rotation.
    if let Some(base) = t.base {
        let encoded = decode(&t.challenges)?;
        let qs = encoded.as_array().ok_or(INVALID)?;
        if qs.len() != N || t.supplements.len() != N {
            return Err(INVALID);
        }
        let rh = hash(&[&array(["roster".into(), s.clone(), 11.into(), m.members()])]);
        let salt = export("chirp-voice-tree-v2/rotate", &confirmation)?;
        for (i, wire) in t.supplements.iter().enumerate() {
            let row = decode(wire)?;
            let row = row.as_array().ok_or(INVALID)?;
            if row.len() != N - 1 || qs[..i].contains(&qs[i]) {
                return Err(INVALID);
            }
            let mut expected = [0; 19];
            expected[7] = 1;
            expected[10] = 2;
            expected[18] = u8::from(i == 0);
            for j in (0..N).filter(|j| *j != i) {
                let x = V::Array(vec![
                    s.clone(),
                    b(binding),
                    b(confirmation),
                    b(base),
                    b(m.round),
                    b(rh),
                    b(m.entries[i]),
                    b(m.entries[j]),
                    b(hash(&[&t.challenges])),
                    b(id(&qs[j])?),
                ]);
                let key = derive::<32>(
                    salt.as_ref(),
                    pairs[&(i, j)].as_ref(),
                    &array(["rotate-key".into(), x.clone()]),
                );
                let aad = array(["rotate-report".into(), x]);
                let ct = bytes(&row[j - usize::from(i < j)])?;
                check(&open(key.as_ref(), [0; 12], &aad, ct)?, &expected)?;
            }
        }
    }
    if cross_check {
        // Only this standalone, synthetic, offline experiment has a reviewer
        // with retained join state. Pipe one fresh vector to Go in memory.
        use std::io::Write;
        let material = export(
            "chirp-v6-voice-tree-v1",
            &[confirmation.as_slice(), &m.entries[0]].concat(),
        )?;
        let salt = export("chirp-v6-audio-status-v2", &confirmation)?;
        let sample = Zeroizing::new(array([
            b(m.join_input()),
            b(t.offers.as_slice()),
            b(group.epoch_authenticator().as_slice()),
            b(pairs[&(0, 1)].as_ref()),
            b(&t.consent[0][..32]),
            b(&t.ready[0][..32]),
            b(material.as_ref()),
            b(salt.as_ref()),
            b(t.voice.as_slice()),
            b(t.progress.as_slice()),
            b(encode(&m.members())),
            b(t.base.ok_or(STATE)?),
            b(t.challenges.as_slice()),
            b(export("chirp-voice-tree-v2/rotate", &confirmation)?.as_ref()),
            b(t.supplements[0].as_slice()),
        ]));
        std::io::stdout().write_all(&sample).map_err(|_| STATE)?;
    }
    let auth = export("chirp-v6-chat-auth", &confirmation)?;
    let mut chains = m
        .entries
        .iter()
        .map(|e| export("chirp-v6-chat-chain", e))
        .collect::<Result<Vec<_>>>()?;
    let mut seq = [0; N];
    let mut messages = 0;
    let mut descriptors = 0;
    for wire in &t.chat {
        if wire.len() > MAX_CHAT {
            return Err(INVALID);
        }
        let v = decode(wire)?;
        let [head, ct, rows] = fields(&v)?;
        let (h, ct, rows) = (bytes(head)?, bytes(ct)?, bytes(rows)?);
        let v = decode(h)?;
        let [version, digest, e, serial, kind] = fields(&v)?;
        let e = id(e)?;
        let i = m.entries.binary_search(&e).map_err(|_| AUTH)?;
        if num(version)? != 6 || num(serial)? != seq[i] || rows.len() != 33 * (N - 1) {
            return Err(AUTH);
        }
        check(&confirmation, bytes(digest)?)?;
        for j in 0..N {
            if j != i {
                let slot = 33 * (j - usize::from(i < j));
                if rows[slot] != j as u8 {
                    return Err(AUTH);
                }
                let k = derive::<32>(
                    auth.as_ref(),
                    pairs.get(&(i, j)).ok_or(AUTH)?.as_ref(),
                    &[
                        b"chirp-v6-chat-mac".as_slice(),
                        &confirmation,
                        &e,
                        &m.entries[j],
                    ]
                    .concat(),
                );
                check(
                    &mac(k.as_ref(), &[h, ct, &[j as u8]])[..32],
                    &rows[slot + 1..slot + 33],
                )?;
            }
        }
        let next = derive::<64>(&[], chains[i].as_ref(), b"chirp-v6-chat-step");
        let p = Zeroizing::new(open(&next[32..], [0; 12], h, ct)?);
        content(num(kind)?, &p)?;
        if num(kind)? == 1 {
            review_file(&m.file_context(site, i), &p, &t.file_ciphertext)?;
            descriptors += 1
        } else {
            messages += 1
        }
        chains[i].copy_from_slice(&next[..32]);
        seq[i] += 1;
    }
    Ok([
        N,
        t.flights.len(),
        N - 1,
        N * (N - 1),
        N,
        N * (N - 1),
        messages,
        descriptors,
    ])
}
fn experiment_inner() -> Result<()> {
    check_apple_attachment()?;
    let site = identity::Site::new(&random::<32>()?, b"https://fixture.test:443")?;
    let mut people = (0..N)
        .map(|i| fixture(&site, i))
        .collect::<Result<Vec<_>>>()?;
    let absent = people.remove(VICTIM);
    let colluders = people.iter().collect::<Vec<_>>();
    let (bundles, keys) = inputs(&absent.bundle, &colluders);
    let [real, rotated] = record(&site, &bundles, &keys, Some(&absent.seed))?;
    let public = absent.bundle.clone();
    drop(absent); // Wipe before starting the offline experiment.
    let coalition_public = colluders
        .iter()
        .map(|c| c.bundle.clone())
        .collect::<Vec<_>>();
    let [simulated, simulated_next] = SimulateTranscript(&site, &public, &coalition_public)?;
    let m = Members {
        devices: bundles
            .iter()
            .map(|b| b.verify(&site))
            .collect::<Result<_>>()?,
        entries: simulated.entries.clone(),
        session: simulated.session,
        round: simulated.round,
    };
    let r = VERIFIER;
    let i = VICTIM;
    let f = simulated
        .flights
        .iter()
        .find(|f| f.i == i && f.r == r)
        .ok_or(STATE)?;
    // A prerecorded/simulated first flight is not a proof of identity.
    // The new honest endpoint must validate its own fresh challenge.
    let mut honest = m.rooms().remove(r);
    let challenge = honest.connect(
        m.entries[i],
        &m.devices[i],
        secret(&keys, &m.devices[r])?,
        Some(&f.m1),
    )?;
    if challenge == f.m2
        || honest.complete(m.entries[i], &f.m3).is_ok()
        || honest.pair(&m.entries[i]).is_ok()
    {
        return Err(AUTH);
    }
    // Opposite role: an honest initiator also rejects the saved second flight.
    let mut honest = m.rooms().remove(0);
    let opening = honest.connect(
        m.entries[VICTIM],
        &m.devices[VICTIM],
        secret(&keys, &m.devices[0])?,
        None,
    )?;
    let saved = simulated
        .flights
        .iter()
        .find(|f| f.i == 0 && f.r == VICTIM)
        .ok_or(STATE)?;
    if opening == saved.m1 || honest.complete(m.entries[VICTIM], &saved.m2).is_ok() {
        return Err(AUTH);
    }
    // The sender and verifier occupy two of ten slots. Exercise the other
    // eight keys plus one out-of-roster key against fresh verifier state.
    // Later operations here fail without a pair. The active-round controls
    // above separately exercise the recipient MAC checks.
    let outsider = fixture(&site, N)?;
    let attackers = colluders
        .iter()
        .copied()
        .filter(|p| p.bundle.account != bundles[r].account)
        .chain(std::iter::once(&outsider));
    let mut denied = 0;
    for attacker in attackers {
        let peer = attacker.bundle.verify(&site)?;

        let mut verifier = m.rooms().remove(r);
        // First flights use the recipient's public key. The third flight is
        // tied to both pinned certificates and this verifier's new challenge.
        let mut actor = m.chain(i, r);
        let ephemeral = random()?;
        let first = first(&mut actor, &m.devices[r].peer, &random()?, &ephemeral)?;
        let challenge = verifier.connect(
            m.entries[i],
            &m.devices[i],
            secret(&keys, &m.devices[r])?,
            Some(&first),
        )?;
        if open_second(&mut actor, &attacker.seed, &ephemeral, &challenge).is_ok()
            || verifier.complete(m.entries[i], &actor.finish()).is_ok()
        {
            return Err(AUTH);
        }
        if verifier.prepare(m.entries[0]).is_ok() {
            return Err(AUTH);
        }
        if verifier.consent(&simulated.offers).is_ok()
            || verifier
                .activate(&simulated.confirmation, &inbox(&simulated.ready, r), 0)
                .is_ok()
            || verifier
                .chat
                .message(&verifier.media, None, &simulated.chat[0])
                .is_ok()
        {
            return Err(AUTH);
        }
        verifier.discard();
        if peer.device == m.devices[i].device {
            return Err(INVALID);
        }
        denied += 1;
    }
    if denied != 9 {
        return Err(AUTH);
    }
    eprintln!(
        "The verifier rejected fresh handshake attempts using eight other member keys and one extra fixture key."
    );
    eprintln!(
        "Both pqKK roles rejected saved flights. The verifier rejected other recipients' MACs for consent, ready, text and attachment (8/8 each)."
    );
    let actual = review(&site, &bundles, &keys, &real, false)?;
    let synthetic = review(&site, &bundles, &keys, &simulated, false)?;
    if actual != [10, 45, 9, 90, 10, 90, 3, 1] || synthetic != actual {
        return Err(AUTH);
    }
    for (base, next, sample) in [
        (&real, &rotated, true),
        (&simulated, &simulated_next, false),
    ] {
        if next.base != Some(base.round)
            || next.session != base.session
            || next.entries != base.entries
            || review(&site, &bundles, &keys, next, sample)? != actual
        {
            return Err(AUTH);
        }
    }
    for record in [&real, &simulated, &rotated, &simulated_next] {
        for i in 0..if record.base.is_some() { 14 } else { 12 } {
            let mut invalid = record.clone();
            let target = match i {
                0 => &mut invalid.flights[0].m1,
                1 => &mut invalid.flights[1].m2,
                2 => &mut invalid.flights[2].m3,
                3 => &mut invalid.packages[2],
                4 => &mut invalid.consent[4],
                5 => &mut invalid.welcome,
                6 => &mut invalid.ready[4],
                7 => &mut invalid.chat[2],
                8 => &mut invalid.offers,
                9 => &mut invalid.candidate_box,
                10 => &mut invalid.active_box,
                11 => &mut invalid.file_ciphertext,
                12 => &mut invalid.challenges,
                _ => &mut invalid.supplements[VICTIM],
            };
            let last = target.last_mut().ok_or(INVALID)?;
            *last ^= 1;
            if review(&site, &bundles, &keys, &invalid, false).is_ok() {
                return Err(AUTH);
            }
        }
    }
    eprintln!(
        "Both samples passed the same checks on 10 pinned bundles, 45 pqKK exchanges, 9 KeyPackages, \
         90 consent MACs, 10 Welcome leaves, 90 ready MACs, both report phases, 3 texts and 1 attachment. \
         Repeated after rotation including 90 directed supplements per sample. \
         Simulation used public bundles only. Rejected 52/52 transcript mutations. \
         Both Apple descriptors passed, including thumbnail and multi-record authentication. \
         These checks do not prove indistinguishability."
    );
    Ok(())
}
pub fn experiment() {
    experiment_inner().expect("room transcript experiment");
}
