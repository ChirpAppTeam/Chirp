use super::{
    identity::{Device, Site},
    room::Room,
    security::Sas,
    tunnel::Tunnel,
    *,
};
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    ptr, slice,
    sync::{Arc, Mutex},
};
use zeroize::{Zeroize, Zeroizing};

struct Client {
    site: Site,
    tls: Option<Tunnel>,
    sas: Option<Sas>,
    room: Option<Hosted>,
}
struct Hosted {
    room: Arc<Mutex<Room>>,
    chat: Arc<room::Chat>,
    media: Arc<voice::Session>,
}
impl Drop for Hosted {
    fn drop(&mut self) {
        self.media.close()
    }
}
impl Hosted {
    fn new(room: Room) -> Result<Self> {
        let media = room.media.clone();
        let chat = room.chat.clone();
        let room = Arc::new(Mutex::new(room));
        let weak = Arc::downgrade(&room);
        let clock = media.clone();
        std::thread::Builder::new()
            .name("chirp-expiry".into())
            .spawn(move || {
                clock.attach_timer(std::thread::current());
                while let Some(owner) = weak.upgrade() {
                    // Never wait for a group build before expiring active media.
                    let Ok((mut due, _)) = clock.expire() else {
                        clock.close();
                        let mut room = owner.lock().unwrap_or_else(|p| p.into_inner());
                        room.discard();
                        room.retire();
                        break;
                    };
                    match owner.try_lock() {
                        Ok(mut room) => match room.sweep() {
                            Ok(d) => due = due.min(d),
                            Err(_) => {
                                clock.close();
                                room.discard();
                                room.retire();
                                break;
                            }
                        },
                        Err(std::sync::TryLockError::WouldBlock) => due = 0,
                        Err(_) => {
                            clock.close();
                            break;
                        }
                    }
                    drop(owner);
                    let Ok(now) = clock.time() else {
                        clock.close();
                        continue;
                    };
                    // park_timeout may stop in sleep. Recheck continuous time
                    // on every access and bound the idle wake interval on resume.
                    std::thread::park_timeout(std::time::Duration::from_nanos(
                        due.saturating_sub(now).clamp(100_000, 250_000_000),
                    ));
                }
            })
            .map_err(|_| STATE)?;
        Ok(Self { room, media, chat })
    }
}
fn bundle(wire: &[u8]) -> Result<(Id, Vec<u8>, Vec<Vec<u8>>)> {
    let v = decode(wire)?;
    let [a, r, c] = fields(&v)?;
    Ok((id(a)?, bytes(r)?.to_vec(), identity::certificates(c)?))
}
fn u(x: &[u8]) -> Result<u64> {
    Ok(u64::from_be_bytes(fixed(x)?))
}
fn string(x: &[u8]) -> Result<&str> {
    std::str::from_utf8(x).map_err(|_| INVALID)
}
fn device(site: &Site, wire: &[u8]) -> Result<Device> {
    let (a, r, c) = bundle(wire)?;
    identity::chain(site, a, &r, &c)
}
impl Client {
    fn device(&self, wire: &[u8]) -> Result<Device> {
        device(&self.site, wire)
    }
    fn media(&self) -> Result<&Arc<voice::Session>> {
        Ok(&self.room.as_ref().ok_or(STATE)?.media)
    }
    fn sas(&mut self) -> Result<Sas> {
        self.sas.take().ok_or(STATE)
    }
    fn tls(&mut self) -> Result<&mut Tunnel> {
        self.tls.as_mut().ok_or(STATE)
    }
    fn call(&mut self, op: u32, args: &[&[u8]]) -> Result<Vec<u8>> {
        match (op, args) {
            (1, []) | (2, []) => {
                let len = if op == 1 {
                    recovery::ACCOUNT_MATERIAL_LEN
                } else {
                    160
                };
                let mut out = Zeroizing::new(vec![0; len]);
                getrandom::fill(&mut out).map_err(|_| "random source unavailable")?;
                Ok(std::mem::take(&mut *out))
            }
            (3, [seed]) => crypto::public(seed),
            (4, [seed]) => crypto::kem_public(seed),
            (5, [parents, seed, d, s, l, p]) => {
                let (a, r, c) = bundle(parents)?;
                identity::issue(&self.site, a, &r, &c, seed, fixed(d)?, [s, l, p])
            }
            (6, [x]) => Ok(self.device(x)?.description()),
            (7, [a, seed, z]) => identity::revoke(&self.device(a)?, seed, &self.device(z)?),
            (8, [a, z, wire]) => {
                identity::verify_revocation(&self.device(a)?, &self.device(z)?, wire)?;
                Ok(vec![])
            }
            (9, [seed, g, start, end, key]) => {
                identity::delegation(&self.site, seed, u(g)?, u(start)?, u(end)?, key)
            }
            (10, [seed, g, d]) => identity::manifest(&self.site, seed, u(g)?, d),
            (11, [kind, pw, data]) => recovery::encrypt(&self.site, string(kind)?, pw, data),
            (12, [kind, pw, data]) => recovery::decrypt(&self.site, string(kind)?, pw, data),
            (20, [pin, root, der, d, m, g]) => {
                self.tls = None;
                let (t, g) = Tunnel::new(self.site.clone(), pin, root, der, d, m, u(g)?)?;
                self.tls = Some(t);
                Ok(g.to_be_bytes().to_vec())
            }
            (21, [wire]) => {
                let mut t = self.tls.take().ok_or(STATE)?;
                let p = t.feed(wire)?;
                self.tls = Some(t);
                Ok(p)
            }
            (22, []) => self.tls()?.drain(),
            (23, [p]) => self.tls()?.send(p),
            (24, []) => Ok(self.tls()?.binding()?.to_vec()),
            (25, [own, seed, ct]) => Ok(self
                .device(own)?
                .login_response(seed, ct, &self.tls()?.binding()?)?
                .to_vec()),
            (26, []) => {
                self.tls = None;
                Ok(vec![])
            }
            (27, [wire, account, device, root, nonce, floor]) => self.tls()?.verify_status(
                wire,
                fixed(account)?,
                fixed(device)?,
                root,
                fixed(nonce)?,
                u(floor)?,
            ),
            (28, []) => Ok(self.tls()?.online_expiry()?.to_be_bytes().to_vec()),
            (30, [a, z, k]) if self.sas.is_none() => {
                let (s, m) = Sas::start(&self.device(a)?, &self.device(z)?, k)?;
                self.sas = Some(s);
                Ok(m)
            }
            (31, [z, a, k, m]) if self.sas.is_none() => {
                let (s, m) = Sas::respond(&self.device(z)?, &self.device(a)?, k, m)?;
                self.sas = Some(s);
                Ok(m)
            }
            (32, [m]) => {
                let (s, m) = self.sas()?.receive(m)?;
                self.sas = Some(s);
                Ok(m)
            }
            (33, []) => Ok(self.sas.as_ref().ok_or(STATE)?.code()?.as_bytes().to_vec()),
            (34, [code]) => {
                let (s, t) = self.sas()?.confirm(code)?;
                self.sas = Some(s);
                Ok(t)
            }
            (35, [t]) => self.sas()?.finish(t),
            (36, []) => {
                self.sas = None;
                Ok(vec![])
            }
            (37, [candidate, issuer, seed, session]) if self.sas.is_none() => {
                let (s, m) = Sas::candidate_start(
                    &self.site,
                    candidate,
                    &self.device(issuer)?,
                    seed,
                    fixed(session)?,
                )?;
                self.sas = Some(s);
                Ok(m)
            }
            (38, [issuer, candidate, seed, first, session]) if self.sas.is_none() => {
                let (s, m) = Sas::candidate_reply(
                    &self.device(issuer)?,
                    candidate,
                    seed,
                    first,
                    fixed(session)?,
                )?;
                self.sas = Some(s);
                Ok(m)
            }
            (40, [room_id, session, e, x]) if self.room.is_none() => {
                self.room = Some(Hosted::new(Room::new(
                    string(room_id)?,
                    fixed(session)?,
                    fixed(e)?,
                    self.device(x)?,
                )?)?);
                Ok(vec![])
            }
            (45, []) => {
                self.room = None;
                Ok(vec![])
            }
            (64, [round, state]) => self.media()?.begin(fixed(round)?, fixed::<1>(state)?[0]),
            (65, [round, ticket, rest @ ..]) => {
                let media = self.media()?;
                let token = fixed(ticket)?;
                let result = (|| {
                    let [ttl, refresh, boxes, trust] = rest else {
                        return Err(INVALID);
                    };
                    media.finish_permit(
                        fixed(round)?,
                        token,
                        u(ttl)?,
                        u(refresh)?,
                        &decode(boxes)?,
                        &decode(trust)?,
                    )
                })();
                if result.is_err() {
                    media.cancel_ticket(token)
                }
                result
            }
            (70, [round, mask]) => self.media()?.reports(|ledger, now| {
                let rev = ledger.set(fixed(round)?, u16::from_be_bytes(fixed(mask)?), now)?;
                Ok(rev.to_be_bytes().to_vec())
            }),
            (73, [round]) => self
                .media()?
                .reports(|ledger, now| ledger.view(fixed(round)?, now)),
            (66, []) => {
                self.media()?.auth_begin()?;
                Ok(vec![])
            }
            (67, [ms]) => {
                self.media()?.auth_finish(u(ms)?)?;
                Ok(vec![])
            }
            (69, [round, keep]) => {
                let receive = match *keep {
                    [0] => false,
                    [1] => true,
                    _ => return Err(INVALID),
                };
                self.media()?.suspend(fixed(round)?, receive)?;
                Ok(vec![])
            }
            _ => Err("unknown operation, wrong state or arguments"),
        }
    }
}
impl Room {
    #[cfg(test)]
    pub(crate) fn test_call(&mut self, op: u32, args: &[&[u8]]) -> Result<Vec<u8>> {
        self.call(&crate::tests::site(), op, args)
    }
    fn candidate(&mut self, id: &[u8]) -> Result<&mut Self> {
        self.require(fixed(id)?)?;
        Ok(self)
    }
    // A rejected preparation must not leave a usable candidate behind.
    // Check the ID before arming cleanup, so a stale operation cannot
    // discard the replacement or revoke the independent active round.
    fn preparing(
        &mut self,
        id: &[u8],
        f: impl FnOnce(&mut Room) -> Result<Vec<u8>>,
    ) -> Result<Vec<u8>> {
        let room = self.candidate(id)?;
        let switching = room.switching();
        let result = f(room);
        if result.is_err() {
            if switching {
                room.retire();
            } else {
                room.clear_candidate();
            }
        }
        result
    }
    fn call(&mut self, site: &Site, op: u32, args: &[&[u8]]) -> Result<Vec<u8>> {
        match (op, args) {
            // The round guards against stale host calls. Room handles retries
            // and conflicts per peer without cancelling an unrelated group build.
            (41, [round, e, x, k]) => {
                self.candidate(round)?
                    .connect(fixed(e)?, &device(site, x)?, k, None)
            }
            (42, [round, e, x, k, m]) => {
                self.candidate(round)?
                    .connect(fixed(e)?, &device(site, x)?, k, Some(m))
            }
            (43, [round, e, m]) => self.candidate(round)?.complete(fixed(e)?, m),
            (44, [e]) => {
                self.remove(fixed(e)?)?;
                Ok(vec![])
            }
            (46, []) => {
                self.retire();
                Ok(vec![])
            }
            (50, [round, e]) => self.preparing(round, |r| r.prepare(fixed(e)?)),
            (51, [round, offers]) => self.preparing(round, |r| r.consent(offers)),
            (52, [round, tags, input]) => self.preparing(round, |r| r.build(tags, input)),
            (71, [round]) => self.preparing(round, Room::trust_ready),
            (72, [round]) => self.preparing(round, |r| r.trust_check().map(|_| vec![])),
            (60, [round, rest @ ..]) => self.preparing(round, |r| {
                let [h, tags, boxes] = rest else {
                    return Err(INVALID);
                };
                r.verify_ready(h, tags, boxes).map(|_| vec![])
            }),
            (74, [round, rest @ ..]) => self.preparing(round, |r| {
                if !rest.is_empty() {
                    return Err(INVALID);
                }
                r.rotate_challenge()
            }),
            (75, [round, rest @ ..]) => self.preparing(round, |r| {
                let [challenges, state] = rest else {
                    return Err(INVALID);
                };
                r.rotate_report(challenges, fixed::<1>(state)?[0])
            }),
            (53 | 76, [round, rest @ ..]) => self.preparing(round, |r| match (op, rest) {
                (53, [h, tags, grace]) => r.activate(h, tags, u(grace)?).map(|_| vec![]),
                (76, [h, tags, grace, init]) => r.rotate_activate(h, tags, u(grace)?, init),
                _ => Err(INVALID),
            }),
            (54, [round]) => {
                self.candidate(round)?.clear_candidate();
                Ok(vec![])
            }
            (63, [round, rest @ ..]) => {
                let id = fixed(round)?;
                let result = (|| {
                    let [wire, target] = rest else {
                        return Err(INVALID);
                    };
                    let roster = reports::roster(&decode(wire)?)?;
                    let target = reports::Target::parse(&decode(target)?)?;
                    self.start(id, roster, target)?;
                    Ok(vec![])
                })();
                if result.is_err() {
                    self.reject_candidate(id);
                }
                result
            }
            (68, [round]) => {
                self.candidate(round)?.begin_switch()?;
                Ok(vec![])
            }
            _ => Err("unknown operation, wrong state or arguments"),
        }
    }
}
pub struct ChirpMLSContext(Mutex<Client>);
impl ChirpMLSContext {
    fn call(&self, op: u32, args: &[&[u8]]) -> Result<Vec<u8>> {
        let mut client = self.0.lock().map_err(|_| STATE)?;
        if !matches!(op, 41..=44 | 46..=63 | 68 | 71 | 72 | 74..=76) {
            return client.call(op, args);
        }
        // Never hold the client lock while waiting for the room or doing
        // MLS work. Permit and authorization calls need only the media book.
        // Leaving closes this particular session even with a call in flight.
        let hosted = client.room.as_ref().ok_or(STATE)?;
        if let (57..=59, [input]) = (op, args) {
            let (chat, media) = (hosted.chat.clone(), hosted.media.clone());
            drop(client);
            return chat.message(&media, (op != 59).then_some(u64::from(op - 57)), input);
        }
        let (room, media, site) = (
            hosted.room.clone(),
            hosted.media.clone(),
            client.site.clone(),
        );
        drop(client);
        catch_unwind(AssertUnwindSafe(|| {
            // A build may hold the room lock. Withdraw affected media first,
            // then reconcile the links, chat and candidate in room order.
            match (op, args) {
                (44, [entry]) => media.remove_member(fixed(entry)?),
                (46, []) => media.retire(),
                _ => (),
            }
            room.lock().map_err(|_| STATE)?.call(&site, op, args)
        }))
        .unwrap_or_else(|_| {
            media.close();
            Err(voice::VOICE_INTERNAL)
        })
    }

    pub(crate) fn media(&self) -> Result<Arc<voice::Session>> {
        Ok(self.0.lock().map_err(|_| STATE)?.media()?.clone())
    }
}
#[repr(C)]
pub struct ChirpBytes {
    pub ptr: *const u8,
    pub len: usize,
}
#[repr(C)]
pub struct ChirpBuffer {
    pub ptr: *mut u8,
    pub len: usize,
    pub capacity: usize,
}
impl ChirpBytes {
    unsafe fn get(&self) -> Result<&[u8]> {
        if self.len == 0 {
            return Ok(&[]);
        }
        if self.ptr.is_null() || self.len > MAX_OBJECT {
            return Err(INVALID);
        }
        Ok(unsafe { slice::from_raw_parts(self.ptr, self.len) })
    }
}
impl ChirpBuffer {
    fn new(data: Vec<u8>) -> Self {
        // Keep the original allocation. Shrinking a secret Vec into a
        // boxed slice may reallocate and free the first copy without wiping.
        if data.is_empty() {
            return Self {
                ptr: ptr::null_mut(),
                len: 0,
                capacity: 0,
            };
        }
        let (ptr, len, capacity) = data.into_raw_parts();
        Self { ptr, len, capacity }
    }
}
/// # Safety
/// Both inputs must remain readable through this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_mls_new(
    sid: ChirpBytes,
    origin: ChirpBytes,
) -> *mut ChirpMLSContext {
    catch_unwind(|| {
        let site = Site::new(unsafe { sid.get().ok()? }, unsafe { origin.get().ok()? }).ok()?;
        Some(Box::into_raw(Box::new(ChirpMLSContext(Mutex::new(
            Client {
                site,
                tls: None,
                sas: None,
                room: None,
            },
        )))))
    })
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}
/// # Safety
/// Pass a live context, readable inputs and a distinct writable output.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_mls_call(
    ctx: *mut ChirpMLSContext,
    op: u32,
    args: *const ChirpBytes,
    count: usize,
    out: *mut ChirpBuffer,
) -> i32 {
    if out.is_null() {
        return -1;
    }
    unsafe { out.write(ChirpBuffer::new(vec![])) };
    catch_unwind(AssertUnwindSafe(|| {
        let run = || {
            if ctx.is_null() || count > 6 || (count != 0 && args.is_null()) {
                return Err(INVALID);
            }
            let args = if count == 0 {
                &[]
            } else {
                unsafe { slice::from_raw_parts(args, count) }
            };
            let args = args
                .iter()
                .map(|x| unsafe { x.get() })
                .collect::<Result<Vec<_>>>()?;
            // SAFETY: the caller keeps the context alive through this call.
            unsafe { &*ctx }.call(op, &args)
        };
        let result = run();
        let (status, data) = match result {
            Ok(v) => (0, v),
            Err(voice::VOICE_INTERNAL) => (-2, voice::VOICE_INTERNAL.as_bytes().to_vec()),
            Err(e) => (-1, e.as_bytes().to_vec()),
        };
        unsafe { out.write(ChirpBuffer::new(data)) };
        status
    }))
    .unwrap_or_else(|_| {
        if !ctx.is_null() {
            let client = unsafe { &*ctx }.0.lock().unwrap_or_else(|p| p.into_inner());
            if let Ok(media) = client.media() {
                media.close()
            }
        }
        -2
    })
}
/// # Safety
/// Pass only an unmodified output, exactly once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_mls_buffer_free(value: ChirpBuffer) {
    let _ = catch_unwind(|| {
        if !value.ptr.is_null() {
            let mut buf = unsafe { Vec::from_raw_parts(value.ptr, value.len, value.capacity) };
            buf.zeroize();
        }
    });
}
/// # Safety
/// Pass null or an exclusively owned live handle exactly once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn chirp_mls_free(ctx: *mut ChirpMLSContext) {
    let _ = catch_unwind(|| {
        if !ctx.is_null() {
            drop(unsafe { Box::from_raw(ctx) })
        }
    });
}

#[cfg(test)]
pub(crate) fn with_expiry_worker(room: Room) -> impl Drop {
    Hosted::new(room).unwrap()
}

#[test]
fn pair_calls_guard_the_round_and_reuse_only_live_links() {
    let v = crate::tests::vectors();
    let root = crypto::public(&[3; 32]).unwrap();
    let bundle = |certs: &[Vec<u8>]| {
        array([
            b([4; 32]),
            b(&root),
            V::Array(certs.iter().map(b).collect()),
        ])
    };
    let a = bundle(&v[2..3]);
    // Two different accounts are mandatory even when the certificates
    // in the general identity corpus form one delegation chain.
    let peer = crate::tests::device(22);
    let parent = crypto::public(&[80; 32]).unwrap();
    let cert = identity::issue(
        &peer.site,
        peer.account,
        &parent,
        &[],
        &[80; 32],
        peer.device,
        [&peer.sig, &peer.login, &peer.peer],
    )
    .unwrap();
    let z = array([b(peer.account), b(parent), V::Array(vec![b(cert)])]);
    let (i, r) = ([1; 32], [2; 32]);
    let host = |entry, bundle: &[u8]| {
        let mut client = Client {
            site: crate::tests::site(),
            tls: None,
            sas: None,
            room: None,
        };
        let own = client.device(bundle).unwrap();
        let row = V::Array(vec![
            b(entry),
            b(own.account),
            b(own.device),
            b(own.fingerprint),
        ]);
        let room = Room::new("friends", [91; 32], entry, own).unwrap();
        client.room = Some(Hosted::new(room).unwrap());
        (ChirpMLSContext(Mutex::new(client)), row)
    };
    let (mut alice, first) = host(i, &a);
    let (mut bob, second) = host(r, &z);
    let roster = array([first, second]);
    let target = encode(
        &reports::Target {
            kind: reports::Kind::Add,
            revision: 3,
        }
        .value(),
    );
    let (old, new) = ([7; 32], [8; 32]);
    for client in [&mut alice, &mut bob] {
        assert!(client.call(63, &[&old, &roster, &target]).is_err());
        client.call(66, &[]).unwrap();
        client.call(67, &[&600_000u64.to_be_bytes()]).unwrap();
        client.call(63, &[&old, &roster, &target]).unwrap();
    }
    let one = alice.call(41, &[&old, &r, &z, &[12; 64]]).unwrap();
    let two = bob.call(42, &[&old, &i, &a, &[22; 64], &one]).unwrap();
    let three = alice.call(43, &[&old, &r, &two]).unwrap();
    assert!(bob.call(43, &[&old, &i, &three]).unwrap().is_empty());
    for client in [&mut alice, &mut bob] {
        client.call(54, &[&old]).unwrap();
        client.call(63, &[&new, &roster, &target]).unwrap();
        assert!(client.call(54, &[&old]).is_err());
    }
    assert!(alice.call(43, &[&old, &r, &two]).is_err());
    assert!(alice.call(43, &[&new, &r, b"conflict"]).is_err());
    assert_eq!(alice.call(43, &[&new, &r, &two]).unwrap(), three);
    alice.call(50, &[&new, &i]).unwrap();
    bob.call(50, &[&new, &i]).unwrap();

    alice.call(44, &[&r]).unwrap();
    let retry = [9; 32];
    alice.call(63, &[&retry, &roster, &target]).unwrap();
    assert!(alice.call(43, &[&retry, &r, &two]).is_err());
    assert_ne!(alice.call(41, &[&retry, &r, &z, &[12; 64]]).unwrap(), one);
}

#[test]
fn pending_room_work_does_not_serialize_permits_chat_or_frames() {
    use std::time::{Duration, Instant};

    let me = [1; 32];
    let own = crate::tests::device(1);
    let roster = array([V::Array(vec![
        b(me),
        b(own.account),
        b(own.device),
        b(own.fingerprint),
    ])]);
    let target = encode(
        &reports::Target {
            kind: reports::Kind::First,
            revision: 2,
        }
        .value(),
    );
    let mut room = Room::new("friends", [2; 32], me, own).unwrap();
    room.media = voice::Session::new(me, || Ok(1));
    let media = room.media.clone();
    let room = Arc::new(Mutex::new(room));
    let ctx = ChirpMLSContext(Mutex::new(Client {
        site: crate::tests::site(),
        tls: None,
        sas: None,
        room: Some(Hosted {
            room: room.clone(),
            chat: room.lock().unwrap().chat.clone(),
            media: media.clone(),
        }),
    }));
    let (old, next) = ([3; 32], [4; 32]);
    ctx.call(66, &[]).unwrap();
    ctx.call(67, &[&60000u64.to_be_bytes()]).unwrap();
    ctx.call(63, &[&old, &roster, &target]).unwrap();
    let build = |round: &Id, prepared: &[u8]| {
        let offer = fields::<2>(&decode(prepared).unwrap()).unwrap()[0].clone();
        let tags = ctx.call(51, &[round, &array([offer])]).unwrap();
        let result = ctx.call(52, &[round, &tags, &array([])]).unwrap();
        bytes(&fields::<3>(&decode(&result).unwrap()).unwrap()[1])
            .unwrap()
            .to_vec()
    };
    let digest = build(&old, &ctx.call(50, &[&old, &me]).unwrap());
    ctx.call(70, &[&old, &[0; 2]]).unwrap();
    let empty = ctx.call(71, &[&old]).unwrap();
    assert_eq!(empty, array([]));
    ctx.call(60, &[&old, &digest, &[], &empty]).unwrap();
    ctx.call(72, &[&old]).unwrap();
    ctx.call(68, &[&old]).unwrap();
    ctx.call(53, &[&old, &digest, &[], &0u64.to_be_bytes()])
        .unwrap();
    ctx.call(
        63,
        &[
            &next,
            &roster,
            &encode(
                &reports::Target {
                    kind: reports::Kind::Rotate(old),
                    revision: 2,
                }
                .value(),
            ),
        ],
    )
    .unwrap();
    let tx = media.bind(me, true).unwrap();
    media.intent(true, true).unwrap();

    let prepared = std::thread::scope(|scope| {
        // Hold the room until PREPARE has captured this admission. A renewal
        // must complete before we let it acquire the room lock.
        let guard = room.lock().unwrap();
        let owners = Arc::strong_count(&room);
        let prepare = scope.spawn(|| ctx.call(50, &[&next, &me]).unwrap());
        let until = Instant::now() + Duration::from_secs(3);
        while Arc::strong_count(&room) == owners {
            assert!(Instant::now() < until);
            std::thread::yield_now();
        }
        let (done, wait) = std::sync::mpsc::channel();
        let ctx = &ctx;
        scope.spawn(move || {
            ctx.call(57, &[b"while preparing"]).unwrap();
            let request = decode(&ctx.call(64, &[&old, &[0]]).unwrap()).unwrap();
            let ticket = bytes(&fields::<3>(&request).unwrap()[0]).unwrap();
            ctx.call(
                65,
                &[
                    &old,
                    ticket,
                    &3000u64.to_be_bytes(),
                    &1000u64.to_be_bytes(),
                    &array([]),
                    &array([]),
                ],
            )
            .unwrap();
            ctx.call(70, &[&old, &[0; 2]]).unwrap();
            ctx.call(73, &[&old]).unwrap();
            done.send(()).unwrap();
        });
        wait.recv_timeout(Duration::from_secs(3)).unwrap();
        assert!(tx.process(&[248, 1], &mut [0; 32]).is_ok());
        drop(guard);
        prepare.join().unwrap()
    });
    let digest = build(&next, &prepared);
    ctx.call(70, &[&next, &[0; 2]]).unwrap();
    ctx.call(71, &[&next]).unwrap();
    assert!(ctx.call(60, &[&next, &digest, &[0; 32], &empty]).is_err());
    assert!(ctx.call(60, &[&next, &digest, &[], &empty]).is_err());
    assert!(ctx.call(57, &[b"still active"]).is_ok());
    assert!(tx.permitted());
    let next = [5; 32];
    let target = array(["rotate".into(), b(old), 2.into()]);
    ctx.call(63, &[&next, &roster, &target]).unwrap();
    let digest = build(&next, &ctx.call(50, &[&next, &me]).unwrap());
    ctx.call(70, &[&next, &[0; 2]]).unwrap();
    ctx.call(71, &[&next]).unwrap();
    let pending = |op, args: &[&[u8]]| {
        std::thread::scope(|scope| {
            let guard = room.lock().unwrap();
            let owners = Arc::strong_count(&room);
            let operation = scope.spawn(|| ctx.call(op, args));
            let until = Instant::now() + Duration::from_secs(3);
            while Arc::strong_count(&room) == owners {
                assert!(Instant::now() < until && !operation.is_finished());
                std::thread::yield_now();
            }
            let (done, wait) = std::sync::mpsc::channel();
            let ctx = &ctx;
            scope.spawn(move || {
                ctx.call(66, &[]).unwrap();
                ctx.call(67, &[&60000u64.to_be_bytes()]).unwrap();
                let v = decode(&ctx.call(64, &[&old, &[4]]).unwrap()).unwrap();
                let ticket = bytes(&fields::<3>(&v).unwrap()[0]).unwrap();
                ctx.call(
                    65,
                    &[
                        &old,
                        ticket,
                        &3000u64.to_be_bytes(),
                        &1000u64.to_be_bytes(),
                        &array([]),
                        &array([]),
                    ],
                )
                .unwrap();
                done.send(()).unwrap();
            });
            wait.recv_timeout(Duration::from_secs(3)).unwrap();
            tx.process_for_round(&[248], &mut [0; 31], Some(&old))
                .unwrap();
            drop(guard);
            operation.join().unwrap().unwrap()
        })
    };
    let q = pending(74, &[&next]);
    assert_eq!(q.len(), 32);
    ctx.call(60, &[&next, &digest, &[], &empty]).unwrap();
    ctx.call(72, &[&next]).unwrap();
    assert!(ctx.call(68, &[&next]).is_err());
    assert_eq!(pending(75, &[&next, &array([b(&q)]), &[4]]), empty);
    ctx.call(68, &[&next]).unwrap();
    let init = array([
        b(me),
        b(q),
        V::Array(vec![]),
        V::Array(vec![3000.into(), 1000.into()]),
        200.into(),
        100.into(),
        10.into(),
        3000.into(),
        1.into(),
    ]);
    let args: &[&[u8]] = &[&next, &digest, &[], &0u64.to_be_bytes(), &init];
    assert_eq!(
        pending(76, args),
        array([2900.into(), 0.into(), V::Array(vec![])])
    );
    assert!(ctx.call(76, args).is_err());
    assert!(ctx.call(53, &args[..4]).is_err());
    assert!(
        tx.process_for_round(&[248], &mut [0; 31], Some(&old))
            .is_err()
    );
    assert!(
        tx.process_for_round(&[248], &mut [0; 31], Some(&next))
            .is_ok()
    );
    let (_, receipt) = tx.process(&[248, 1], &mut [0; 32]).unwrap();
    ctx.call(44, &[&[9; 32]]).unwrap();
    assert!(tx.valid(receipt));
    std::thread::scope(|scope| {
        let guard = room.lock().unwrap();
        let retire = scope.spawn(|| ctx.call(46, &[]).unwrap());
        let until = Instant::now() + Duration::from_secs(3);
        while tx.permitted() {
            assert!(Instant::now() < until);
            std::thread::yield_now();
        }
        assert!(!tx.valid(receipt));
        drop(guard);
        retire.join().unwrap();
    });
    assert!(ctx.call(57, &[b"retired"]).is_err());
}

#[test]
fn control_abi_distinguishes_clock_failure_from_rejection() {
    let mut room = Room::new("clock", [9; 32], [1; 32], crate::tests::device(1)).unwrap();
    room.media = voice::Session::new([1; 32], || Err("test clock unavailable"));
    let media = room.media.clone();
    let mut ctx = ChirpMLSContext(Mutex::new(Client {
        site: crate::tests::site(),
        tls: None,
        sas: None,
        room: Some(Hosted {
            chat: room.chat.clone(),
            room: Arc::new(Mutex::new(room)),
            media: media.clone(),
        }),
    }));
    for (op, expected) in [(64, -1), (66, -2), (66, -1)] {
        let mut out = ChirpBuffer::new(vec![]);
        // SAFETY: the context and output are live, no arguments are borrowed,
        // and each returned buffer is handed back to this library exactly once.
        unsafe {
            let status = chirp_mls_call(&mut ctx, op, ptr::null(), 0, &mut out);
            chirp_mls_buffer_free(out);
            assert_eq!(status, expected);
        }
    }
    assert!(media.intent(true, true).is_err());
}
