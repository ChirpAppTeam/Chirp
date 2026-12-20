use super::{frame, progress::*, tree::Tree, *};
use crate::security::Pair;
use std::{
    collections::BTreeMap,
    sync::{
        Arc, Mutex, MutexGuard, OnceLock, RwLock, TryLockError,
        atomic::{
            AtomicBool, AtomicU64,
            Ordering::{Relaxed, SeqCst},
        },
    },
    thread::Thread,
};

pub(crate) const VOICE_INTERNAL: &str = "internal voice failure";

#[cfg(test)]
thread_local! { static FAIL_RANDOM: std::cell::Cell<bool> = const { std::cell::Cell::new(false) }; }

fn random_bytes<const N: usize>() -> Result<[u8; N]> {
    #[cfg(test)]
    if FAIL_RANDOM.replace(false) {
        return Err(VOICE_INTERNAL);
    }
    random().map_err(|_| VOICE_INTERNAL)
}

pub(crate) struct MediaRound {
    id: Id,
    c: Hash,
    hard: u64,
    grant: Option<u64>,
    denied: bool,
    tx: Option<Mutex<Box<Tree>>>,
    rx: BTreeMap<Id, Mutex<Receiver>>,
}
struct Receiver {
    plain: Box<Zeroizing<[u8; frame::MAX]>>,
    tree: Box<Tree>,
    channel: Option<Box<Channel>>,
    failures: u32,
    window: u64,
}
impl Receiver {
    fn expire(&mut self, now: u64) -> u64 {
        let mut due = self.tree.expire(now);
        if let Some(channel) = &mut self.channel {
            channel.fresh.expire(now);
            if let Some((_, until)) = channel.fresh.display() {
                due = due.min(until);
            }
        }
        due
    }
}
impl MediaRound {
    pub(crate) fn new(id: Id, c: Hash, hard: u64) -> Self {
        Self {
            id,
            c,
            hard,
            grant: None,
            denied: false,
            tx: None,
            rx: BTreeMap::new(),
        }
    }
    pub(crate) fn add(&mut self, s: Id, export: &[u8], keys: Option<Pair>) {
        let tree = Tree::new(self.c, s, export);
        if let Some(keys) = &keys {
            self.rx.insert(
                s,
                Mutex::new(Receiver {
                    plain: Box::new(Zeroizing::new([0; frame::MAX])),
                    tree,
                    channel: Some(Channel::new(keys)),
                    failures: 0,
                    window: 0,
                }),
            );
        } else {
            self.tx = Some(Mutex::new(tree))
        }
    }
    pub(crate) fn ready(&mut self, t: u64) {
        // Room still signals readiness. It cannot shorten or extend the round.
        debug_assert!(t < self.hard);
    }
    fn deadline(&self) -> u64 {
        self.grant.unwrap_or(self.hard).min(self.hard)
    }
    fn allowed(&self, now: u64) -> bool {
        self.grant.is_some() && now < self.deadline()
    }
    // Room checked the full identities when freezing the target. Check the
    // actual media directions too, before keeping any binding or receive key.
    fn continues(&self, previous: &Self) -> bool {
        self.rx.len() <= previous.rx.len() + 1
            && previous.rx.keys().all(|entry| self.rx.contains_key(entry))
    }
    fn receive_only(mut self, now: u64, until: u64) -> Result<Option<Self>> {
        if self.rx.is_empty() || !self.allowed(now) || until <= now {
            return Ok(None);
        }
        self.tx = None;
        self.grant = Some(self.deadline().min(until));
        for rx in self.rx.values_mut() {
            rx.get_mut().map_err(|_| VOICE_INTERNAL)?.channel = None;
        }
        Ok(Some(self))
    }
    fn install_audio(
        &mut self,
        prev: &mut Self,
        init: &reports::Activation,
        proof: u64,
    ) -> Result<Vec<V>> {
        let mut audio = Vec::with_capacity(self.rx.len());
        // The ordered directions are identical. Compare the last authenticated
        // values before receive_only drops the previous status channels.
        for ((old, new), row) in prev
            .rx
            .values_mut()
            .zip(self.rx.values_mut())
            .zip(&init.rows)
        {
            let mut value = V::Null;
            if let Some(p) = row
                && proof != 0
            {
                let old = old.get_mut().map_err(|_| VOICE_INTERNAL)?;
                let new = new.get_mut().map_err(|_| VOICE_INTERNAL)?;
                let fresh = &mut new.channel.as_mut().ok_or(VOICE_INTERNAL)?.fresh;
                fresh.install(
                    &old.channel.as_ref().ok_or(VOICE_INTERNAL)?.fresh,
                    p.sequence,
                    p.state,
                    proof,
                );
                if let Some((state, _)) = fresh.display() {
                    value = state.into();
                }
            }
            audio.push(value);
        }
        Ok(audio)
    }
    fn expire(&mut self, now: u64) -> Result<u64> {
        let mut d = self.deadline();
        for rx in self.rx.values_mut() {
            d = d.min(rx.get_mut().map_err(|_| VOICE_INTERNAL)?.expire(now))
        }
        Ok(d)
    }
}

#[derive(Default)]
struct Book {
    trust: reports::Ledger,
    active: Option<MediaRound>,
    old: Option<MediaRound>,
    ticket: Option<(Id, u64)>,
    auth: u64,
    auth_start: Option<u64>,
    bindings: BTreeMap<Id, Arc<AtomicU64>>,
    mic: bool,
    listen: bool,
}
impl Book {
    fn clear(&mut self) {
        for token in self.bindings.values() {
            token.store(0, SeqCst)
        }
        self.bindings.clear();
        self.mic = false;
        self.listen = false;
        self.ticket = None;
        self.active = None;
        self.trust.retire();
        self.old = None;
    }
    fn expire(&mut self, now: u64) -> Result<u64> {
        if now >= self.auth || self.active.as_ref().is_some_and(|r| now >= r.deadline()) {
            self.clear()
        }
        if self.old.as_ref().is_some_and(|r| now >= r.deadline()) {
            self.old = None
        }
        let mut d = self.auth;
        for r in self.active.iter_mut().chain(&mut self.old) {
            d = d.min(r.expire(now)?)
        }
        Ok(d)
    }
}
pub struct Session {
    me: Id,
    book: RwLock<Book>,
    transition: Mutex<()>,
    changing: AtomicBool,
    closed: AtomicBool,
    read: fn() -> Result<u64>,
    last: Mutex<u64>,
    wake: OnceLock<Thread>,
    staged: AtomicBool,
    switch_drops: AtomicU64,
}
pub struct Binding {
    pub session: Arc<Session>,
    entry: Id,
    token: Arc<AtomicU64>,
}
#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Failure {
    Stale = 1,
    Denied = 2,
    Auth = 3,
    Buffer = 4,
    TxExhausted = 5,
    Internal = 6,
    Busy = 7,
}
type MediaResult<T> = std::result::Result<T, Failure>;

fn try_direction<T>(direction: &Mutex<T>) -> MediaResult<MutexGuard<'_, T>> {
    direction.try_lock().map_err(|e| match e {
        TryLockError::WouldBlock => Failure::Busy,
        TryLockError::Poisoned(_) => Failure::Internal,
    })
}

#[repr(C)]
#[derive(Default, Copy, Clone)]
pub struct Receipt {
    pub generation: u64,
    pub until: u64,
}
// Each live binding gets a distinct even number, including across admissions.
// Zero cancels a binding permanently. The low bit selects the previous Rx
// for the final check without exposing any room or key identifier to the host.
const PREVIOUS: u64 = 1;
fn fresh_token() -> Result<u64> {
    static NEXT: AtomicU64 = AtomicU64::new(2);
    NEXT.try_update(Relaxed, Relaxed, |n| n.checked_add(2))
        .map_err(|_| VOICE_INTERNAL)
}
impl Session {
    pub(crate) fn new(me: Id, read: fn() -> Result<u64>) -> Arc<Self> {
        Arc::new(Self {
            me,
            book: RwLock::new(Book::default()),
            transition: Mutex::new(()),
            changing: AtomicBool::new(false),
            closed: AtomicBool::new(false),
            read,
            last: Mutex::new(0),
            wake: OnceLock::new(),
            staged: AtomicBool::new(false),
            switch_drops: AtomicU64::new(u64::MAX),
        })
    }
    pub(crate) fn set_staged(&self, staged: bool) {
        self.staged.store(staged, Relaxed);
    }
    // No round ID travels on a frame. Count rejected receives during staging,
    // including early packets, without ever trying staged keys. Off by default.
    pub(crate) fn take_switch_drops(&self, enable: bool) -> u64 {
        let next = if enable { 0 } else { u64::MAX };
        match self.switch_drops.swap(next, Relaxed) {
            u64::MAX => 0,
            n => n,
        }
    }
    pub(crate) fn attach_timer(&self, t: Thread) {
        let _ = self.wake.set(t);
    }
    pub(crate) fn notify(&self) {
        if let Some(t) = self.wake.get() {
            t.unpark()
        }
    }
    pub(crate) fn time(&self) -> Result<u64> {
        self.sample().inspect_err(|_| self.close())
    }
    // Call under the book lock only from edit/with_media. They finish wiping
    // before returning an error, without recursively acquiring the writer.
    fn sample(&self) -> Result<u64> {
        let mut last = self.last.lock().map_err(|_| VOICE_INTERNAL)?;
        if self.closed.load(SeqCst) {
            return Err(STATE);
        }
        match (self.read)() {
            Ok(t) if t >= *last && t <= u64::MAX - 121 * SECOND => {
                *last = t;
                Ok(t)
            }
            _ => {
                self.closed.store(true, SeqCst);
                Err(VOICE_INTERNAL)
            }
        }
    }
    fn read_book(&self) -> MediaResult<std::sync::RwLockReadGuard<'_, Book>> {
        // A timer sweep can briefly hold the writer lock. Retry only lock
        // acquisition, never an allocation, trial, or encryption.
        for _ in 0..32 {
            match self.book.try_read() {
                Ok(book) => return Ok(book),
                Err(std::sync::TryLockError::WouldBlock) => std::thread::yield_now(),
                Err(_) => return Err(Failure::Internal),
            }
        }
        Err(Failure::Busy)
    }
    fn with_media<T>(&self, f: impl FnOnce(&Book) -> MediaResult<T>) -> MediaResult<T> {
        let result = self.read_book().and_then(|book| {
            let result = f(&book);
            if matches!(result, Err(Failure::Internal)) {
                self.closed.store(true, SeqCst);
            }
            result
        });
        if matches!(result, Err(Failure::Internal)) {
            // All trial, direction and reader guards have now been dropped.
            self.close();
        }
        result
    }
    fn shutdown(&self, book: &mut Book) {
        self.closed.store(true, SeqCst);
        self.set_staged(false);
        book.clear();
        book.trust = reports::Ledger::default();
        book.auth = 0;
        book.auth_start = None;
        self.notify();
    }
    fn edit<T>(&self, f: impl FnOnce(&mut Book) -> Result<T>) -> Result<T> {
        let mut book = match self.book.write() {
            Ok(book) => book,
            Err(poisoned) => {
                self.shutdown(&mut poisoned.into_inner());
                return Err(VOICE_INTERNAL);
            }
        };
        if self.closed.load(SeqCst) {
            self.shutdown(&mut book);
            return Err(STATE);
        }
        let result = f(&mut book);
        if matches!(result, Err(VOICE_INTERNAL)) || self.closed.load(SeqCst) {
            self.shutdown(&mut book);
            return result.and(Err(STATE));
        }
        result
    }
    // Stop delivery before waiting for in-flight readers. Refresh receipts
    // under the writer lock, without reviving a concurrently unbound track.
    fn change<T>(&self, f: impl FnOnce(&mut Book) -> Result<T>) -> Result<T> {
        self.change_round(None, f)
    }
    fn change_round<T>(
        &self,
        expected: Option<Id>,
        f: impl FnOnce(&mut Book) -> Result<T>,
    ) -> Result<T> {
        let _serial = self.transition.lock().map_err(|_| {
            self.close();
            VOICE_INTERNAL
        })?;
        // A late 409 must not invalidate new receipts. Activation also
        // holds transition, so the round cannot be replaced under this check.
        if let Some(id) = expected
            && self
                .book
                .read()
                .is_ok_and(|book| book.active.as_ref().is_none_or(|r| r.id != id))
        {
            return Err(STATE);
        }
        self.changing.store(true, SeqCst);
        let result = self.edit(|book| {
            for token in book.bindings.values() {
                let old = token.load(SeqCst);
                if old != 0 {
                    let _ = token.compare_exchange(old, fresh_token()?, SeqCst, SeqCst);
                }
            }
            f(book)
        });
        self.changing.store(false, SeqCst);
        result
    }
    pub(crate) fn retire(&self) {
        let _ = self.change(|b| {
            b.clear();
            Ok(())
        });
    }
    // A denial can precede the ordered decision. Keep the base for activation,
    // but permanently remove its sender and outstanding renewal. Only a
    // verified replacement can retain the existing receive grant.
    pub(crate) fn suspend(&self, id: Id, keep_receive: bool) -> Result<()> {
        self.change_round(Some(id), |b| {
            b.expire(self.sample()?)?;
            let r = b.active.as_mut().filter(|r| r.id == id).ok_or(STATE)?;
            b.ticket = None;
            b.old = None;
            r.tx = None;
            b.trust.cap(0);
            if !keep_receive {
                r.denied = true;
                r.hard = r.deadline();
                r.grant = None;
            }
            Ok(())
        })
    }
    // Ordered chat can straddle a denied send or precede the first renewal.
    // Check the installed round without holding a media lock during chat work.
    pub(crate) fn check_chat(&self, id: Id, sending: bool) -> Result<()> {
        let b = self.book.read().map_err(|_| VOICE_INTERNAL)?;
        let now = self.sample()?;
        let r = b.active.as_ref().filter(|r| r.id == id).ok_or(STATE)?;
        if now >= b.auth || now >= r.deadline() || (sending && r.tx.is_none()) {
            return Err(STATE);
        }
        Ok(())
    }
    // Called before waiting for room preparation. Every retained previous
    // receiver also belongs to the active roster. A pending peer alone must
    // not disturb that roster or its receipts.
    pub(crate) fn remove_member(&self, entry: Id) {
        if entry == self.me {
            self.close();
            return;
        }
        let active = match self.book.read() {
            Ok(b) => b.active.as_ref().is_some_and(|r| r.rx.contains_key(&entry)),
            Err(_) => true,
        };
        if active {
            self.retire();
        }
    }
    pub(crate) fn close(&self) {
        self.closed.store(true, SeqCst);
        self.shutdown(&mut self.book.write().unwrap_or_else(|e| e.into_inner()));
    }
    pub(crate) fn expire(&self) -> Result<(u64, Option<Id>)> {
        self.edit(|b| {
            let now = self.sample()?;
            if b.auth != 0 && now >= b.auth {
                self.closed.store(true, SeqCst);
                return Err(STATE);
            }
            let d = b.expire(now)?;
            Ok((
                if d == 0 { u64::MAX } else { d },
                b.active.as_ref().map(|r| r.id),
            ))
        })
    }
    pub(crate) fn authorized_time(&self) -> Result<u64> {
        self.edit(|b| {
            let now = self.sample()?;
            if now >= b.auth {
                return Err(AUTH);
            }
            Ok(now)
        })
    }
    // Anchor the host's remaining authorization *before* it measures that
    // duration. No cross-platform absolute clock conversion or lease revival.
    pub(crate) fn auth_begin(&self) -> Result<()> {
        self.edit(|b| {
            b.auth_start = Some(self.sample()?);
            Ok(())
        })
    }
    pub(crate) fn auth_finish(&self, ms: u64) -> Result<()> {
        self.change(|b| {
            let now = self.sample()?;
            let start = b.auth_start.take().ok_or(STATE)?;
            let end = start
                .checked_add(ms.checked_mul(MS).ok_or(STATE)?)
                .ok_or(STATE)?;
            if end <= now || (b.auth != 0 && now >= b.auth) {
                self.closed.store(true, SeqCst);
                return Err(STATE);
            }
            b.auth = end;
            b.trust.cap(end);
            self.notify();
            for r in b.active.iter_mut().chain(&mut b.old) {
                r.grant = r.grant.map(|d| d.min(end))
            }
            Ok(())
        })
    }
    pub(crate) fn reports<T>(
        &self,
        f: impl FnOnce(&mut reports::Ledger, u64) -> Result<T>,
    ) -> Result<T> {
        self.edit(|book| {
            let now = self.sample()?;
            book.expire(now)?;
            if now >= book.auth {
                if book.auth != 0 {
                    self.closed.store(true, SeqCst);
                }
                return Err(AUTH);
            }
            f(&mut book.trust, now)
        })
    }
    pub(crate) fn forget_membership(&self) {
        let _ = self.edit(|book| {
            book.trust.forget_membership();
            Ok(())
        });
    }
    pub(crate) fn discard_reports(&self) {
        let _ = self.edit(|book| {
            book.trust.discard();
            Ok(())
        });
    }
    // The host serializes the actual switch sample with 64/75. Take the
    // immutable snapshot under the very same writer as Channel::packet,
    // including in-flight allocations, without disturbing the permit ticket.
    pub(crate) fn rotation_sample(
        &self,
        base: Id,
        id: Id,
        ready: &reports::Prepared,
        state: u8,
    ) -> Result<reports::Freeze> {
        if state > 4 {
            return Err(INVALID);
        }
        self.edit(|book| {
            let at = self.sample()?;
            book.expire(at)?;
            let r = book
                .active
                .as_mut()
                .filter(|r| r.id == base && r.tx.is_some())
                .ok_or(STATE)?;
            book.trust.check(id, ready, at)?;
            let local = book.trust.local(id, at)?;
            let granted = r.allowed(at);
            let mut sequences = Vec::with_capacity(r.rx.len());
            for rx in r.rx.values_mut() {
                let rx = rx.get_mut().map_err(|_| VOICE_INTERNAL)?;
                sequences.push(rx.channel.as_ref().ok_or(VOICE_INTERNAL)?.fresh.sent);
            }
            Ok(reports::Freeze {
                at,
                local,
                granted,
                state: if granted { state } else { 0 },
                sequences,
            })
        })
    }

    pub(crate) fn activate_verified(
        &self,
        mut r: MediaRound,
        base: Option<Id>,
        grace_until: u64,
        ready: reports::Prepared,
        rotation: Option<reports::Activation>,
    ) -> Result<Vec<u8>> {
        let output = self.change(|b| {
            self.set_staged(false);
            let now = self.sample()?;
            b.expire(now)?;
            // The base can expire between the room check and this writer lock.
            if b.active.as_ref().map(|prev| prev.id) != base {
                return Err(STATE);
            }
            if now >= b.auth || now >= r.hard || grace_until > now + SECOND {
                b.clear();
                return Err(STATE);
            }
            if b.active.as_ref().is_some_and(|prev| !r.continues(prev)) {
                b.clear();
                return Err(STATE);
            }
            let end = r.hard.min(b.auth);
            let mut proof = 0;
            if let Some(init) = &rotation {
                let prev = b.active.as_ref().ok_or(STATE)?;
                if init.base != prev.id
                    || prev.denied
                    || now >= init.host_until
                    || r.rx.len() != prev.rx.len()
                    || init.rows.len() != r.rx.len()
                {
                    b.clear();
                    return Err(STATE);
                }
                // A matching 409 consumed the sender but can leave a valid
                // receive-only grant. It cannot authorize the new round.
                let grant = init.grant_until.min(end);
                if prev.tx.is_some() && prev.allowed(now) && grant.saturating_sub(now) / MS > 1000 {
                    r.grant = Some(grant);
                    let until = init.proof_until.min(grant);
                    if until.saturating_sub(now) >= MS {
                        proof = until;
                    }
                }
            }
            // Re-read every floor with renewals excluded. Failure after
            // the ordered decision must not leave an old sender running.
            let trust_fresh = b
                .trust
                .activate(r.id, ready, now, end, rotation.as_ref().map(|a| (a, proof)))
                .inspect_err(|_| b.clear())?;
            let output = if let Some(init) = rotation {
                let prev = b.active.as_mut().ok_or(VOICE_INTERNAL)?;
                let audio = r.install_audio(prev, &init, proof)?;
                let any = trust_fresh || audio.iter().any(|v| !matches!(v, V::Null));
                let grant_ms = r.grant.map_or(0, |d| (d - now) / MS);
                let proof_ms = if any { (proof - now) / MS } else { 0 };
                Some([grant_ms.into(), proof_ms.into(), V::Array(audio)])
            } else {
                None
            };
            b.ticket = None;
            b.old = None;
            if let Some(prev) = b.active.take() {
                b.old = prev.receive_only(now, grace_until.min(b.auth))?;
            }
            b.active = Some(r);
            self.notify();
            Ok(output)
        })?;
        Ok(output.map(array).unwrap_or_default())
    }
    pub(crate) fn intent(&self, mic: bool, listen: bool) -> Result<()> {
        self.change(|b| {
            b.mic = mic;
            b.listen = listen;
            Ok(())
        })
    }
    pub(crate) fn bind(self: &Arc<Self>, entry: Id, tx: bool) -> Result<Arc<Binding>> {
        // Attaching a new participant must not cancel unrelated deliveries.
        let token = self.edit(|b| {
            b.expire(self.sample()?)?;
            let r = b.active.as_ref().ok_or(STATE)?;
            if tx != (entry == self.me) || (!tx && !r.rx.contains_key(&entry)) {
                return Err(AUTH);
            }
            let token = Arc::new(AtomicU64::new(fresh_token()?));
            if let Some(old) = b.bindings.insert(entry, token.clone()) {
                old.store(0, SeqCst)
            }
            Ok(token)
        })?;
        Ok(Arc::new(Binding {
            session: self.clone(),
            entry,
            token,
        }))
    }
    pub(crate) fn begin(&self, id: Id, state: u8) -> Result<Vec<u8>> {
        self.edit(|book| {
            let now = self.sample()?;
            book.expire(now)?;
            let r = book.active.as_mut().filter(|r| r.id == id).ok_or(STATE)?;
            book.ticket = None;
            if state > 4 {
                return Err(INVALID);
            }
            let token = random_bytes::<32>()?;
            if r.tx.is_none() {
                return Err(STATE);
            }
            let trust = book.trust.send(id, now)?;
            let tx =
                r.tx.as_mut()
                    .ok_or(STATE)?
                    .get_mut()
                    .map_err(|_| VOICE_INTERNAL)?;
            let mut packets = Vec::with_capacity(r.rx.len());
            for (peer, rx) in &mut r.rx {
                if r.grant.is_none() {
                    packets.push(V::Null);
                    continue;
                }
                let rx = rx.get_mut().map_err(|_| VOICE_INTERNAL)?;
                let channel = rx.channel.as_mut().ok_or(VOICE_INTERNAL)?;
                packets.push(
                    channel
                        .packet(now, state, &r.c, &self.me, peer, || tx.next)
                        .map_err(|_| VOICE_INTERNAL)?,
                );
            }
            book.ticket = Some((token, now));
            Ok(array([b(token), V::Array(packets), trust]))
        })
    }
    pub(crate) fn cancel_ticket(&self, token: Id) {
        let _ = self.edit(|b| {
            if b.ticket.is_some_and(|(t, _)| t == token) {
                b.ticket = None;
            }
            Ok(())
        });
    }
    pub(crate) fn finish_permit(
        &self,
        id: Id,
        token: Id,
        ttl: u64,
        refresh: u64,
        values: &V,
        trust: &V,
    ) -> Result<Vec<u8>> {
        self.edit(|book| {
            let now = self.sample()?;
            book.expire(now)?;
            let (expected, t) = book.ticket.ok_or(STATE)?;
            if expected != token || book.active.as_ref().is_none_or(|r| r.id != id) {
                return Err(STATE);
            }
            book.ticket = None;
            if !(1..=3000).contains(&ttl) || refresh != 1000 {
                return Err(INVALID);
            }
            let r = book.active.as_mut().ok_or(STATE)?;
            let packets = boxes(values, r.rx.len(), false)?;
            let trust = reports::packets(trust, r.rx.len())?;
            let end = (t + ttl * MS).min(book.auth).min(r.hard);
            if now >= end {
                return Err(STATE);
            }
            // Authenticate before committing. A malformed row rejects the lease,
            // while a bad report affects only its own direction.
            let verified = book.trust.authenticate(trust)?;
            let mut reports = Vec::with_capacity(packets.len());
            for ((peer, rx), packet) in r.rx.iter_mut().zip(packets) {
                let rx = rx.get_mut().map_err(|_| VOICE_INTERNAL)?;
                let channel = rx.channel.as_ref().ok_or(VOICE_INTERNAL)?;
                reports.push(if matches!(packet, V::Null) {
                    None
                } else {
                    Report::decode(&channel.recv, &r.c, peer, &self.me, bytes(packet)?).ok()
                });
            }
            let checked = self.sample()?;
            if checked >= end || checked >= r.deadline() {
                book.expire(checked)?;
                return Err(STATE);
            }
            let mut visible = Vec::with_capacity(packets.len());
            for ((rx, packet), report) in r.rx.values_mut().zip(packets).zip(reports) {
                let rx = rx.get_mut().map_err(|_| VOICE_INTERNAL)?;
                let fresh = &mut rx.channel.as_mut().ok_or(VOICE_INTERNAL)?.fresh;
                if matches!(packet, V::Null) {
                    fresh.visible = None;
                } else if let Some(p) = report
                    && let Some(next) = fresh.receive(p, now, end)
                {
                    rx.tree.progress(next, checked);
                }
                // A shorter permit also caps previously accepted UI state.
                fresh.cap(end);
                visible.push(fresh.display());
            }
            let done = self.sample()?;
            if done >= end || done >= r.deadline() {
                book.expire(done)?;
                return Err(STATE);
            }
            book.trust.receive(verified, now, end)?;
            r.grant = Some(end);
            self.notify();
            let states = visible
                .into_iter()
                .map(|item| match item {
                    Some((state, until)) if until.saturating_sub(done) >= MS => {
                        V::Array(vec![state.into(), ((until - done) / MS).into()])
                    }
                    _ => V::Null,
                })
                .collect();
            // Preserve the two reserved positions in the op 65 response.
            Ok(array([V::Array(states), V::Bool(false), V::Array(vec![])]))
        })
    }
}
impl Binding {
    pub(crate) fn cancel(&self) {
        self.token.store(0, SeqCst)
    }
    fn time(&self) -> MediaResult<u64> {
        self.session.sample().map_err(|e| match e {
            VOICE_INTERNAL => Failure::Internal,
            _ => Failure::Denied,
        })
    }
    fn generation(&self) -> MediaResult<u64> {
        let e = self.token.load(SeqCst);
        if e == 0 || self.session.changing.load(SeqCst) || self.session.closed.load(SeqCst) {
            return Err(Failure::Denied);
        }
        Ok(e)
    }
    // Changes of binding, intent, authorization or round invalidate the
    // generation. Renewals may also shorten the active lease in place.
    fn current(&self, r: Receipt, book: &Book) -> MediaResult<(Id, u64)> {
        let now = self.time()?;
        let active = book.active.as_ref().ok_or(Failure::Denied)?;
        let previous = r.generation & PREVIOUS != 0;
        let source = if previous {
            book.old.as_ref().ok_or(Failure::Denied)?
        } else {
            active
        };
        if now >= r.until
            || now >= book.auth
            || now >= active.deadline()
            || !source.allowed(now)
            || (self.tx() && (previous || !book.mic || active.tx.is_none()))
            || (!self.tx() && (!book.listen || !source.rx.contains_key(&self.entry)))
            || self.generation()? != (r.generation & !PREVIOUS)
        {
            return Err(Failure::Denied);
        }
        let end = r
            .until
            .min(book.auth)
            .min(active.deadline())
            .min(source.deadline());
        Ok((source.id, (end - now) / MS))
    }
    pub(super) fn check_receipt(&self, r: Receipt) -> MediaResult<()> {
        self.session
            .with_media(|book| self.current(r, book).map(|_| ()))
    }
    pub(super) fn valid_source(&self, receipt: Receipt) -> MediaResult<(Id, u64)> {
        if self.tx() {
            return Err(Failure::Denied);
        }
        self.session.with_media(|book| {
            let source = self.current(receipt, book)?;
            if source.1 == 0 {
                return Err(Failure::Denied);
            }
            Ok(source)
        })
    }
    pub(crate) fn valid(&self, r: Receipt) -> bool {
        self.check_receipt(r).is_ok()
    }
    pub(crate) fn permitted(&self) -> bool {
        self.session
            .with_media(|book| {
                let generation = self.generation()?;
                let now = self.time()?;
                let active = book.active.as_ref().ok_or(Failure::Denied)?;
                if now >= book.auth || now >= active.deadline() {
                    return Ok(false);
                }
                let permitted = if self.tx() {
                    book.mic
                        && active.allowed(now)
                        && try_direction(active.tx.as_ref().ok_or(Failure::Denied)?)?.next < END
                } else {
                    book.listen
                        && book
                            .active
                            .iter()
                            .chain(&book.old)
                            .any(|r| r.allowed(now) && r.rx.contains_key(&self.entry))
                };
                Ok(permitted && self.generation()? == generation)
            })
            .unwrap_or(false)
    }
    pub(crate) fn tx(&self) -> bool {
        self.session.me == self.entry
    }
    #[cfg(test)]
    pub(crate) fn process(&self, input: &[u8], out: &mut [u8]) -> MediaResult<(usize, Receipt)> {
        self.process_for_round(input, out, None)
    }
    pub(crate) fn process_for_round(
        &self,
        input: &[u8],
        out: &mut [u8],
        captured_round: Option<&Id>,
    ) -> MediaResult<(usize, Receipt)> {
        let tx = self.tx();
        let n = if tx {
            input.len()
        } else {
            input
                .len()
                .checked_sub(frame::EXTRA)
                .ok_or(Failure::Buffer)?
        };
        if !(1..=frame::MAX).contains(&n) {
            return Err(Failure::Buffer);
        }
        let len = if tx { n + frame::EXTRA } else { n };
        if out.len() < len {
            return Err(Failure::Buffer);
        }
        let out = &mut out[..len];
        let staged = !tx && self.session.staged.load(Relaxed);
        // Sample before even the bounded reader retry. A frame already in
        // this call must never pick up a replacement sending generation.
        let result = self.generation().and_then(|generation| {
            self.session.with_media(|book| {
                if self.generation()? != generation {
                    return Err(Failure::Denied);
                }
                // Compare under the same read guard that selects the send tree.
                if let Some(id) = captured_round
                    && (!tx || book.active.as_ref().map(|round| &round.id) != Some(id))
                {
                    return Err(Failure::Denied);
                }
                self.process_frame(book, generation, input, out)
            })
        });
        if staged && result.is_err() {
            let _ = self
                .session
                .switch_drops
                .try_update(Relaxed, Relaxed, |n| (n < u64::MAX - 1).then(|| n + 1));
        }
        result
    }
    fn process_frame(
        &self,
        book: &Book,
        generation: u64,
        input: &[u8],
        out: &mut [u8],
    ) -> MediaResult<(usize, Receipt)> {
        let len = out.len();
        let now = self.time()?;
        let active = book.active.as_ref().ok_or(Failure::Denied)?;
        if now >= book.auth || now >= active.deadline() {
            return Err(Failure::Denied);
        }
        if self.tx() {
            if !book.mic || !active.allowed(now) || active.tx.is_none() {
                return Err(Failure::Denied);
            }
            let receipt = Receipt {
                generation,
                until: active.deadline().min(book.auth),
            };
            // Keep the session read guard until the private leaf is wiped so
            // concurrent permanent closure drains even post-allocation work.
            let mut scratch = Zeroizing::new([0; frame::MAX + frame::EXTRA]);
            {
                let mut k = Secret::default();
                let mut tx = try_direction(active.tx.as_ref().ok_or(Failure::Internal)?)?;
                if tx.next == END {
                    return Err(Failure::TxExhausted);
                }
                let iv = random_bytes().map_err(|_| Failure::Internal)?;
                self.current(receipt, book)?;
                let i = tx.allocate(&mut k).ok_or(Failure::Internal)?;
                drop(tx);
                frame::seal(
                    &k,
                    &active.c,
                    &self.entry,
                    i,
                    iv,
                    input,
                    &mut scratch[..len],
                )
                .map_err(|_| Failure::Internal)?;
            }
            self.current(receipt, book)?;
            out.copy_from_slice(&scratch[..len]);
            return Ok((len, receipt));
        }
        if !book.listen {
            return Err(Failure::Denied);
        }
        let i = u16::from_be_bytes([input[len + 16], input[len + 17]]) as u32;
        let mut winner = None;
        let mut failure = Failure::Denied;
        let mut budget = None;
        for (source, round) in [(0, Some(active)), (PREVIOUS, book.old.as_ref())] {
            let Some(round) = round else { continue };
            if !round.allowed(now) {
                continue;
            }
            // A new sender has no direction in the previous round.
            let Some(direction) = round.rx.get(&self.entry) else {
                continue;
            };
            let mut rx = try_direction(direction)?;
            let now = self.time()?;
            if now >= book.auth || now >= active.deadline() || self.generation()? != generation {
                return Err(Failure::Denied);
            }
            if !round.allowed(now) {
                continue;
            }
            rx.expire(now);
            // Charge one budget per packet, on the first eligible direction.
            // During the permit gap only the previous Rx is eligible.
            if budget.is_none() {
                budget = Some(direction);
                if now - rx.window >= SECOND {
                    rx.window = now;
                    rx.failures = 0
                }
                if rx.failures >= 64 {
                    return Err(Failure::Busy);
                }
            }
            let receipt = Receipt {
                generation: generation | source,
                until: round.deadline().min(book.auth),
            };
            let mut trial = Trial { rx, receipt };
            let Receiver { tree, plain, .. } = &mut *trial.rx;
            let Some(k) = tree.trial(i, now) else {
                if i >= tree.next {
                    return Err(Failure::Internal);
                }
                if failure != Failure::Auth {
                    failure = Failure::Stale
                }
                continue;
            };
            if frame::open(k, &round.c, &self.entry, input, &mut plain[..len]).is_err() {
                failure = Failure::Auth;
                continue;
            }
            if winner.is_some() {
                return Err(Failure::Auth);
            }
            winner = Some(trial);
        }
        // A valid packet normally fails under the other round during grace.
        // Charge only an entirely unauthenticated packet to the direction.
        let Some(mut trial) = winner else {
            if failure == Failure::Auth
                && let Some(rx) = budget
            {
                match try_direction(rx) {
                    Ok(mut rx) => rx.failures = rx.failures.saturating_add(1),
                    Err(Failure::Busy) => (),
                    Err(e) => return Err(e),
                }
            }
            return Err(failure);
        };
        self.current(trial.receipt, book)?;
        let tree = &mut trial.rx.tree;
        let now = self.time()?;
        if now >= trial.receipt.until || !tree.admissible(i, now) {
            return Err(Failure::Stale);
        }
        let gap = i > tree.next;
        tree.commit(i, now, true, false);
        if gap {
            self.session.notify()
        }
        self.current(trial.receipt, book)?;
        out.copy_from_slice(&trial.rx.plain[..len]);
        Ok((len, trial.receipt))
    }
}
// Holds the direction lock through uniqueness and commit. Every exit wipes
// speculative siblings and the private plaintext, including a second match.
struct Trial<'a> {
    rx: std::sync::MutexGuard<'a, Receiver>,
    receipt: Receipt,
}
impl Drop for Trial<'_> {
    fn drop(&mut self) {
        self.rx.plain.zeroize();
        self.rx.tree.cancel();
    }
}

#[cfg(test)]
mod tests;

#[cfg(test)]
impl MediaRound {
    // Compare private trial leaves in place. No key or fingerprint leaves Rust.
    pub(crate) fn assert_shared_direction(&self, receiver: &Self, entry: Id) {
        let mut tx = self.tx.as_ref().unwrap().lock().unwrap();
        let mut rx = receiver.rx[&entry].lock().unwrap();
        let tree = &mut rx.tree;
        for n in [0, 32768, 65535] {
            assert!(
                check(
                    tx.trial(n, 0).unwrap().bytes(),
                    tree.trial(n, 0).unwrap().bytes()
                )
                .is_ok()
            );
            tx.cancel();
            tree.cancel();
        }
    }
}
