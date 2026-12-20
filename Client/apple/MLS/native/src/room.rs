use super::{
    crypto::*,
    identity::Device,
    security::{Initiator, Pair, Responder},
    *,
};
use ::tls_codec::{Deserialize as _, Serialize as _};
use openmls::prelude::*;
use openmls_rust_crypto::OpenMlsRustCrypto;
use openmls_traits::{
    OpenMlsProvider,
    signatures::{Signer, SignerError},
};
use std::collections::{BTreeMap, BTreeSet};
use zeroize::{Zeroize, Zeroizing};

use crate::{
    clock::continuous_ns,
    reports::{self, Identity, Roster, Target},
    voice::{MediaRound, Session},
};
#[cfg(test)]
use std::cell::Cell;
use std::sync::{Arc, Mutex, MutexGuard};
pub const MAX_ROOM_MEMBERS: usize = 10;
const SUITE: Ciphersuite = Ciphersuite::MLS_256_MLKEM1024_AES256GCM_SHA384_MLDSA87;
const MAX_PACKAGE: usize = 32 * 1024;
const MAX_LEAF_LIFETIME_SECS: u64 = 120;
const PEER_CLOCK_SKEW_SECS: u64 = 4;
const MAX_CHAT: usize = 16 * 1024;

// BTreeMap moves values when inserting, removing and dropping entries. Keep
// long-lived secrets at stable addresses so zeroization reaches their storage.
enum Handshake {
    Initiating(Box<Initiator>),
    Responding(Box<Responder>),
}
// Retries need only the input digest and the public wire response.
struct Flight {
    input: Hash,
    output: Vec<u8>,
}
impl Flight {
    fn replay(&self, input: &Hash) -> Result<Vec<u8>> {
        check(&self.input, input)?;
        Ok(self.output.clone())
    }
}
struct Link {
    identity: Identity,
    pair: Box<Pair>,
    connect: Flight,
    finish: Flight,
}
impl Link {
    fn matches(&self, identity: &Identity) -> bool {
        self.identity == *identity
    }
}
pub struct Room {
    room_id: String,
    session: Id,
    entry: Id,
    own: Device,
    links: BTreeMap<Id, Link>,
    pub media: Arc<Session>,
    candidate: Option<Candidate>,
    history: Option<(u64, Roster)>,
    withdrawn: BTreeSet<Id>,
    seen: BTreeSet<Id>,
    confirmations: BTreeSet<Hash>,
    pending: Option<Pending>,
    staged: Option<Staged>,
    pub(crate) chat: Arc<Chat>,
}
struct Candidate {
    id: Id,
    roster: Roster,
    target: Target,
    context: reports::Context,
    hard: u64,
    // Cancellation drops all unfinished KEM state. Only completed pairs
    // and their replay records move into Room::links.
    handshakes: BTreeMap<Id, (Handshake, Flight)>,
}
struct Staged {
    round: Round,
    media: MediaRound,
    trust: reports::Prepared,
    rotation: Option<reports::Rotation>,
    checked: bool,
    switch_start: Option<u64>,
}
impl Drop for Room {
    fn drop(&mut self) {
        self.close()
    }
}
impl Room {
    pub fn new(room_id: &str, session: Id, entry: Id, own: Device) -> Result<Self> {
        // Match store.ValidRoomID exactly. Keep the local selection for every
        // round, including solo rounds and same-roster rekeys.
        if !(1..=64).contains(&room_id.len())
            || !room_id
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
        {
            return Err(INVALID);
        }
        Ok(Self {
            room_id: room_id.into(),
            session,
            entry,
            own,
            links: BTreeMap::new(),
            media: Session::new(entry, continuous_ns),
            candidate: None,
            history: None,
            withdrawn: BTreeSet::new(),
            seen: BTreeSet::new(),
            confirmations: BTreeSet::new(),
            pending: None,
            staged: None,
            chat: Arc::new(Chat {
                entry,
                round: Mutex::new(None),
            }),
        })
    }
    fn close(&mut self) {
        self.media.close();
        // Dropping each box wipes its Zeroizing keys in place.
        self.links.clear();
        self.history = None;
        self.clear_candidate();
        self.chat.clear();
    }
    fn time(&mut self) -> Result<u64> {
        self.media.time().inspect_err(|_| self.close())
    }
    pub fn sweep(&mut self) -> Result<u64> {
        let (mut next, active) = self.media.expire().inspect_err(|_| self.close())?;
        if self
            .chat
            .lock()?
            .as_ref()
            .is_some_and(|r| Some(r.id) != active)
        {
            // A preparation based on a lost round cannot become a fresh admission.
            self.clear_candidate();
            self.chat.clear();
        }
        let now = self.time()?;
        if let Some(c) = &self.candidate {
            if now >= c.hard {
                self.clear_candidate()
            } else {
                next = next.min(c.hard)
            }
        }
        Ok(next)
    }
    // Site, room and session are fixed by Room::new. The host supplies its
    // currently trusted identities and calls remove on withdrawal of trust.
    // Absence from a target only proves departure for an active member.
    fn reconcile_roster(&mut self, roster: &Roster) -> Result<()> {
        let mut conflict = false;
        let keep = if let Some(active) = self.chat.lock()?.as_ref() {
            let mut keep = true;
            for (entry, identity) in &active.roster {
                if let Some(target) = roster.get(entry) {
                    if target == identity
                        && (*entry == self.entry
                            || self.links.get(entry).is_some_and(|l| l.matches(identity)))
                    {
                        continue;
                    }
                    conflict = true;
                }
                self.links.remove(entry);
                keep = false;
            }
            keep
        } else {
            true
        };
        if !keep {
            self.retire();
        }
        for (entry, identity) in roster {
            if self
                .links
                .get(entry)
                .is_some_and(|link| !link.matches(identity))
            {
                self.links.remove(entry);
                conflict = true;
            }
        }
        if conflict || roster.get(&self.entry) != Some(&Identity::from(&self.own)) {
            self.clear_candidate();
            return Err(AUTH);
        }
        Ok(())
    }
    pub fn start(&mut self, id: Id, roster: Roster, target: Target) -> Result<()> {
        self.sweep()?;
        // A delayed call for a discarded round says nothing about current trust.
        let current = self.candidate.as_ref().is_some_and(|c| c.id == id);
        if !current && self.seen.contains(&id) {
            return Err(STATE);
        }
        self.reconcile_roster(&roster)?;
        if current {
            if self
                .candidate
                .as_ref()
                .is_some_and(|c| c.roster == roster && c.target == target)
            {
                return Ok(());
            }
            self.clear_candidate();
            return Err(AUTH);
        }
        if roster.len() > MAX_ROOM_MEMBERS {
            return Err("ROOM_FULL");
        }
        if roster.keys().any(|entry| self.withdrawn.contains(entry)) {
            return Err(AUTH);
        }
        let active = self.chat.lock()?.as_ref().map(|r| r.id);
        target.validate(&roster, self.history.as_ref(), active)?;
        let context = reports::Context::new(
            &self.own.site,
            &self.room_id,
            self.session,
            id,
            &roster,
            target,
            self.entry,
        )?;
        let now = self.media.authorized_time()?;
        self.seen.insert(id);
        self.clear_candidate();
        let hard = now + 120_000_000_000;
        self.media.reports(|ledger, _| {
            ledger.prepare(id, context.scope, hard);
            Ok(())
        })?;
        self.candidate = Some(Candidate {
            id,
            roster,
            target,
            context,
            hard,
            handshakes: BTreeMap::new(),
        });
        self.media.notify();
        Ok(())
    }
    pub fn require(&mut self, id: Id) -> Result<()> {
        self.sweep()?;
        if self.candidate.as_ref().is_none_or(|c| c.id != id) {
            return Err(STATE);
        }
        Ok(())
    }
    pub fn connect(
        &mut self,
        entry: Id,
        peer: &Device,
        seed: &[u8],
        first: Option<&[u8]>,
    ) -> Result<Vec<u8>> {
        self.sweep()?;
        let identity = Identity::from(peer);
        if entry == self.entry {
            return Err(AUTH);
        }
        let c = self.candidate.as_mut().ok_or(STATE)?;
        let expected = c.roster.get(&entry).ok_or(AUTH)?;
        if peer.site != self.own.site || *expected != identity {
            self.remove(entry)?;
            return Err(AUTH);
        }
        let input = hash(&[&[u8::from(first.is_some())], first.unwrap_or_default()]);
        if let Some(link) = self.links.get(&entry) {
            if !link.matches(&identity) {
                return Err(AUTH);
            }
            return link.connect.replay(&input);
        }
        if let Some((_, flight)) = c.handshakes.get(&entry) {
            let result = flight.replay(&input);
            if result.is_err() {
                c.handshakes.remove(&entry);
            }
            return result;
        }
        if self.pending.is_some() || self.staged.is_some() {
            return Err(STATE);
        }
        let me = (&self.own, self.entry);
        let other = (peer, entry);
        let (state, wire) = if let Some(first) = first {
            let (r, msg) = Responder::respond(&self.session, other, me, seed, first)?;
            (Handshake::Responding(r), msg)
        } else {
            let (i, msg) = Initiator::start(&self.session, me, other, seed)?;
            (Handshake::Initiating(i), msg)
        };
        self.sweep()?;
        let c = self.candidate.as_mut().ok_or(STATE)?;
        let flight = Flight {
            input,
            output: wire.clone(),
        };
        c.handshakes.insert(entry, (state, flight));
        Ok(wire)
    }
    pub fn complete(&mut self, entry: Id, wire: &[u8]) -> Result<Vec<u8>> {
        self.sweep()?;
        let c = self.candidate.as_mut().ok_or(STATE)?;
        let &identity = c.roster.get(&entry).ok_or(AUTH)?;
        let input = hash(&[wire]);
        if let Some(link) = self.links.get(&entry) {
            if !link.matches(&identity) {
                return Err(AUTH);
            }
            return link.finish.replay(&input);
        }
        let round = c.id;
        let (state, connect) = c.handshakes.remove(&entry).ok_or(STATE)?;
        let (pair, msg) = match state {
            Handshake::Initiating(i) => i.finish(wire)?,
            Handshake::Responding(r) => (r.finish(wire)?, vec![]),
        };
        let link = Link {
            identity,
            pair: Box::new(pair),
            connect,
            finish: Flight {
                input,
                output: msg.clone(),
            },
        };
        self.require(round)?;
        self.links.insert(entry, link);
        Ok(msg)
    }
    pub fn remove(&mut self, entry: Id) -> Result<()> {
        if entry == self.entry {
            self.close();
            return Ok(());
        }
        self.links.remove(&entry);
        let formal = self
            .history
            .as_ref()
            .is_some_and(|(_, roster)| roster.contains_key(&entry));
        if formal {
            self.withdrawn.insert(entry);
        }
        if self
            .candidate
            .as_ref()
            .is_some_and(|c| c.roster.contains_key(&entry))
        {
            self.clear_candidate();
        }
        if self
            .chat
            .lock()?
            .as_ref()
            .is_some_and(|round| round.roster.contains_key(&entry))
        {
            self.retire();
        }
        if formal {
            self.media.forget_membership();
        }
        Ok(())
    }
    fn pair(&self, entry: &Id) -> Result<&Pair> {
        let roster = &self.candidate.as_ref().ok_or(STATE)?.roster;
        let identity = roster.get(entry).ok_or(AUTH)?;
        let link = self
            .links
            .get(entry)
            .filter(|l| l.matches(identity))
            .ok_or(AUTH)?;
        Ok(&link.pair)
    }
    fn peers(&self) -> Result<impl Iterator<Item = &Id>> {
        let roster = &self.candidate.as_ref().ok_or(STATE)?.roster;
        Ok(roster.keys().filter(|e| **e != self.entry))
    }
    pub fn discard(&mut self) {
        // The expiry worker calls this after closing the admission. In that
        // case even established links must be erased while the host still
        // holds the room. Ordinary candidate cancellation keeps them.
        self.clear_candidate();
        if self.media.time().is_err() {
            self.close();
        }
    }
    pub fn reject_candidate(&mut self, id: Id) {
        if self.candidate.as_ref().is_some_and(|c| c.id == id) {
            self.clear_candidate();
        }
    }
    pub fn clear_candidate(&mut self) {
        self.media.set_staged(false);
        self.media.discard_reports();
        self.candidate = None;
        self.pending = None;
        self.staged = None
    }
    pub fn retire(&mut self) {
        self.media.retire();
        self.chat.clear();
        self.clear_candidate();
    }
    pub fn prepare(&mut self, creator: Id) -> Result<Vec<u8>> {
        self.sweep()?;
        let c = self.candidate.as_ref().ok_or(STATE)?;
        let id = c.id;
        if c.roster.keys().next() != Some(&creator)
            || self.pending.is_some()
            || self.staged.is_some()
        {
            return Err(STATE);
        }
        for entry in self.peers()? {
            self.pair(entry)?;
        }

        // Allocate in place so moving a pending round cannot leave old seed
        // copies behind in stack frames or in the previous slot.
        let mut signer = LeafSigner(Box::new(Zeroizing::new([0; 32])));
        getrandom::fill(signer.0.as_mut().as_mut()).map_err(|_| "random source unavailable")?;
        let pk = public(signer.0.as_slice())?;
        // Each device can pass the login clock check at +/-2 seconds. A
        // slower peer must be able to validate both a fresh KeyPackage and
        // the creator's leaf in Welcome. Keep the margin inside the 120s cap.
        let start = now()?.saturating_sub(PEER_CLOCK_SKEW_SECS);
        let lifetime = Lifetime::init(
            start,
            start.checked_add(MAX_LEAF_LIFETIME_SECS).ok_or(STATE)?,
        );
        // Install the storage wipe guard before OpenMLS writes any private
        // material. Even a failed preparation drops the whole temporary store.
        let mut pending = Pending {
            provider: OpenMlsRustCrypto::default(),
            signer,
            creator,
            lifetime,
            challenge: 0,
            offer: V::Null,
            intent: None,
        };
        let provider = &pending.provider;
        let package = if creator == self.entry {
            vec![]
        } else {
            KeyPackage::builder()
                .key_package_lifetime(lifetime)
                .leaf_node_capabilities(capabilities())
                .build(
                    SUITE,
                    provider,
                    &pending.signer,
                    credential(self.entry, &pk),
                )
                .map_err(|_| "key package creation failed")?
                .key_package()
                .tls_serialize_detached()
                .map_err(|_| INVALID)?
        };
        if package.len() > MAX_PACKAGE {
            return Err(INVALID);
        }
        let reference = if package.is_empty() {
            vec![]
        } else {
            package_reference(provider, &package)?
        };
        pending.challenge = self.time()?;
        let offer = V::Array(vec![b(self.entry), b(random::<32>()?), b(pk), b(reference)]);
        let result = array([offer.clone(), b(package)]);
        pending.offer = offer;
        self.require(id)?;
        self.pending = Some(pending);
        Ok(result)
    }
    pub fn consent(&mut self, offers: &[u8]) -> Result<Vec<u8>> {
        self.sweep()?;
        let p = self.pending.as_ref().ok_or(STATE)?;
        if p.intent.is_some() {
            return Err(STATE);
        }
        let v = decode(offers)?;
        let list = v.as_array().ok_or(INVALID)?;
        let candidate = self.candidate.as_ref().ok_or(STATE)?;
        let round = candidate.id;
        if list.len() != candidate.roster.len() {
            return Err(AUTH);
        }
        let mut members = BTreeMap::new();
        let mut seen = BTreeSet::new();
        let mut roster = Vec::with_capacity(list.len());
        for (offer, (entry, identity)) in list.iter().zip(&candidate.roster) {
            let [e, challenge, pk, reference] = fields(offer)?;
            let (e, pk, reference) = (id(e)?, bytes(pk)?, bytes(reference)?);
            verifying(pk)?;
            if !seen.insert(id(challenge)?.to_vec())
                || !seen.insert(pk.to_vec())
                || reference.len() != if e == p.creator { 0 } else { 48 }
                || e != *entry
                || (e == self.entry && offer != &p.offer)
            {
                return Err(AUTH);
            }
            roster.push(b(identity.fingerprint));
            members.insert(
                e,
                Member {
                    pk: pk.to_vec(),
                    reference: reference.to_vec(),
                },
            );
        }
        let digest = self.intent_hash(&p.creator, &array(roster), offers);
        let tags = self.tags(b"round_consent", &digest)?;
        self.require(round)?;
        self.pending.as_mut().ok_or(STATE)?.intent = Some(Intent { digest, members });
        Ok(tags)
    }
    fn intent_hash(&self, creator: &Id, roster: &[u8], offers: &[u8]) -> Hash {
        hash(&[
            b"chirp-room-security-v1/intent",
            &self
                .candidate
                .as_ref()
                .expect("frozen roster")
                .context
                .binding,
            creator,
            roster,
            offers,
        ])
    }
    // Rows are ordered by entry, excluding self. Each row is the 32-byte
    // tag addressed to us from exactly that peer. No partial quorum.
    fn tags(&self, label: &[u8], digest: &Hash) -> Result<Vec<u8>> {
        let mut out =
            Vec::with_capacity(32 * (self.candidate.as_ref().ok_or(STATE)?.roster.len() - 1));
        for e in self.peers()? {
            out.extend_from_slice(
                &mac(
                    self.pair(e)?.send.as_ref(),
                    &[label, digest, &self.entry, e],
                )[..32],
            )
        }
        Ok(out)
    }
    fn verify_tags(&self, label: &[u8], digest: &Hash, tags: &[u8]) -> Result<()> {
        let count = self.candidate.as_ref().ok_or(STATE)?.roster.len() - 1;
        if tags.len() != 32 * count {
            return Err(AUTH);
        }
        for (e, tag) in self.peers()?.zip(tags.as_chunks::<32>().0) {
            check(
                &mac(
                    self.pair(e)?.recv.as_ref(),
                    &[label, digest, e, &self.entry],
                )[..32],
                tag,
            )?;
        }
        Ok(())
    }
    pub fn build(&mut self, tags: &[u8], input: &[u8]) -> Result<Vec<u8>> {
        let result = self.build_once(tags, input);
        if result.is_err() {
            self.clear_candidate()
        }
        result
    }
    fn build_once(&mut self, tags: &[u8], input: &[u8]) -> Result<Vec<u8>> {
        self.sweep()?;
        let mut p = self.pending.take().ok_or(STATE)?;
        p.lifetime.validate().map_err(|_| AUTH)?;
        let intent = p.intent.take().ok_or(STATE)?;
        self.verify_tags(b"round_consent", &intent.digest, tags)?;
        let (group, welcome) = if p.creator == self.entry {
            p.create(&intent, input)?
        } else {
            (p.join(&intent, input)?, vec![])
        };
        if group.ciphersuite() != SUITE
            || group.group_id().as_slice() != intent.digest
            || group.epoch().as_u64() != u64::from(intent.members.len() > 1)
        {
            return Err(AUTH);
        }
        // Every candidate is a fresh group with the creator at leaf zero.
        // Its leaves must follow the same order as offers, packages and tags.
        let candidate = self.candidate.as_ref().ok_or(STATE)?;
        let mut actual = group.members();
        for (index, entry) in candidate.roster.keys().enumerate() {
            let m = actual.next().ok_or(AUTH)?;
            let credential = BasicCredential::try_from(m.credential).map_err(|_| AUTH)?;
            if m.index.u32() as usize != index
                || credential.identity() != entry
                || m.signature_key != intent.members.get(entry).ok_or(AUTH)?.pk
            {
                return Err(AUTH);
            }
        }
        if actual.next().is_some() {
            return Err(AUTH);
        }
        drop(actual);
        let confirmation = hash(&[
            b"chirp-v6-confirmation",
            &intent.digest,
            group.epoch_authenticator().as_slice(),
        ]);
        let export = |label: &str, context: &[u8]| -> Result<Key> {
            let data = group
                .export_secret(p.provider.crypto(), label, context, 32)
                .map_err(|_| AUTH)?;
            Ok(Zeroizing::new(fixed(data.as_ref())?))
        };
        if !self.confirmations.insert(confirmation) {
            return Err(STATE);
        }
        let hard = candidate.hard;
        let mut media = MediaRound::new(candidate.id, confirmation, hard);
        let auth = export("chirp-v6-chat-auth", &confirmation)?;
        let audio = export("chirp-v6-audio-status-v2", &confirmation)?;
        let salt = export(reports::EXPORT, &confirmation)?;
        let rotation = match candidate.target.kind {
            reports::Kind::Rotate(base) => Some(reports::Rotation::new(
                base,
                export(reports::ROTATE_EXPORT, &confirmation)?,
            )),
            _ => None,
        };
        let mut trust = reports::Prepared::new(candidate.context.scope, p.challenge);
        let mut senders = BTreeMap::new();
        for e in candidate.roster.keys() {
            let (keys, status) = if *e == self.entry {
                (None, None)
            } else {
                let pair = self.pair(e)?;
                trust.add(
                    &candidate.context,
                    &confirmation,
                    &salt,
                    pair,
                    &self.entry,
                    e,
                );
                let directions = |salt: &Key, label: &[u8]| {
                    let key = |k: &Key, a: &Id, z: &Id| {
                        derive(
                            salt.as_ref(),
                            k.as_ref(),
                            &[label, &confirmation, a, z].concat(),
                        )
                    };
                    Pair {
                        send: key(&pair.send, &self.entry, e),
                        recv: key(&pair.recv, e, &self.entry),
                    }
                };
                (
                    Some(directions(&auth, b"chirp-v6-chat-mac")),
                    Some(Pair {
                        send: voice::status_key(
                            &*audio,
                            &*pair.send,
                            &confirmation,
                            &self.entry,
                            e,
                        ),
                        recv: voice::status_key(
                            &*audio,
                            &*pair.recv,
                            &confirmation,
                            e,
                            &self.entry,
                        ),
                    }),
                )
            };
            {
                let m = export(
                    "chirp-v6-voice-tree-v1",
                    &[confirmation.as_slice(), e].concat(),
                )?;
                media.add(*e, &*m, status);
            }
            senders.insert(
                *e,
                Box::new(Sender {
                    chain: export("chirp-v6-chat-chain", e)?,
                    seq: 0,
                    keys,
                }),
            );
        }
        drop(salt);
        drop(audio);
        drop(auth);
        let ready = self.tags(b"round_ready", &confirmation)?;
        let round = Round {
            id: candidate.id,
            roster: candidate.roster.clone(),
            confirmation,
            senders,
        };
        let result = array([b(welcome), b(confirmation), b(ready)]);
        drop(group);
        drop(p);
        self.require(round.id)?;
        let t = self.time()?;
        if t >= hard {
            return Err(STATE);
        }
        media.ready(t);
        self.staged = Some(Staged {
            round,
            media,
            trust,
            rotation,
            checked: false,
            switch_start: None,
        });
        self.media.set_staged(true);
        self.media.notify();
        Ok(result)
    }
    pub fn trust_ready(&mut self) -> Result<Vec<u8>> {
        self.sweep()?;
        let staged = self.staged.as_mut().ok_or(STATE)?;
        let row = self
            .media
            .reports(|ledger, now| ledger.local(staged.round.id, now))?;
        staged.trust.ready(row)
    }
    fn ready_tags(&self, confirmation: &[u8], tags: &[u8]) -> Result<()> {
        let digest = &self.staged.as_ref().ok_or(STATE)?.round.confirmation;
        check(digest, confirmation)?;
        self.verify_tags(b"round_ready", digest, tags)
    }
    pub fn verify_ready(&mut self, confirmation: &[u8], tags: &[u8], packets: &[u8]) -> Result<()> {
        self.sweep()?;
        self.ready_tags(confirmation, tags)?;
        let staged = self.staged.as_mut().ok_or(STATE)?;
        staged.trust.verify(packets)?;
        self.media
            .reports(|ledger, now| ledger.check(staged.round.id, &staged.trust, now))
    }
    pub fn trust_check(&mut self) -> Result<()> {
        self.sweep()?;
        let staged = self.staged.as_mut().ok_or(STATE)?;
        self.media
            .reports(|ledger, now| ledger.check(staged.round.id, &staged.trust, now))?;
        staged.checked = true;
        Ok(())
    }
    pub fn switching(&self) -> bool {
        self.staged
            .as_ref()
            .is_some_and(|s| s.switch_start.is_some())
    }
    pub fn rotate_challenge(&mut self) -> Result<Vec<u8>> {
        let now = self.media.authorized_time()?;
        let staged = self
            .staged
            .as_mut()
            .filter(|s| s.trust.sent_ready())
            .ok_or(STATE)?;
        let rotation = staged.rotation.as_mut().ok_or(STATE)?;
        Ok(rotation.challenge(now)?.to_vec())
    }
    pub fn rotate_report(&mut self, challenges: &[u8], state: u8) -> Result<Vec<u8>> {
        let result = self.freeze_report(challenges, state);
        if result.is_err() {
            self.clear_candidate();
        }
        result
    }
    fn freeze_report(&mut self, challenges: &[u8], state: u8) -> Result<Vec<u8>> {
        let candidate = self.candidate.as_ref().ok_or(STATE)?;
        let staged = self.staged.as_mut().filter(|s| s.checked).ok_or(STATE)?;
        let mut rotation = staged.rotation.take().ok_or(STATE)?;
        let sample =
            self.media
                .rotation_sample(rotation.base, candidate.id, &staged.trust, state)?;
        let confirmation = staged.round.confirmation;
        let peers = self
            .peers()?
            .map(|peer| Ok((*peer, self.pair(peer)?)))
            .collect::<Result<Vec<_>>>()?;
        let wire = rotation.report(
            &candidate.context,
            &confirmation,
            self.entry,
            &peers,
            challenges,
            sample,
        )?;
        self.staged.as_mut().ok_or(STATE)?.rotation = Some(rotation);
        Ok(wire)
    }
    // Anchor before the host measures remaining receive grace. Queueing for
    // another control call cannot move this deadline into the future.
    pub fn begin_switch(&mut self) -> Result<()> {
        self.sweep()?;
        let t = self.time()?;
        self.staged
            .as_mut()
            .filter(|s| s.checked && s.rotation.as_ref().is_none_or(|r| r.frozen()))
            .ok_or(STATE)?
            .switch_start
            .get_or_insert(t);
        Ok(())
    }
    pub fn activate(&mut self, confirmation: &[u8], tags: &[u8], grace_ms: u64) -> Result<()> {
        self.install(confirmation, tags, grace_ms, None).map(|_| ())
    }
    pub fn rotate_activate(
        &mut self,
        confirmation: &[u8],
        tags: &[u8],
        grace_ms: u64,
        init: &[u8],
    ) -> Result<Vec<u8>> {
        self.install(confirmation, tags, grace_ms, Some(init))
    }
    fn install(
        &mut self,
        confirmation: &[u8],
        tags: &[u8],
        grace_ms: u64,
        init: Option<&[u8]>,
    ) -> Result<Vec<u8>> {
        self.sweep()?;
        let start = self
            .staged
            .as_ref()
            .and_then(|s| s.switch_start)
            .ok_or(STATE)?;
        self.ready_tags(confirmation, tags)?;
        let candidate = self.candidate.as_ref().ok_or(STATE)?;
        let revision = candidate.target.revision;
        let decision = match candidate.target.kind {
            reports::Kind::Rotate(base) => {
                let wire = init.ok_or(STATE)?;
                let rotation = self
                    .staged
                    .as_mut()
                    .and_then(|s| s.rotation.take())
                    .ok_or(STATE)?;
                if base != rotation.base {
                    return Err(STATE);
                }
                Some(rotation.decide(self.entry, start, grace_ms, wire)?)
            }
            _ if init.is_none() => None,
            _ => return Err(STATE),
        };
        let mut active = self.chat.lock()?;
        let base = active.as_ref().map(|r| r.id);
        candidate
            .target
            .validate(&candidate.roster, self.history.as_ref(), base)?;
        let until = match (&decision, base, grace_ms) {
            (Some(init), _, _) => init.grace_until,
            (None, _, 0) => 0,
            (None, Some(_), 1..=1000) => start + grace_ms * 1_000_000,
            _ => return Err(INVALID),
        };
        let staged = self.staged.take().ok_or(STATE)?;
        self.candidate = None;
        let output =
            self.media
                .activate_verified(staged.media, base, until, staged.trust, decision)?;
        self.history = Some((revision, staged.round.roster.clone()));
        *active = Some(staged.round);
        Ok(output)
    }
}

// Shared with the control handle so chat never queues behind a candidate's
// MLS work. Only activation replaces this slot. Neither chat nor media takes
// the room lock, and the media book is released before processing a message.
pub(crate) struct Chat {
    entry: Id,
    round: Mutex<Option<Round>>,
}
impl Chat {
    fn lock(&self) -> Result<MutexGuard<'_, Option<Round>>> {
        self.round.lock().map_err(|_| voice::VOICE_INTERNAL)
    }
    fn clear(&self) -> bool {
        self.round
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .take()
            .is_some()
    }
    pub(crate) fn message(
        &self,
        media: &Session,
        kind: Option<u64>,
        input: &[u8],
    ) -> Result<Vec<u8>> {
        let mut slot = self.lock()?;
        let round = slot.as_mut().ok_or(STATE)?;
        media.check_chat(round.id, kind.is_some())?;
        let mut out = match kind {
            Some(kind) => round.seal(self.entry, kind, input)?,
            None => round.open(self.entry, input)?,
        };
        media
            .check_chat(round.id, kind.is_some())
            .inspect_err(|_| out.zeroize())?;
        Ok(out)
    }
}

fn package_reference(provider: &OpenMlsRustCrypto, wire: &[u8]) -> Result<Vec<u8>> {
    Ok(
        hash_ref::make_key_package_ref(wire, SUITE, provider.crypto())
            .map_err(|_| AUTH)?
            .as_slice()
            .to_vec(),
    )
}
fn capabilities() -> Capabilities {
    Capabilities::new(
        None,
        Some(&[SUITE]),
        None,
        None,
        Some(&[CredentialType::Basic]),
    )
}
fn credential(entry: Id, pk: &[u8]) -> CredentialWithKey {
    CredentialWithKey {
        credential: BasicCredential::new(entry.to_vec()).into(),
        signature_key: pk.to_vec().into(),
    }
}
// Own exactly one wipeable seed. Never serialize it into the OpenMLS store.
struct LeafSigner(Box<Key>);
impl Signer for LeafSigner {
    fn signature_scheme(&self) -> openmls_traits::types::SignatureScheme {
        SUITE.signature_algorithm()
    }
    fn sign(&self, msg: &[u8]) -> std::result::Result<Vec<u8>, SignerError> {
        sign(self.0.as_slice(), msg).map_err(|_| SignerError::SigningError)
    }
}
#[cfg(test)]
thread_local! {static ERASED:Cell<usize>=const {Cell::new(0)};}
impl LeafSigner {
    fn erase(&mut self) {
        self.0.zeroize();
        #[cfg(test)]
        {
            assert_eq!(**self.0, [0; 32]);
            ERASED.set(ERASED.get() + 1);
        }
    }
}
struct Member {
    pk: Vec<u8>,
    reference: Vec<u8>,
}
struct Intent {
    digest: Hash,
    members: BTreeMap<Id, Member>,
}
struct Pending {
    provider: OpenMlsRustCrypto,
    signer: LeafSigner,
    creator: Id,
    lifetime: Lifetime,
    challenge: u64,
    offer: V,
    intent: Option<Intent>,
}
impl Drop for Pending {
    fn drop(&mut self) {
        let mut values = self
            .provider
            .storage()
            .values
            .write()
            .unwrap_or_else(|e| e.into_inner());
        for value in values.values_mut() {
            value.zeroize()
        }
        values.clear();
    }
}
impl Pending {
    fn create(&mut self, intent: &Intent, input: &[u8]) -> Result<(MlsGroup, Vec<u8>)> {
        let v = decode(input)?;
        let list = v.as_array().ok_or(INVALID)?;
        if list.len() + 1 != intent.members.len() {
            return Err(AUTH);
        }
        let mut packages = vec![];
        for ((e, m), item) in intent
            .members
            .iter()
            .filter(|(e, _)| **e != self.creator)
            .zip(list)
        {
            let wire = bytes(item)?;
            if wire.len() > MAX_PACKAGE
                || !wire.starts_with(&[0, 1, 0, 0x22])
                || package_reference(&self.provider, wire)? != m.reference
            {
                return Err(AUTH);
            }
            let package = KeyPackageIn::tls_deserialize_exact(wire)
                .map_err(|_| INVALID)?
                .validate(self.provider.crypto(), ProtocolVersion::Mls10)
                .map_err(|_| AUTH)?;
            let life = package.life_time();
            let leaf = package.leaf_node();
            let credential =
                BasicCredential::try_from(leaf.credential().clone()).map_err(|_| AUTH)?;
            if package.ciphersuite() != SUITE
                || life
                    .not_after()
                    .checked_sub(life.not_before())
                    .is_none_or(|d| d == 0 || d > MAX_LEAF_LIFETIME_SECS)
                || credential.identity() != e
                || leaf.signature_key().as_slice() != m.pk
                || leaf.capabilities().ciphersuites() != capabilities().ciphersuites()
            {
                return Err(AUTH);
            }
            packages.push(package);
        }
        let config = MlsGroupCreateConfig::builder()
            .ciphersuite(SUITE)
            .capabilities(capabilities())
            .lifetime(self.lifetime)
            .use_ratchet_tree_extension(true)
            .max_past_epochs(0)
            .build();
        let pk = &intent.members.get(&self.creator).ok_or(AUTH)?.pk;
        let mut group = MlsGroup::new_with_group_id(
            &self.provider,
            &self.signer,
            &config,
            GroupId::from_slice(&intent.digest),
            credential(self.creator, pk),
        )
        .map_err(|_| "MLS creation failed")?;
        if packages.is_empty() {
            self.signer.erase();
            return Ok((group, vec![]));
        }
        let (_, welcome, _) = group
            .add_members(&self.provider, &self.signer, &packages)
            .map_err(|_| "MLS admission failed")?;
        group
            .merge_pending_commit(&self.provider)
            .map_err(|_| AUTH)?;
        self.signer.erase();
        let wire = welcome.tls_serialize_detached().map_err(|_| INVALID)?;
        if wire.len() > MAX_OBJECT {
            return Err(INVALID);
        }
        Ok((group, wire))
    }
    fn join(&mut self, intent: &Intent, wire: &[u8]) -> Result<MlsGroup> {
        if wire.len() > MAX_OBJECT || !wire.starts_with(&[0, 1, 0, 3, 0, 0x22]) {
            return Err(INVALID);
        }
        let MlsMessageBodyIn::Welcome(welcome) = MlsMessageIn::tls_deserialize_exact(wire)
            .map_err(|_| INVALID)?
            .extract()
        else {
            return Err(INVALID);
        };
        if welcome.ciphersuite() != SUITE || welcome.secrets().len() + 1 != intent.members.len() {
            return Err(AUTH);
        }
        // Check the whole recipient set, including references addressed to
        // other members. OpenMLS only needs our own reference to decrypt.
        let mut expected: BTreeSet<_> = intent
            .members
            .values()
            .filter(|m| !m.reference.is_empty())
            .map(|m| m.reference.as_slice())
            .collect();
        for secret in welcome.secrets() {
            if !expected.remove(secret.new_member().as_slice()) {
                return Err(AUTH);
            }
        }
        if !expected.is_empty() {
            return Err(AUTH);
        }
        let cfg = MlsGroupJoinConfig::builder().max_past_epochs(0).build();
        let staged = StagedWelcome::new_from_welcome(&self.provider, &cfg, welcome, None)
            .map_err(|_| AUTH)?;
        if staged.welcome_sender_index().u32() != 0 {
            return Err(AUTH);
        }
        let group = staged.into_group(&self.provider).map_err(|_| AUTH)?;
        self.signer.erase();
        Ok(group)
    }
}

struct Sender {
    chain: Key,
    seq: u64,
    keys: Option<Pair>,
}
struct Round {
    id: Id,
    roster: Roster,
    confirmation: Hash,
    senders: BTreeMap<Id, Box<Sender>>,
}
impl Sender {
    fn step(&self) -> Result<(Key, Key)> {
        if self.seq == u64::MAX {
            return Err(STATE);
        }
        let k = derive::<64>(&[], self.chain.as_ref(), b"chirp-v6-chat-step");
        Ok((
            Zeroizing::new(fixed(&k[..32])?),
            Zeroizing::new(fixed(&k[32..])?),
        ))
    }
    fn advance(&mut self, next: Key) {
        self.chain = next;
        self.seq += 1
    }
}
fn content(kind: u64, p: &[u8]) -> Result<()> {
    if p.is_empty() || p.len() > MAX_CHAT {
        return Err(INVALID);
    }
    match kind {
        0 if p.len() <= 4096 && std::str::from_utf8(p).is_ok() => Ok(()),
        1 => Ok(()),
        _ => Err(INVALID),
    }
}
impl Round {
    fn seal(&mut self, me: Id, kind: u64, plain: &[u8]) -> Result<Vec<u8>> {
        content(kind, plain)?;
        let sender = self.senders.get(&me).ok_or(STATE)?;
        let header = array([
            6.into(),
            b(self.confirmation),
            b(me),
            sender.seq.into(),
            kind.into(),
        ]);
        // Reject before encryption, so an oversized descriptor never spends
        // a nonce on a chain step that the sender might retry.
        let encoded_len = |n: usize| {
            n + match n {
                0..=23 => 1,
                24..=255 => 2,
                _ => 3,
            }
        };
        let tags_len = 33 * (self.senders.len() - 1);
        if 1 + encoded_len(header.len()) + encoded_len(plain.len() + 16) + encoded_len(tags_len)
            > MAX_CHAT
        {
            return Err(INVALID);
        }
        let (next, key) = sender.step()?;
        // One fresh message key per sequence. The sequence also enters the AAD.
        let ct = seal(key.as_ref(), [0; 12], &header, plain)?;
        drop(key);
        let mut tags = Vec::with_capacity(tags_len);
        for (index, peer) in self.senders.values().enumerate() {
            if let Some(pair) = &peer.keys {
                tags.push(index as u8);
                tags.extend_from_slice(
                    &mac(pair.send.as_ref(), &[&header, &ct, &[index as u8]])[..32],
                );
            }
        }
        let wire = array([b(header), b(ct), b(tags)]);
        if wire.len() > MAX_CHAT {
            return Err(INVALID);
        }
        self.senders.get_mut(&me).ok_or(STATE)?.advance(next);
        Ok(wire)
    }
    fn open(&mut self, me: Id, wire: &[u8]) -> Result<Vec<u8>> {
        if wire.len() > MAX_CHAT {
            return Err(INVALID);
        }
        let v = decode(wire)?;
        let [h, c, t] = fields(&v)?;
        let (header, ct, tags) = (bytes(h)?, bytes(c)?, bytes(t)?);
        let v = decode(header)?;
        let [version, confirmation, entry, seq, kind] = fields(&v)?;
        let (entry, kind) = (id(entry)?, num(kind)?);
        if num(version)? != 6
            || bytes(confirmation)? != self.confirmation
            || entry == me
            || tags.len() != 33 * (self.senders.len() - 1)
        {
            return Err(AUTH);
        }
        let mut own = None;
        for ((index, e), row) in self
            .senders
            .keys()
            .enumerate()
            .filter(|(_, e)| **e != entry)
            .zip(tags.as_chunks::<33>().0)
        {
            if row[0] != index as u8 {
                return Err(AUTH);
            }
            if *e == me {
                own = Some(row)
            }
        }
        let row = own.ok_or(AUTH)?;
        let sender = self.senders.get_mut(&entry).ok_or(AUTH)?;
        let pair = sender.keys.as_ref().ok_or(AUTH)?;
        check(
            &mac(pair.recv.as_ref(), &[header, ct, &row[..1]])[..32],
            &row[1..],
        )?;
        if num(seq)? != sender.seq {
            return Err(AUTH);
        }
        let (next, key) = sender.step()?;
        let plain = Zeroizing::new(open(key.as_ref(), [0; 12], header, ct)?);
        drop(key);
        content(kind, &plain)?;
        sender.advance(next);
        let mut result = Vec::with_capacity(33 + plain.len());
        result.extend_from_slice(&entry);
        result.push(kind as u8);
        result.extend_from_slice(&plain);
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    mod report_rounds;
    impl Room {
        fn active(&self) -> MutexGuard<'_, Option<Round>> {
            self.chat.lock().unwrap()
        }
        fn seal(&mut self, kind: u64, plain: &[u8]) -> Result<Vec<u8>> {
            self.sweep()?;
            self.chat.message(&self.media, Some(kind), plain)
        }
        fn open(&mut self, wire: &[u8]) -> Result<Vec<u8>> {
            self.sweep()?;
            self.chat.message(&self.media, None, wire)
        }
    }

    use crate::{reports::Kind, tests::device};

    impl Room {
        fn start_fixture(&mut self, id: Id, roster: Roster) -> Result<()> {
            let target = fixture_target(std::slice::from_ref(self), &roster);
            self.start(id, roster, target)
        }
    }
    fn fixture_target(rooms: &[Room], roster: &Roster) -> Target {
        let n = roster.len();
        let Some(room) = rooms.iter().find(|r| r.history.is_some()) else {
            return Target {
                kind: if n == 1 { Kind::First } else { Kind::Add },
                revision: n as u64 + 1,
            };
        };
        let (r, old) = room.history.as_ref().unwrap();
        if n > old.len() {
            Target {
                kind: Kind::Add,
                revision: r + 1,
            }
        } else if roster != old {
            Target {
                kind: Kind::Rebuild,
                revision: r + 1,
            }
        } else {
            let base = room.active().as_ref().map(|r| r.id);
            Target {
                kind: base.map_or(Kind::Rebuild, Kind::Rotate),
                revision: *r,
            }
        }
    }
    fn entry(i: usize) -> Id {
        [i as u8; 32]
    }
    #[test]
    fn room_intent_matches_go_for_distinct_local_selections() {
        let v = crate::tests::vectors();
        let own = identity::chain(
            &crate::tests::site(),
            entry(4),
            &public(&entry(3)).unwrap(),
            &v[2..3],
        )
        .unwrap();
        let creator = entry(2);
        let roster = array([b(own.fingerprint)]);
        let offers = array([V::Array(vec![
            b(creator),
            b(entry(3)),
            b(public(&entry(53)).unwrap()),
            b([]),
        ])]);
        let intent = |id, candidate| {
            let mut r = Room::new(id, entry(1), creator, own.clone()).unwrap();
            r.media.auth_begin().unwrap();
            r.media.auth_finish(600000).unwrap();
            r.start_fixture(candidate, Roster::from([(creator, Identity::from(&own))]))
                .unwrap();
            r.intent_hash(&creator, &roster, &offers)
        };
        let a = intent("room_A-1", entry(7));
        let z = intent("room_a-1", entry(7));
        assert_ne!(a, z);
        assert_ne!(a, intent("room_A-1", entry(8)));
        assert_eq!(a.as_slice(), v[13]);
        assert_eq!(z.as_slice(), v[14]);
    }
    #[test]
    fn room_id_matches_store_limits() {
        let own = device(1);
        let valid = |id: &str| Room::new(id, entry(1), entry(2), own.clone()).is_ok();
        assert!(valid("a") && valid(&"Z".repeat(64)));
        assert!(!valid("") && !valid(&"Z".repeat(65)));
        assert!(!valid("two words") && !valid("房间"));
    }
    fn member(i: usize) -> Room {
        Room::new("friends", [91; 32], entry(i), device(i as u8 + 1)).unwrap()
    }
    fn rooms(n: usize) -> Vec<Room> {
        let mut rooms: Vec<_> = (0..n).map(member).collect();
        start_all(&mut rooms);
        assert_eq!(pair_missing(&mut rooms), n * (n - 1) / 2);
        rooms
    }
    fn start_all(rooms: &mut [Room]) {
        let roster: Roster = rooms
            .iter()
            .map(|r| (r.entry, Identity::from(&r.own)))
            .collect();
        let id = random().unwrap();
        let target = fixture_target(rooms, &roster);
        for r in rooms.iter_mut() {
            r.media.auth_begin().unwrap();
            r.media.auth_finish(600000).unwrap();
            r.start(id, roster.clone(), target).unwrap()
        }
    }
    fn pair_missing(rooms: &mut [Room]) -> usize {
        let mut handshakes = 0;
        for i in 0..rooms.len() {
            for j in i + 1..rooms.len() {
                let (a, b) = rooms.split_at_mut(j);
                let (a, b) = (&mut a[i], &mut b[0]);
                let (a, b) = if a.own.device < b.own.device {
                    (a, b)
                } else {
                    (b, a)
                };
                if a.pair(&b.entry).is_ok() {
                    assert!(b.pair(&a.entry).is_ok());
                    continue;
                }
                let k = [a.own.device[0]; 64];
                let z = [b.own.device[0]; 64];
                let one = a.connect(b.entry, &b.own, &k, None).unwrap();
                assert_eq!(a.connect(b.entry, &b.own, &k, None).unwrap(), one);
                let two = b.connect(a.entry, &a.own, &z, Some(&one)).unwrap();
                assert_eq!(b.connect(a.entry, &a.own, &z, Some(&one)).unwrap(), two);
                let three = a.complete(b.entry, &two).unwrap();
                assert_eq!(a.complete(b.entry, &two).unwrap(), three);
                assert!(b.complete(a.entry, &three).unwrap().is_empty());
                handshakes += 1;
            }
        }
        handshakes
    }
    fn grant(room: &Room) {
        permit(room);
        room.media.intent(true, true).unwrap();
    }
    fn permit(room: &Room) {
        let active = room.active();
        let r = active.as_ref().unwrap();
        let v = decode(&room.media.begin(r.id, 0).unwrap()).unwrap();
        let [ticket, boxes, trust] = fields(&v).unwrap();
        assert_eq!(trust.as_array().unwrap().len(), r.roster.len() - 1);
        assert_eq!(boxes.as_array().unwrap().len(), r.roster.len() - 1);
        room.media
            .finish(
                r.id,
                id(ticket).unwrap(),
                3000,
                1000,
                &V::Array(vec![V::Null; r.roster.len() - 1]),
            )
            .unwrap();
    }
    fn incoming(rows: &[Vec<u8>], to: usize) -> Vec<u8> {
        let mut out = vec![];
        for (from, row) in rows.iter().enumerate() {
            if from == to {
                continue;
            }
            let i = to - usize::from(from < to);
            out.extend_from_slice(&row[32 * i..32 * i + 32]);
        }
        out
    }
    fn offers(rooms: &mut [Room], creator: usize) -> (Vec<u8>, Vec<u8>) {
        if rooms[0].candidate.is_none() {
            start_all(rooms)
        }
        let mut offers = vec![];
        let mut packages = vec![];
        let creator_entry = rooms[creator].entry;
        for (i, r) in rooms.iter_mut().enumerate() {
            let v = decode(&r.prepare(creator_entry).unwrap()).unwrap();
            let [o, p] = fields(&v).unwrap();
            offers.push(o.clone());
            if i != creator {
                assert!(bytes(p).unwrap().len() <= MAX_PACKAGE);
                packages.push(p.clone())
            }
        }
        (array(offers), array(packages))
    }
    type Stage = (Vec<u8>, Vec<Vec<u8>>, Vec<Vec<u8>>, Vec<Vec<u8>>);
    fn stage(rooms: &mut [Room], creator: usize) -> Stage {
        stage_rows(rooms, creator, &vec![0; rooms.len()])
    }
    fn stage_rows(rooms: &mut [Room], creator: usize, masks: &[u16]) -> Stage {
        let (offers, packages) = offers(rooms, creator);
        let consent: Vec<_> = rooms
            .iter_mut()
            .map(|r| r.consent(&offers).unwrap())
            .collect();
        let mut ready = vec![vec![]; rooms.len()];
        let mut welcome = vec![];
        let mut digest = vec![];
        for i in std::iter::once(creator).chain((0..rooms.len()).filter(|i| *i != creator)) {
            let before = ERASED.get();
            let result = rooms[i]
                .build(
                    &incoming(&consent, i),
                    if i == creator { &packages } else { &welcome },
                )
                .unwrap();
            assert_eq!(ERASED.get(), before + 1);
            assert!(rooms[i].pending.is_none());
            let v = decode(&result).unwrap();
            let [w, h, t] = fields(&v).unwrap();
            if i == creator {
                welcome = bytes(w).unwrap().to_vec();
                digest = bytes(h).unwrap().to_vec()
            }
            assert!(welcome.len() <= MAX_OBJECT);
            assert_eq!(bytes(h).unwrap(), digest);
            ready[i] = bytes(t).unwrap().to_vec();
            assert_eq!(ready[i].len(), 32 * (rooms.len() - 1));
        }
        for r in rooms.iter() {
            assert_eq!(r.peers().unwrap().count(), rooms.len() - 1);
            assert!(r.candidate.as_ref().unwrap().handshakes.is_empty());
            assert!(r.staged.is_some());
            assert!(r.media.begin(r.candidate.as_ref().unwrap().id, 0).is_err());
        }
        let reports: Vec<_> = rooms
            .iter_mut()
            .zip(masks)
            .map(|(r, &mask)| {
                let id = r.candidate.as_ref().unwrap().id;
                r.media
                    .reports(|ledger, t| ledger.set(id, mask, t))
                    .unwrap();
                let wire = r.trust_ready().unwrap();
                assert_eq!(wire, r.trust_ready().unwrap());
                decode(&wire).unwrap()
            })
            .collect();
        let inboxes = transpose(&reports);
        (digest, ready, consent, inboxes)
    }
    fn transpose(rows: &[V]) -> Vec<Vec<u8>> {
        (0..rows.len())
            .map(|to| {
                array(
                    rows.iter()
                        .enumerate()
                        .filter(|(i, _)| *i != to)
                        .map(|(from, row)| {
                            row.as_array().unwrap()[to - usize::from(from < to)].clone()
                        })
                        .collect::<Vec<_>>(),
                )
            })
            .collect()
    }
    // Drive the same 74/75 exchange for every test that rotates, including
    // a base which has never acquired a voice permit.
    fn freeze(rooms: &mut [Room], states: &[u8], grant: V) -> Vec<Vec<u8>> {
        assert_eq!(rooms.len(), states.len());
        let qs: Vec<_> = rooms
            .iter_mut()
            .map(|r| {
                let q = r.rotate_challenge().unwrap();
                assert_eq!(q.len(), 32);
                assert_eq!(q, r.rotate_challenge().unwrap());
                b(q)
            })
            .collect();
        let challenges = array(qs.clone());
        let rows: Vec<_> = rooms
            .iter_mut()
            .zip(states)
            .map(|(r, &state)| {
                let wire = r.rotate_report(&challenges, state).unwrap();
                assert_eq!(wire, r.rotate_report(&challenges, (state + 1) % 5).unwrap());
                decode(&wire).unwrap()
            })
            .collect();
        rooms
            .iter()
            .zip(qs)
            .zip(transpose(&rows))
            .map(|((r, q), boxes)| {
                array([
                    b(r.entry),
                    q,
                    decode(&boxes).unwrap(),
                    grant.clone(),
                    0.into(),
                    0.into(),
                    0.into(),
                    3000.into(),
                    1.into(),
                ])
            })
            .collect()
    }
    fn commit_group(rooms: &mut [Room], digest: &[u8], ready: &[Vec<u8>]) {
        let rotating = matches!(
            rooms[0].candidate.as_ref().unwrap().target.kind,
            Kind::Rotate(_)
        );
        let init = rotating.then(|| freeze(rooms, &vec![0; rooms.len()], V::Null));
        for (i, room) in rooms.iter_mut().enumerate() {
            let tags = incoming(ready, i);
            room.begin_switch().unwrap();
            if let Some(rows) = &init {
                let out = room.rotate_activate(digest, &tags, 0, &rows[i]).unwrap();
                assert_eq!(
                    out,
                    array([0.into(), 0.into(), V::Array(vec![V::Null; rows.len() - 1])])
                );
            } else {
                room.activate(digest, &tags, 0).unwrap();
            }
        }
    }
    fn establish(rooms: &mut [Room], creator: usize) {
        let (digest, ready, consent, boxes) = stage(rooms, creator);
        for (i, room) in rooms.iter_mut().enumerate() {
            let mut row = incoming(&ready, i);
            if !row.is_empty() {
                assert!(
                    room.verify_ready(&digest, &incoming(&consent, i), &boxes[i])
                        .is_err()
                );
                row[0] ^= 1;
                assert!(room.verify_ready(&digest, &row, &boxes[i]).is_err());
                row[0] ^= 1;
            }
            assert!(room.activate(&digest, &row, 0).is_err());
            room.verify_ready(&digest, &row, &boxes[i]).unwrap();
            room.trust_check().unwrap();
        }
        commit_group(rooms, &digest, &ready);
    }
    #[test]
    fn cold_groups_rotate_repeatedly_without_new_pqkk_handshakes() {
        for (n, cold) in [(2, 1), (3, 3), (10, 45)] {
            let mut r: Vec<_> = (0..n).map(member).collect();
            start_all(&mut r);
            assert_eq!(pair_missing(&mut r), cold);
            establish(&mut r, 0);
            for _ in 0..2 {
                let previous = r[0].active().as_ref().unwrap().confirmation;
                start_all(&mut r);
                assert_eq!(pair_missing(&mut r), 0);
                establish(&mut r, 0);
                assert_ne!(r[0].active().as_ref().unwrap().confirmation, previous);
            }
        }
    }
    #[test]
    fn pqkk_uses_raw_session_and_replays_only_matching_flights_across_candidates() {
        let mut r = [member(0), member(1)];
        start_all(&mut r);
        let [a, z] = &mut r;
        let one = a.connect(z.entry, &z.own, &[1; 64], None).unwrap();
        // Check interoperability with the raw pqKK transcript independently
        // of the context selected by Room on either side.
        let peers = ((&a.own, a.entry), (&z.own, z.entry));
        assert!(Responder::respond(&[92; 32], peers.0, peers.1, &[2; 64], &one).is_err());
        Responder::respond(&[91; 32], peers.0, peers.1, &[2; 64], &one).unwrap();
        let two = z.connect(a.entry, &a.own, &[2; 64], Some(&one)).unwrap();
        let three = a.complete(z.entry, &two).unwrap();
        z.complete(a.entry, &three).unwrap();
        let old = a.candidate.as_ref().unwrap().id;
        establish(&mut r, 0);
        let (digest, ready, _, boxes) = stage(&mut r, 0);
        let [a, z] = &mut r;
        assert!(a.require(old).is_err());
        assert!(
            z.connect(a.entry, &a.own, &[2; 64], Some(b"conflict"))
                .is_err()
        );
        assert!(a.complete(z.entry, b"conflict").is_err());
        assert!(z.complete(a.entry, b"conflict").is_err());
        assert_eq!(a.connect(z.entry, &z.own, &[1; 64], None).unwrap(), one);
        assert_eq!(
            z.connect(a.entry, &a.own, &[2; 64], Some(&one)).unwrap(),
            two
        );
        assert_eq!(a.complete(z.entry, &two).unwrap(), three);
        assert!(z.complete(a.entry, &three).unwrap().is_empty());
        for (i, room) in r.iter_mut().enumerate() {
            let tags = incoming(&ready, i);
            room.verify_ready(&digest, &tags, &boxes[i]).unwrap();
            room.trust_check().unwrap();
        }
        commit_group(&mut r, &digest, &ready);
        establish(&mut r, 0);
    }
    #[test]
    fn retry_drops_incomplete_handshakes_and_preserves_established_peers() {
        let mut r = rooms(2);
        r.push(member(2));
        start_all(&mut r);
        let (old, new) = r.split_at_mut(2);
        let (a, z) = (&mut old[0], &mut new[0]);
        let one = a.connect(z.entry, &z.own, &[1; 64], None).unwrap();
        z.connect(a.entry, &a.own, &[3; 64], Some(&one)).unwrap();
        assert!(
            z.connect(a.entry, &a.own, &[3; 64], Some(b"conflict"))
                .is_err()
        );
        assert!(z.candidate.as_ref().unwrap().handshakes.is_empty());
        assert!(a.complete(z.entry, b"invalid").is_err());
        assert!(a.candidate.as_ref().unwrap().handshakes.is_empty());
        a.connect(z.entry, &z.own, &[1; 64], None).unwrap();
        let mut other = z.own.clone();
        other.fingerprint[0] ^= 1;
        assert_eq!(a.connect(z.entry, &other, &[1; 64], None), Err(AUTH));
        assert!(a.candidate.is_none());
        start_all(&mut r);
        let (old, new) = r.split_at_mut(2);
        let (a, z) = (&mut old[0], &mut new[0]);
        let one = a.connect(z.entry, &z.own, &[1; 64], None).unwrap();
        z.connect(a.entry, &a.own, &[3; 64], Some(&one)).unwrap();
        a.discard();
        assert!(a.candidate.is_none());
        start_all(&mut r);
        assert!(r[2].candidate.as_ref().unwrap().handshakes.is_empty());
        assert_eq!(pair_missing(&mut r), 2);
        establish(&mut r, 0);
    }
    #[test]
    fn new_roster_prunes_departures_and_rejects_identity_replacement() {
        let mut r = rooms(3);
        establish(&mut r, 0);
        let mut roster = r[0].active().as_ref().unwrap().roster.clone();
        roster.remove(&entry(2));
        r[0].start_fixture(random().unwrap(), roster.clone())
            .unwrap();
        assert!(r[0].active().is_none());
        assert!(!r[0].links.contains_key(&entry(2)));
        assert!(r[0].pair(&entry(1)).is_ok());
        roster.get_mut(&entry(1)).unwrap().fingerprint[0] ^= 1;
        assert_eq!(r[0].start_fixture(random().unwrap(), roster), Err(AUTH));
        assert!(r[0].candidate.is_none() && r[0].links.is_empty());
    }
    #[test]
    fn admission_shutdown_drops_links_even_with_live_media_handles() {
        fn wipes_on_drop<T: zeroize::ZeroizeOnDrop>(_: &T) {}
        let mut r = rooms(3);
        establish(&mut r, 0);
        for link in r[0].links.values() {
            wipes_on_drop(&link.pair.send);
            wipes_on_drop(&link.pair.recv);
        }
        r[0].remove(entry(0)).unwrap();
        assert!(r[0].links.is_empty() && r[0].active().is_none());
        // The expiry worker closes media before it can acquire the room lock.
        r[1].media.close();
        r[1].discard();
        assert!(r[1].links.is_empty() && r[1].active().is_none());
        let retained = r[2].media.clone();
        drop(r);
        assert!(retained.time().is_err());
    }
    #[test]
    fn staged_and_activated_rounds_share_the_original_start_deadline() {
        const SECOND: u64 = 1_000_000_000;
        thread_local! { static TIME: Cell<u64> = const { Cell::new(SECOND) }; }
        let mut r = [member(0), member(1)];
        for room in &mut r {
            room.media = Session::new(room.entry, || Ok(TIME.get()));
        }
        // Both survivors need a committed roster for the recovery below,
        // including the one whose second activation misses the deadline.
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 1);
        establish(&mut r, 0);
        start_all(&mut r);
        let c = r[0].candidate.as_ref().unwrap();
        let (id, roster) = (c.id, c.roster.clone());
        let hard = TIME.get() + 120 * SECOND;
        assert_eq!(pair_missing(&mut r), 0);
        TIME.set(11 * SECOND);
        let (digest, ready, _, boxes) = stage(&mut r, 0);
        TIME.set(hard - 1);
        for (i, room) in r.iter_mut().enumerate() {
            room.start_fixture(id, roster.clone()).unwrap();
            assert_eq!(room.sweep().unwrap(), hard);
            room.verify_ready(&digest, &incoming(&ready, i), &boxes[i])
                .unwrap();
            room.trust_check().unwrap();
        }
        let init = freeze(&mut r, &[0, 0], V::Null);
        for room in &mut r {
            room.begin_switch().unwrap();
        }
        r[0].rotate_activate(&digest, &incoming(&ready, 0), 0, &init[0])
            .unwrap();
        assert!(r[0].seal(0, b"on time").is_ok());
        TIME.set(hard);
        assert!(r[0].seal(0, b"late").is_err());
        assert!(
            r[1].rotate_activate(&digest, &incoming(&ready, 1), 0, &init[1])
                .is_err()
        );
        for room in &mut r {
            assert!(room.active().is_none() && room.staged.is_none() && room.candidate.is_none());
            assert!(room.start_fixture(id, roster.clone()).is_err());
        }
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 0);
        establish(&mut r, 0);
    }
    #[test]
    fn three_members_share_content_but_require_separate_activation_and_chat_tags() {
        let mut r = rooms(3);
        let (digest, ready, _, boxes) = stage(&mut r, 0);
        for peer in &r[1..] {
            r[0].staged
                .as_ref()
                .unwrap()
                .media
                .assert_shared_direction(&peer.staged.as_ref().unwrap().media, entry(0));
            assert!(peer.media.bind(entry(0), false).is_err());
        }
        for (i, peer) in r.iter_mut().enumerate() {
            let tags = incoming(&ready, i);
            peer.verify_ready(&digest, &tags, &boxes[i]).unwrap();
            peer.trust_check().unwrap();
            peer.begin_switch().unwrap();
            peer.activate(&digest, &tags, 0).unwrap();
            grant(peer);
        }
        let first = r[0].seal(0, b"first").unwrap();
        let second = r[0].seal(1, b"descriptor").unwrap();
        let mut altered = decode(&first).unwrap();
        let V::Bytes(tags) = &mut altered.as_array_mut().unwrap()[2] else {
            panic!()
        };
        tags[65] ^= 1;
        let altered = encode(&altered);
        assert!(r[1].open(&altered).is_ok());
        assert!(r[2].open(&altered).is_err());
        assert!(r[2].open(&second).is_err());
        assert!(r[2].open(&first).is_ok());
        assert!(r[2].open(&second).is_ok());
    }
    #[test]
    fn audio_is_fixed_size_pairwise_and_bound_to_the_active_round() {
        let mut r = rooms(3);
        establish(&mut r, 0);
        for room in &r {
            grant(room)
        }
        let round = r[0].active().as_ref().unwrap().id;
        assert!(r[0].media.begin(round, 5).is_err());
        let send = |i: usize, state: u8| decode(&r[i].media.begin(round, state).unwrap()).unwrap();
        let finish = |i: usize, v: &V, boxes: Vec<V>| {
            decode(
                &r[i]
                    .media
                    .finish(
                        round,
                        id(&fields::<3>(v).unwrap()[0]).unwrap(),
                        3000,
                        1000,
                        &V::Array(boxes),
                    )
                    .unwrap(),
            )
            .unwrap()
        };
        let packet = |v: &V| fields::<3>(v).unwrap()[1].as_array().unwrap()[0].clone();
        let mut a = send(0, 0);
        let mut b = send(1, 0);
        let old = packet(&a);
        for state in 0..=4u8 {
            let challenge = packet(&b);
            finish(0, &a, vec![challenge, V::Null]);
            a = send(0, state);
            let p = packet(&a);
            assert_eq!(bytes(&p).unwrap().len(), 37);
            let response = finish(1, &b, vec![p.clone(), V::Null]);
            let reports = fields::<3>(&response).unwrap()[0].as_array().unwrap();
            if state == 0 {
                assert!(matches!(reports[0], V::Null))
            } else {
                assert_eq!(
                    num(&fields::<2>(&reports[0]).unwrap()[0]).unwrap(),
                    state as u64
                )
            }
            let c = send(2, 0);
            let wrong = finish(2, &c, vec![p, V::Null]);
            assert_eq!(fields::<3>(&wrong).unwrap()[0], V::Array(vec![V::Null; 2]));
            b = send(1, 0);
        }
        establish(&mut r, 0);
        assert!(r[1].media.begin(round, 0).is_err());
        grant(&r[1]);
        let new = r[1].active().as_ref().unwrap().id;
        let ticket = decode(&r[1].media.begin(new, 0).unwrap()).unwrap();
        let v = decode(
            &r[1]
                .media
                .finish(
                    new,
                    id(&fields::<3>(&ticket).unwrap()[0]).unwrap(),
                    3000,
                    1000,
                    &V::Array(vec![old, V::Null]),
                )
                .unwrap(),
        )
        .unwrap();
        assert_eq!(fields::<3>(&v).unwrap()[0], V::Array(vec![V::Null; 2]));
    }
    #[test]
    fn joining_pairs_only_new_peers_and_departure_erases_only_their_links() {
        let mut members = rooms(2);
        establish(&mut members, 0);
        members.push(member(2));
        start_all(&mut members);
        assert_eq!(pair_missing(&mut members), 2);
        establish(&mut members, 0);
        stage(&mut members, 0);
        members.pop();
        for room in &mut members {
            assert!(room.active().is_some() && room.staged.is_some());
            room.remove(entry(2)).unwrap();
            assert!(room.active().is_none() && room.staged.is_none() && room.pending.is_none());
            assert!(!room.links.contains_key(&entry(2)));
            assert_eq!(room.links.len(), 1);
        }
        start_all(&mut members);
        assert_eq!(pair_missing(&mut members), 0);
        establish(&mut members, 0);
        let message = members[0].seal(0, b"resumed").unwrap();
        assert_eq!(&members[1].open(&message).unwrap()[33..], b"resumed");
    }
    #[test]
    fn applicant_can_create_while_only_original_members_use_chat_and_bound_voice() {
        let mut r: Vec<_> = (0..4).map(member).collect();
        for room in &mut r {
            room.media = Session::new(room.entry, || Ok(1));
        }
        let (_, abc) = r.split_first_mut().unwrap();
        start_all(abc);
        assert_eq!(pair_missing(abc), 3);
        establish(abc, 0);
        for room in abc.iter() {
            grant(room);
        }
        let old = abc[0].active().as_ref().unwrap().id;
        let tx = abc[0].media.bind(entry(1), true).unwrap();
        let rx = abc[1].media.bind(entry(1), false).unwrap();
        let before = abc[0].seal(0, b"queued").unwrap();

        // Entry zero is the applicant and therefore creates this fresh group.
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 3);
        let (digest, ready, _, boxes) = stage(&mut r, 0);
        for (i, room) in r.iter_mut().enumerate() {
            let tags = incoming(&ready, i);
            assert!(room.verify_ready(&digest, &tags[..64], &boxes[i]).is_err());
            let mut reordered = tags.clone();
            reordered.rotate_left(32);
            assert!(room.verify_ready(&digest, &reordered, &boxes[i]).is_err());
            assert!(room.activate(&digest, &tags, 0).is_err());
            room.verify_ready(&digest, &tags, &boxes[i]).unwrap();
            room.trust_check().unwrap();
        }
        let (d, abc) = r.split_first_mut().unwrap();
        assert!(d.active().is_none());
        assert!(d.seal(0, b"early").is_err());
        assert!(d.open(&before).is_err());
        assert!(d.media.begin(old, 0).is_err());
        assert!(d.media.bind(entry(1), false).is_err());
        for room in abc.iter() {
            assert_eq!(room.active().as_ref().unwrap().id, old);
            assert!(room.media.bind(d.entry, false).is_err());
            grant(room);
        }
        let during = abc[0].seal(1, b"descriptor").unwrap();
        assert!(d.open(&during).is_err());
        for peer in &mut abc[1..] {
            assert_eq!(&peer.open(&before).unwrap()[33..], b"queued");
            assert_eq!(&peer.open(&during).unwrap()[33..], b"descriptor");
        }
        let mut wire = [0; 32];
        tx.process(&[248, 1], &mut wire).unwrap();
        let mut plain = [0; 2];
        rx.process(&wire, &mut plain).unwrap();
        assert_eq!(plain, [248, 1]);

        for (i, room) in r.iter_mut().enumerate() {
            room.begin_switch().unwrap();
            room.activate(&digest, &incoming(&ready, i), if i == 0 { 0 } else { 1000 })
                .unwrap();
            assert!(room.media.begin(old, 0).is_err());
        }
        assert!(r[0].open(&during).is_err());
        let fresh = r[0].seal(0, b"joined").unwrap();
        for room in &mut r[1..] {
            assert_eq!(&room.open(&fresh).unwrap()[33..], b"joined");
        }
    }
    #[test]
    fn staggered_addition_keeps_only_original_receive_paths_until_the_first_deadline() {
        thread_local! { static NOW: Cell<u64> = const { Cell::new(1) }; }
        NOW.set(1);
        let mut rooms = [member(0), member(1), member(2), member(3)];
        for room in &mut rooms {
            room.media = Session::new(room.entry, || Ok(NOW.get()));
        }
        let originals = &mut rooms[..3];
        start_all(originals);
        pair_missing(originals);
        establish(originals, 0);
        for r in originals.iter() {
            grant(r);
        }
        let tx = originals[0].media.bind(entry(0), true).unwrap();
        let rx = originals[1].media.bind(entry(0), false).unwrap();
        let queued = originals[2].media.bind(entry(0), false).unwrap();
        let mut delivered = [0; 32];
        let (_, sent) = tx.process(&[248, 1], &mut delivered).unwrap();
        let mut plain = [0; 2];
        let (_, heard) = rx.process(&delivered, &mut plain).unwrap();
        let mut late = [0; 32];
        tx.process(&[248, 2], &mut late).unwrap();

        // Add D without another authorization refresh or change of intent.
        let roster: Roster = rooms
            .iter()
            .map(|r| (r.entry, Identity::from(&r.own)))
            .collect();
        let next = random().unwrap();
        rooms[3].media.auth_begin().unwrap();
        rooms[3].media.auth_finish(60000).unwrap();
        for r in &mut rooms {
            r.start_fixture(next, roster.clone()).unwrap();
        }
        assert_eq!(pair_missing(&mut rooms), 3);
        let (digest, ready, _, boxes) = stage(&mut rooms, 0);
        for (i, r) in rooms.iter_mut().enumerate() {
            r.verify_ready(&digest, &incoming(&ready, i), &boxes[i])
                .unwrap();
            r.trust_check().unwrap();
        }
        let [a, b, c, d] = &mut rooms;
        assert!(tx.valid(sent) && rx.valid(heard));
        assert_eq!(b.media.take_switch_drops(true), 0);
        a.begin_switch().unwrap();
        a.activate(&digest, &incoming(&ready, 0), 750).unwrap();
        assert!(!tx.valid(sent) && !tx.permitted());
        assert!(tx.process(&plain, &mut [0; 32]).is_err());
        permit(a);
        let mut fresh = [0; 32];
        tx.process(&[248, 3], &mut fresh).unwrap();
        // A has switched. B still has only staged material for this packet.
        assert!(rx.process(&fresh, &mut plain).is_err());
        assert_eq!(b.media.take_switch_drops(true), 1);
        assert!(rx.valid(heard));

        b.begin_switch().unwrap();
        c.begin_switch().unwrap();
        NOW.set(300_000_001);
        b.begin_switch().unwrap();
        b.activate(&digest, &incoming(&ready, 1), 750).unwrap();
        d.begin_switch().unwrap();
        d.activate(&digest, &incoming(&ready, 3), 0).unwrap();
        assert!(!rx.valid(heard) && rx.permitted());
        assert!(rx.process(&fresh, &mut plain).is_err());
        assert_eq!(b.media.take_switch_drops(false), 0);
        assert!(rx.process(&delivered, &mut plain).is_err());
        let (_, delayed) = rx.process(&late, &mut plain).unwrap();
        assert_eq!(plain, [248, 2]);
        assert!(rx.process(&late, &mut plain).is_err());
        let from_d = b.media.bind(d.entry, false).unwrap();
        let to_d = d.media.bind(a.entry, false).unwrap();
        assert!(!from_d.permitted() && !to_d.permitted());
        permit(b);
        permit(d);
        d.media.intent(false, true).unwrap();
        assert!(to_d.process(&late, &mut plain).is_err());
        tx.process(&[248, 4], &mut fresh).unwrap();
        for peer in [&rx, &to_d] {
            peer.process(&fresh, &mut plain).unwrap();
            assert_eq!(plain, [248, 4]);
        }
        let d_tx = d.media.bind(d.entry, true).unwrap();
        assert!(!d_tx.permitted());
        d.media.intent(true, true).unwrap();
        let mut reply = [0; 32];
        d_tx.process(&[248, 5], &mut reply).unwrap();
        from_d.process(&reply, &mut plain).unwrap();
        assert_eq!(plain, [248, 5]);

        // Repeating 68, binding D and granting the new round cannot reset grace.
        NOW.set(750_000_000);
        assert!(rx.valid(delayed) && !from_d.valid(delayed));
        NOW.set(750_000_001);
        assert!(!rx.valid(delayed) && rx.permitted());
        // C spent the entire remaining interval in the queue. It keeps its
        // track but has no grace, even for a previously unseen frame.
        c.activate(&digest, &incoming(&ready, 2), 750).unwrap();
        assert!(!queued.permitted());
        permit(c);
        assert!(queued.process(&late, &mut plain).is_err());
        queued.process(&fresh, &mut plain).unwrap();
        assert_eq!(plain, [248, 4]);
    }
    #[test]
    fn discarded_addition_leaves_extra_pairs_out_of_rotation_and_retry() {
        let mut r = rooms(3);
        establish(&mut r, 0);
        r.push(member(3));
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 3);
        let cancelled = r[0].candidate.as_ref().unwrap().id;
        let (old, tags, _, boxes) = stage(&mut r, 0);
        for (i, room) in r.iter_mut().enumerate() {
            room.verify_ready(&old, &incoming(&tags, i), &boxes[i])
                .unwrap();
            room.discard();
            assert!(room.activate(&old, &incoming(&tags, i), 0).is_err());
        }
        let abc = &mut r[..3];
        start_all(abc);
        for room in abc.iter_mut() {
            assert!(room.links.contains_key(&entry(3)));
            assert!(room.pair(&entry(3)).is_err());
            assert!(room.start_fixture(cancelled, Roster::new()).is_err());
            assert!(room.active().is_some());
        }
        // Even with as many cached pairs as required, a missing or changed
        // target link cannot be substituted by the extra peer.
        let mut link = abc[0].links.remove(&entry(2)).unwrap();
        assert!(abc[0].prepare(entry(0)).is_err());
        link.identity.fingerprint[47] ^= 1;
        abc[0].links.insert(entry(2), link);
        assert!(abc[0].prepare(entry(0)).is_err());
        abc[0]
            .links
            .get_mut(&entry(2))
            .unwrap()
            .identity
            .fingerprint[47] ^= 1;
        let (offers, packages) = offers(abc, 0);
        let mut wrong = decode(&offers).unwrap();
        let list = wrong.as_array_mut().unwrap();
        list.swap(1, 2);
        assert!(abc[0].consent(&array(list.clone())).is_err());
        list.swap(1, 2);
        list[2].as_array_mut().unwrap()[0] = b(entry(3));
        assert!(abc[0].consent(&array(list.clone())).is_err());
        let consent: Vec<_> = abc
            .iter_mut()
            .map(|room| room.consent(&offers).unwrap())
            .collect();
        let mut wrong = decode(&packages).unwrap();
        wrong.as_array_mut().unwrap().reverse();
        assert!(
            abc[0]
                .build(&incoming(&consent, 0), &encode(&wrong))
                .is_err()
        );
        assert!(abc[0].candidate.is_none());
        assert!(abc[0].seal(0, b"still active").is_ok());

        start_all(abc);
        assert_eq!(pair_missing(abc), 0);
        establish(abc, 0);
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 0);
        let (fresh, ready, _, boxes) = stage(&mut r, 0);
        assert_ne!(fresh, old);
        for (i, room) in r.iter_mut().enumerate() {
            assert!(
                room.verify_ready(&old, &incoming(&tags, i), &boxes[i])
                    .is_err()
            );
            assert!(
                room.verify_ready(&fresh, &incoming(&tags, i), &boxes[i])
                    .is_err()
            );
            room.verify_ready(&fresh, &incoming(&ready, i), &boxes[i])
                .unwrap();
            room.trust_check().unwrap();
            room.begin_switch().unwrap();
            room.activate(&fresh, &incoming(&ready, i), 0).unwrap();
        }
    }
    #[test]
    fn retiring_content_preserves_pairs_but_rejects_old_chat() {
        let mut r = rooms(2);
        establish(&mut r, 0);
        let packet = r[0].seal(0, b"before").unwrap();
        for member in &mut r {
            member.retire();
            assert!(member.media.bind(entry(0), true).is_err());
            assert!(member.seal(0, b"blocked").is_err());
            assert!(member.open(&packet).is_err());
        }
        establish(&mut r, 0);
        assert!(r[1].open(&packet).is_err());
        let fresh = r[0].seal(0, b"after").unwrap();
        assert_eq!(&r[1].open(&fresh).unwrap()[33..], b"after");
    }
    #[test]
    fn withdrawing_the_added_peer_drops_only_the_candidate() {
        let mut r = rooms(2);
        establish(&mut r, 0);
        r.push(member(2));
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 2);
        offers(&mut r, 0);
        for member in &mut r[..2] {
            assert!(member.pending.is_some() && member.active().is_some());
            let id = member.candidate.as_ref().unwrap().id;
            let roster = member.candidate.as_ref().unwrap().roster.clone();
            member.remove(entry(2)).unwrap();
            assert!(member.pending.is_none() && member.staged.is_none());
            assert_eq!(member.links.len(), 1);
            assert!(!member.links.contains_key(&entry(2)));
            assert!(member.start_fixture(id, roster).is_err());
            assert!(member.seal(0, b"still active").is_ok());
        }
        establish(&mut r[..2], 0);
    }
    #[test]
    fn changed_or_unprovable_formal_identity_retires_content_and_preparation() {
        for change in [
            "own",
            "device",
            "fingerprint",
            "entry",
            "missing link",
            "removed",
            "retired",
        ] {
            // Exercise identity reconciliation with a live permit. Key generation
            // under parallel debug builds can otherwise outlast the three-second grant.
            let mut r = [member(0), member(1), member(2)];
            for room in &mut r {
                room.media = Session::new(room.entry, || Ok(1));
            }
            start_all(&mut r[..2]);
            assert_eq!(pair_missing(&mut r[..2]), 1);
            establish(&mut r[..2], 0);
            grant(&r[0]);
            let binding = r[0].media.bind(entry(0), true).unwrap();
            start_all(&mut r);
            assert_eq!(pair_missing(&mut r), 2);
            let (digest, ready, _, boxes) = stage(&mut r, 0);
            let a = &mut r[0];
            let tags = incoming(&ready, 0);
            a.verify_ready(&digest, &tags, &boxes[0]).unwrap();
            a.trust_check().unwrap();
            a.begin_switch().unwrap();
            assert!(binding.permitted());
            let mut roster = a.candidate.as_ref().unwrap().roster.clone();
            match change {
                "removed" => a.remove(entry(1)).unwrap(),
                "retired" => a.retire(),
                "entry" => {
                    let identity = roster.remove(&entry(1)).unwrap();
                    roster.insert(entry(3), identity);
                    assert_eq!(a.start_fixture(random().unwrap(), roster), Err(AUTH));
                    assert!(!a.links.contains_key(&entry(1)));
                    assert!(a.prepare(entry(0)).is_err());
                }
                _ => {
                    match change {
                        "own" => roster.get_mut(&entry(0)).unwrap().fingerprint[47] ^= 1,
                        "device" => roster.get_mut(&entry(1)).unwrap().device[31] ^= 1,
                        "fingerprint" => roster.get_mut(&entry(1)).unwrap().fingerprint[47] ^= 1,
                        "missing link" => {
                            a.links.remove(&entry(1));
                        }
                        _ => unreachable!(),
                    }
                    assert_eq!(a.start_fixture(random().unwrap(), roster), Err(AUTH));
                }
            }
            assert!(a.active().is_none() && a.staged.is_none(), "{change}");
            assert!(!binding.permitted(), "{change}");
            assert!(a.seal(0, b"late").is_err());
            assert!(a.activate(&digest, &tags, 0).is_err());
        }
    }
    #[test]
    fn permit_expiring_between_consent_and_build_retires_the_candidate() {
        thread_local! { static TIME: Cell<u64> = const { Cell::new(0) }; }
        let mut r = [member(0), member(1)];
        for room in &mut r {
            room.media = Session::new(room.entry, || Ok(TIME.get()));
        }
        start_all(&mut r[..1]);
        establish(&mut r[..1], 0);
        grant(&r[0]);
        let binding = r[0].media.bind(entry(0), true).unwrap();
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 1);
        let (offers, packages) = offers(&mut r, 0);
        let consent: Vec<_> = r
            .iter_mut()
            .map(|room| room.consent(&offers).unwrap())
            .collect();
        TIME.set(2_999_999_999);
        assert!(binding.permitted() && r[0].pending.is_some());
        TIME.set(3_000_000_000);
        assert_eq!(r[0].build(&incoming(&consent, 0), &packages), Err(STATE));
        assert!(!binding.permitted());
        assert!(r[0].active().is_none() && r[0].pending.is_none() && r[0].candidate.is_none());
    }
    #[test]
    fn losing_authorization_or_the_base_permit_invalidates_a_verified_addition() {
        thread_local! { static TIME: Cell<u64> = const { Cell::new(0) }; }
        for auth_expiry in [false, true] {
            TIME.set(0);
            let mut r = [member(0), member(1)];
            for room in &mut r {
                room.media = Session::new(room.entry, || Ok(TIME.get()));
            }
            start_all(&mut r[..1]);
            establish(&mut r[..1], 0);
            grant(&r[0]);
            TIME.set(1_000_000_000);
            start_all(&mut r);
            assert_eq!(pair_missing(&mut r), 1);
            let (digest, ready, _, boxes) = stage(&mut r, 0);
            let a = &mut r[0];
            let tags = incoming(&ready, 0);
            a.verify_ready(&digest, &tags, &boxes[0]).unwrap();
            a.trust_check().unwrap();
            a.begin_switch().unwrap();
            if auth_expiry {
                a.media.auth_begin().unwrap();
                a.media.auth_finish(500).unwrap();
            }
            let end = if auth_expiry {
                1_500_000_000
            } else {
                3_000_000_000
            };
            TIME.set(end - 1);
            assert!(a.seal(0, b"on time").is_ok());
            TIME.set(end);
            assert!(a.activate(&digest, &tags, 0).is_err());
            assert!(a.seal(0, b"late").is_err());
            assert!(a.active().is_none() && a.staged.is_none() && a.candidate.is_none());
            if auth_expiry {
                assert!(a.links.is_empty());
                assert!(a.media.auth_begin().is_err());
            }
        }
    }
    #[test]
    fn key_package_advertises_only_chirp_suite() {
        let mut r = rooms(2);
        let prepared = decode(&r[1].prepare(entry(0)).unwrap()).unwrap();
        let [_, wire] = fields(&prepared).unwrap();
        let provider = OpenMlsRustCrypto::default();
        let package = KeyPackageIn::tls_deserialize_exact(bytes(wire).unwrap())
            .unwrap()
            .validate(provider.crypto(), ProtocolVersion::Mls10)
            .unwrap();

        // The provider may support additional suites as OpenMLS evolves.
        assert_eq!(package.ciphersuite() as u16, 0x0022);
        assert_eq!(
            package.leaf_node().capabilities().ciphersuites(),
            &[VerifiableCiphersuite::new(0x0022)]
        );
    }
    #[test]
    fn mls_0022_ten_members_wipe_all_leaf_seeds_and_agree_on_voice() {
        let mut r = rooms(10);
        let mut too_many = r[0].candidate.as_ref().unwrap().roster.clone();
        too_many.insert(
            entry(10),
            Identity {
                device: entry(11),
                account: entry(12),
                fingerprint: [11; 48],
            },
        );
        assert_eq!(
            r[0].start_fixture(random().unwrap(), too_many),
            Err("ROOM_FULL")
        );
        establish(&mut r, 0);
        for room in &r {
            grant(room)
        }
        for (i, room) in r.iter().enumerate() {
            let tx = room.media.bind(entry(i), true).unwrap();
            let mut wire = [0; 32];
            tx.process(&[248, i as u8], &mut wire).unwrap();
            for peer in &r {
                if peer.entry == entry(i) {
                    assert!(peer.media.bind(entry(i), false).is_err());
                    continue;
                }
                let rx = peer.media.bind(entry(i), false).unwrap();
                let mut plain = [0; 2];
                rx.process(&wire, &mut plain).unwrap();
                assert_eq!(plain, [248, i as u8]);
                assert!(rx.process(&wire, &mut plain).is_err());
            }
        }
        let msg = r[3].seal(0, b"ten").unwrap();
        for (i, peer) in r.iter_mut().enumerate() {
            if i != 3 {
                assert_eq!(&peer.open(&msg).unwrap()[33..], b"ten")
            }
        }
    }
    #[test]
    fn chat_rejects_insider_forgery_replay_gaps_and_cross_round_packets() {
        let mut r = rooms(3);
        establish(&mut r, 0);
        let old = r[0].active().as_ref().unwrap().confirmation;
        assert!(r[0].seal(0, &[1; 4097]).is_err());
        assert!(r[0].seal(1, &[1; MAX_CHAT]).is_err());
        let first = r[0].seal(0, b"first").unwrap();
        let second = r[0].seal(1, b"descriptor").unwrap();
        assert!(r[2].open(&second).is_err());
        // Bob knows the sender chain. Construct a valid GCM forgery and use
        // Bob's actual Alice->Bob MAC key for Carol's recipient slot.
        let active = r[1].active();
        let sender = &active.as_ref().unwrap().senders[&entry(0)];
        let (_, key) = sender.step().unwrap();
        let v = decode(&first).unwrap();
        let [h, _, t] = fields(&v).unwrap();
        let h = bytes(h).unwrap();
        let c = seal(key.as_ref(), [0; 12], h, b"forged").unwrap();
        let mut tags = bytes(t).unwrap().to_vec();
        let k = &sender.keys.as_ref().unwrap().recv;
        tags[1..33].copy_from_slice(&mac(k.as_ref(), &[h, &c, &[1]])[..32]);
        tags[34..].copy_from_slice(&mac(k.as_ref(), &[h, &c, &[2]])[..32]);
        let forged = array([b(h), b(c), b(tags)]);
        drop(active);
        assert!(r[2].open(&forged).is_err());
        assert!(r[1].open(&forged).is_ok());
        assert_eq!(&r[2].open(&first).unwrap()[32..], b"\0first");
        assert!(r[2].open(&first).is_err());
        assert_eq!(&r[2].open(&second).unwrap()[32..], b"\x01descriptor");
        establish(&mut r, 0);
        assert!(r[0].active().as_ref().unwrap().confirmation != old);
        assert!(r[2].open(&first).is_err());
        r[0].remove(entry(1)).unwrap();
        assert!(r[0].active().is_none());
    }
    #[test]
    fn consent_and_candidate_fail_closed() {
        let mut r = rooms(2);
        let (offers, packages) = offers(&mut r, 0);
        let c0 = r[0].consent(&offers).unwrap();
        let c1 = r[1].consent(&offers).unwrap();
        assert!(r[0].build(&c0, &packages).is_err());
        assert!(r[0].build(&c1, &packages).is_err());
        assert!(r[1].build(&c0, &vec![0; MAX_OBJECT + 1]).is_err());
        assert!(r[1].staged.is_none());
    }
    #[test]
    fn a_peer_four_seconds_behind_can_validate_packages_and_welcome() {
        let mut r = rooms(2);
        let (offers, packages) = offers(&mut r, 0);
        let encoded = decode(&packages).unwrap();
        let [wire] = fields(&encoded).unwrap();
        let package = KeyPackageIn::tls_deserialize_exact(bytes(wire).unwrap()).unwrap();
        // Exercise the signed bytes at the peer's time without changing
        // the system clock or the normal receive-side verification policy.
        let peer_time = LeafNodeLifetimePolicy::VerifyAt(now().unwrap() - 4);
        let verified = package
            .validate_with_lifetime_policy(
                r[0].pending.as_ref().unwrap().provider.crypto(),
                ProtocolVersion::Mls10,
                peer_time,
            )
            .unwrap();
        let issued = verified.life_time();
        assert_eq!(issued.not_after() - issued.not_before(), 120);

        r[0].consent(&offers).unwrap();
        let tags = r[1].consent(&offers).unwrap();
        let result = decode(&r[0].build(&tags, &packages).unwrap()).unwrap();
        let [wire, _, _] = fields(&result).unwrap();
        let message = MlsMessageIn::tls_deserialize_exact(bytes(wire).unwrap()).unwrap();
        let MlsMessageBodyIn::Welcome(welcome) = message.extract() else {
            panic!("expected Welcome");
        };
        let provider = &r[1].pending.as_ref().unwrap().provider;
        let config = MlsGroupJoinConfig::builder().max_past_epochs(0).build();
        let staged = StagedWelcome::build_from_welcome(provider, &config, welcome)
            .unwrap()
            .leaf_node_lifetime_policy(peer_time)
            .build()
            .unwrap();
        assert_eq!(staged.into_group(provider).unwrap().members().count(), 2);
    }
    #[test]
    fn signed_overlong_key_package_and_oversized_package_are_rejected() {
        use openmls_basic_credential::SignatureKeyPair;
        let mut r = rooms(2);
        let external = OpenMlsRustCrypto::default();
        let signer = SignatureKeyPair::new(SUITE.signature_algorithm()).unwrap();
        let t = now().unwrap();
        let package = KeyPackage::builder()
            .key_package_lifetime(Lifetime::init(t, t + 121))
            .leaf_node_capabilities(capabilities())
            .build(
                SUITE,
                &external,
                &signer,
                credential(entry(1), signer.public()),
            )
            .unwrap()
            .key_package()
            .tls_serialize_detached()
            .unwrap();
        // The peer knows its real pair key and consents to its own bad
        // package. This reaches the local policy check with a valid tag.
        for wire in [package, vec![0; MAX_PACKAGE + 1]] {
            if r[0].candidate.is_none() {
                start_all(&mut r)
            }
            let prepared = decode(&r[0].prepare(entry(0)).unwrap()).unwrap();
            let [own, _] = fields(&prepared).unwrap();
            let reference = package_reference(&external, &wire).unwrap();
            let other = V::Array(vec![
                b(entry(1)),
                b([42; 32]),
                b(signer.public()),
                b(reference),
            ]);
            r[0].consent(&array([own.clone(), other])).unwrap();
            let digest = r[0]
                .pending
                .as_ref()
                .unwrap()
                .intent
                .as_ref()
                .unwrap()
                .digest;
            let tag = r[1].tags(b"round_consent", &digest).unwrap();
            assert!(r[0].build(&tag, &array([b(wire)])).is_err());
            assert!(r[0].staged.is_none());
        }
    }
    #[test]
    fn changed_welcome_fails_without_disturbing_active_round() {
        let mut r = rooms(2);
        establish(&mut r, 0);
        let old = r[1].active().as_ref().unwrap().confirmation;
        let (offers, packages) = offers(&mut r, 0);
        let c0 = r[0].consent(&offers).unwrap();
        let c1 = r[1].consent(&offers).unwrap();
        let result = decode(&r[0].build(&c1, &packages).unwrap()).unwrap();
        let [w, _, _] = fields(&result).unwrap();
        let mut wire = bytes(w).unwrap().to_vec();
        *wire.last_mut().unwrap() ^= 1;
        assert!(r[1].build(&c0, &wire).is_err());
        assert!(r[1].staged.is_none());
        assert!(r[1].active().as_ref().unwrap().confirmation == old);
        r[0].discard();
        assert!(r[0].staged.is_none());
        assert!(r[0].active().as_ref().unwrap().confirmation == old);
        let packet = r[0].seal(0, b"still active").unwrap();
        assert_eq!(&r[1].open(&packet).unwrap()[33..], b"still active");
        start_all(&mut r);
        assert_eq!(pair_missing(&mut r), 0);
        establish(&mut r, 0);
    }
    #[test]
    fn changed_roster_and_missing_tags_cannot_authorize_a_round() {
        let mut r = rooms(3);
        let (offers, packages) = offers(&mut r, 0);
        let mut v = decode(&offers).unwrap();
        let list = v.as_array_mut().unwrap();
        assert!(r[0].consent(&array(list[..2].to_vec())).is_err());
        list[0].as_array_mut().unwrap()[1] = b([99; 32]);
        assert!(r[0].consent(&encode(&v)).is_err());
        r[0].consent(&offers).unwrap();
        let one = r[1].consent(&offers).unwrap();
        assert!(r[0].build(&one[..32], &packages).is_err());
        assert!(r[0].staged.is_none());
    }
    #[test]
    fn authenticated_bad_gcm_and_malformed_tags_do_not_advance_the_chain() {
        let mut r = rooms(2);
        establish(&mut r, 0);
        let good = r[0].seal(0, &[b'x'; 4096]).unwrap();
        let v = decode(&good).unwrap();
        let [header, c, _] = fields(&v).unwrap();
        let mut changed = bytes(c).unwrap().to_vec();
        changed[0] ^= 1;
        let active = r[0].active();
        let key = &active.as_ref().unwrap().senders[&entry(1)]
            .keys
            .as_ref()
            .unwrap()
            .send;
        let mut tag = vec![1];
        tag.extend_from_slice(&mac(key.as_ref(), &[bytes(header).unwrap(), &changed, &[1]])[..32]);
        drop(active);
        assert!(
            r[1].open(&array([header.clone(), b(changed), b(&tag)]))
                .is_err()
        );
        tag[0] = 0;
        assert!(
            r[1].open(&array([header.clone(), c.clone(), b(tag)]))
                .is_err()
        );
        assert_eq!(r[1].open(&good).unwrap().len(), 33 + 4096);
    }
    #[test]
    fn solo_round_and_hard_expiry() {
        let mut r = rooms(1);
        establish(&mut r, 0);
        r[0].media.close();
        assert!(r[0].seal(0, b"late").is_err());
        assert!(r[0].active().is_none());
    }
}
