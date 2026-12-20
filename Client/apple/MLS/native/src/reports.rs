//! Per-recipient room verification. Candidate keys never enter the active
//! session. Only the verified rows and the independent active channels move.
use crate::{crypto::*, security::Pair, *};
use zeroize::{Zeroize, Zeroizing};

mod context;
pub(crate) use context::Kind;
pub(crate) use context::{Context, Identity, Roster, Target, roster};
mod ledger;
pub(crate) use ledger::Ledger;
mod rotation;
pub(crate) use rotation::{Activation, Freeze, ROTATE_EXPORT, Rotation};
#[cfg(test)]
mod tests;

const SECOND: u64 = 1_000_000_000;
pub(crate) const EXPORT: &str = "chirp-room-security-v1/trust";

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Scope {
    revision: u64,
    rh: Hash,
    me: usize,
    count: usize,
}
impl Scope {
    fn allowed(self, index: usize) -> u16 {
        ((1u16 << self.count) - 1) ^ (1u16 << index)
    }
    fn peers(self) -> impl Iterator<Item = usize> {
        (0..self.count).filter(move |i| *i != self.me)
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
pub(crate) struct Row {
    rev: u64,
    mask: u16,
}
impl Row {
    fn validate(self, allowed: u16) -> Result<Self> {
        if self.rev == 0 || self.mask & !allowed != 0 {
            return Err(AUTH);
        }
        Ok(self)
    }
    fn set(self, mask: u16, allowed: u16) -> Result<Self> {
        if self.rev != 0 && mask == self.mask {
            return Ok(self);
        }
        Self {
            rev: self.rev.checked_add(1).ok_or(STATE)?,
            mask,
        }
        .validate(allowed)
    }
    fn compare(self, floor: Self) -> Result<bool> {
        if self.rev == floor.rev && self.mask != floor.mask {
            return Err(AUTH);
        }
        Ok(self.rev >= floor.rev)
    }
}

struct Direction {
    key: Box<Key>,
    x: V,
}
impl Direction {
    fn new(x: V, export: &Key, secret: &Key) -> Self {
        let info = array(["trust-key".into(), x.clone()]);
        let key = Box::new(derive(export.as_ref(), secret.as_ref(), &info));
        Self { key, x }
    }
    fn aad(&self, seq: u64) -> Vec<u8> {
        array(["trust-aad".into(), self.x.clone(), seq.into()])
    }
    fn nonce(seq: u64) -> [u8; 12] {
        let mut n = [0; 12];
        n[4..].copy_from_slice(&seq.to_be_bytes());
        n
    }
    fn seal(&self, row: Row, seq: u64, echo: u64) -> Result<Vec<u8>> {
        let mut p = Zeroizing::new([0u8; 18]);
        p[..8].copy_from_slice(&row.rev.to_be_bytes());
        p[8..10].copy_from_slice(&row.mask.to_be_bytes());
        p[10..].copy_from_slice(&echo.to_be_bytes());
        let mut wire = Vec::with_capacity(42);
        if seq != 0 {
            wire.extend(seq.to_be_bytes());
        }
        let len = if seq == 0 { 10 } else { 18 };
        wire.extend(seal(
            self.key.as_slice(),
            Self::nonce(seq),
            &self.aad(seq),
            &p[..len],
        )?);
        Ok(wire)
    }
    fn open(&self, packet: &[u8], active: bool, allowed: u16) -> Result<(Row, u64, u64)> {
        let (seq, ct) = match (active, packet.len()) {
            (false, 26) => (0, packet),
            (true, 42) => {
                let seq = u64::from_be_bytes(fixed(&packet[..8])?);
                if seq == 0 {
                    return Err(INVALID);
                }
                (seq, &packet[8..])
            }
            _ => return Err(INVALID),
        };
        let p = Zeroizing::new(open(
            self.key.as_slice(),
            Self::nonce(seq),
            &self.aad(seq),
            ct,
        )?);
        let row = Row {
            rev: u64::from_be_bytes(fixed(&p[..8])?),
            mask: u16::from_be_bytes(fixed(&p[8..10])?),
        }
        .validate(allowed)?;
        let echo = if active {
            u64::from_be_bytes(fixed(&p[10..])?)
        } else {
            0
        };
        Ok((row, seq, echo))
    }
}

struct Directions {
    send: Direction,
    recv: Direction,
}
struct Snapshot {
    inbound: Hash,
    rows: Vec<Row>,
}
pub(crate) struct Prepared {
    scope: Scope,
    until: u64,
    candidate: Vec<Directions>,
    active: Vec<Directions>,
    sent: Option<(Row, Vec<u8>)>,
    verified: Option<Snapshot>,
}
impl Prepared {
    pub fn sent_ready(&self) -> bool {
        self.sent.is_some()
    }
    pub fn new(scope: Scope, challenge: u64) -> Self {
        Self {
            scope,
            until: challenge + 5 * SECOND,
            candidate: vec![],
            active: vec![],
            sent: None,
            verified: None,
        }
    }
    pub fn add(
        &mut self,
        context: &Context,
        confirmation: &Hash,
        export: &Key,
        pair: &Pair,
        me: &Id,
        peer: &Id,
    ) {
        let keys = |phase| Directions {
            send: Direction::new(
                context.direction(confirmation, phase, me, peer),
                export,
                &pair.send,
            ),
            recv: Direction::new(
                context.direction(confirmation, phase, peer, me),
                export,
                &pair.recv,
            ),
        };
        self.candidate.push(keys("candidate"));
        self.active.push(keys("active"));
    }
    // Any partial failure consumes the candidate at the FFI boundary. Wipe
    // each sending key immediately, even though the cached bytes are public.
    pub fn ready(&mut self, row: Row) -> Result<Vec<u8>> {
        if let Some((_, wire)) = &self.sent {
            return Ok(wire.clone());
        }
        let mut packets = Vec::with_capacity(self.candidate.len());
        for d in &mut self.candidate {
            let packet = d.send.seal(row, 0, 0)?;
            d.send.key.zeroize();
            packets.push(V::Bytes(packet));
        }
        let wire = array(packets);
        self.sent = Some((row, wire.clone()));
        Ok(wire)
    }
    pub fn verify(&mut self, inbound: &[u8]) -> Result<()> {
        let digest = hash(&[inbound]);
        if let Some(saved) = &self.verified {
            return check(&saved.inbound, &digest);
        }
        let v = decode(inbound)?;
        let boxes = v.as_array().ok_or(INVALID)?;
        if boxes.len() + 1 != self.scope.count || boxes.len() != self.candidate.len() {
            return Err(INVALID);
        }
        let mut rows = vec![Row::default(); self.scope.count];
        rows[self.scope.me] = self.sent.as_ref().ok_or(STATE)?.0;
        for ((i, d), packet) in self.scope.peers().zip(&self.candidate).zip(boxes) {
            rows[i] = d.recv.open(bytes(packet)?, false, self.scope.allowed(i))?.0;
        }
        self.verified = Some(Snapshot {
            inbound: digest,
            rows,
        });
        self.candidate.clear();
        Ok(())
    }
}

// Structural failure invalidates the whole reply before either subsystem
// mutates. AEAD or payload failure is isolated to its sender.
pub(crate) fn packets(v: &V, count: usize) -> Result<&[V]> {
    let rows = v.as_array().ok_or(INVALID)?;
    if rows.len() != count
        || rows.iter().any(|x| {
            !matches!(x, V::Null) && !bytes(x).is_ok_and(|p| p.len() == 42 && p[..8] != [0; 8])
        })
    {
        return Err(INVALID);
    }
    Ok(rows)
}
