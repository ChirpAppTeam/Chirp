use super::*;

pub fn boxes(v: &V, count: usize, request: bool) -> Result<&[V]> {
    let a = v.as_array().ok_or(INVALID)?;
    if a.len() != count
        || !a
            .iter()
            .all(|x| matches!(x, V::Null) || bytes(x).is_ok_and(|p| p.len() == 37))
        || (request
            && a.iter().any(|x| matches!(x, V::Null))
            && a.iter().any(|x| !matches!(x, V::Null)))
    {
        return Err(INVALID);
    }
    Ok(a)
}
pub(crate) fn status_key(salt: &[u8], pair: &[u8], c: &Hash, s: &Id, r: &Id) -> Key {
    derive(
        salt,
        pair,
        &[b"chirp-v6-audio-direction-v2".as_slice(), c, s, r].concat(),
    )
}

// Room hands off temporary Zeroizing keys. Only the boxed channel retains
// them, and dropping the channel on a switch leaves just the media Rx.
#[derive(Default)]
pub(super) struct Channel {
    send: Secret,
    pub recv: Secret,
    pub fresh: Fresh,
    terminal: Option<[u8; 37]>,
}
impl Channel {
    pub fn new(keys: &crate::security::Pair) -> Box<Self> {
        let mut channel = Box::<Self>::default();
        channel.send.write(keys.send.as_ref());
        channel.recv.write(keys.recv.as_ref());
        channel
    }

    pub fn packet(
        &mut self,
        now: u64,
        state: u8,
        c: &Hash,
        s: &Id,
        r: &Id,
        sent_next: impl FnOnce() -> u32,
    ) -> Result<V> {
        // A granted request needs a full row. Retransmit the exact terminal
        // ciphertext without allocating a nonce or changing its send time.
        if let Some(wire) = &self.terminal {
            return Ok(b(wire));
        }
        let echo = self.fresh.received;
        let next = sent_next();
        let seq = self.fresh.send(now).ok_or(STATE)?;
        let wire = Report {
            seq,
            echo,
            next,
            state,
        }
        .encode(&self.send, c, s, r)?;
        if seq == u64::MAX {
            self.send.zeroize();
            self.terminal = Some(fixed(&wire)?);
        }
        Ok(V::Bytes(wire))
    }
}
#[derive(Debug, PartialEq, Eq, Copy, Clone)]
pub struct Report {
    pub seq: u64,
    pub echo: u64,
    pub next: u32,
    pub state: u8,
}
fn context(c: &Hash, s: &Id, r: &Id, seq: u64) -> ([u8; 12], Vec<u8>) {
    let mut iv = [0; 12];
    iv[4..].copy_from_slice(&seq.to_be_bytes());
    (
        iv,
        [b"chirp-voice-progress-v1".as_slice(), c, s, r, &iv[4..]].concat(),
    )
}
impl Report {
    pub fn encode(self, key: &Secret, c: &Hash, s: &Id, r: &Id) -> Result<Vec<u8>> {
        if self.seq == 0 || self.next > END || self.state > 4 {
            return Err(INVALID);
        }
        let (iv, aad) = context(c, s, r, self.seq);
        let mut p = Zeroizing::new([0; 13]);
        p[0] = self.state;
        p[1..9].copy_from_slice(&self.echo.to_be_bytes());
        p[9..].copy_from_slice(&self.next.to_be_bytes());
        let mut out = self.seq.to_be_bytes().to_vec();
        out.extend(seal(key.bytes(), iv, &aad, p.as_ref())?);
        Ok(out)
    }
    pub fn decode(key: &Secret, c: &Hash, s: &Id, r: &Id, wire: &[u8]) -> Result<Self> {
        if wire.len() != 37 {
            return Err(INVALID);
        }
        let seq = u64::from_be_bytes(fixed(&wire[..8])?);
        let (iv, aad) = context(c, s, r, seq);
        let p = Zeroizing::new(open(key.bytes(), iv, &aad, &wire[8..])?);
        let report = Self {
            seq,
            state: p[0],
            echo: u64::from_be_bytes(fixed(&p[1..9])?),
            next: u32::from_be_bytes(fixed(&p[9..])?),
        };
        if seq == 0 || report.state > 4 || report.next > END {
            return Err(INVALID);
        }
        Ok(report)
    }
}
#[derive(Default)]
pub struct Fresh {
    pub(super) sent: u64,
    pub received: u64,
    // High-water evidence is only for comparing a frozen base sequence.
    // It survives display expiry but is never a source of display values.
    authenticated: u8,
    reported: u32,
    used: u64,
    recent: [(u64, u64); 8],
    pub visible: Option<(u8, u64)>,
    initial: Option<(u8, u64)>,
}
impl Fresh {
    #[cfg(test)]
    pub fn set_penultimate_sequence(&mut self) {
        self.sent = u64::MAX - 1;
    }

    pub fn expire(&mut self, now: u64) {
        if self.visible.is_some_and(|(_, d)| now >= d) {
            self.visible = None
        }
        if self.initial.is_some_and(|(_, d)| now >= d) {
            self.initial = None;
        }
    }
    pub fn install(&mut self, base: &Self, sequence: u64, state: u8, until: u64) {
        if until != 0 && state != 0 && (base.received <= sequence || base.authenticated == state) {
            self.initial = Some((state, until));
        }
    }
    pub fn display(&self) -> Option<(u8, u64)> {
        self.visible.or(self.initial)
    }
    pub fn cap(&mut self, end: u64) {
        for (_, until) in self.visible.iter_mut().chain(&mut self.initial) {
            *until = (*until).min(end);
        }
    }
    pub fn send(&mut self, now: u64) -> Option<u64> {
        self.sent = self.sent.checked_add(1)?;
        self.recent[self.sent as usize % 8] = (self.sent, now);
        Some(self.sent)
    }
    // Return accepted progress even when the echo cannot establish UI freshness.
    pub fn receive(&mut self, p: Report, now: u64, permit_until: u64) -> Option<u32> {
        self.expire(now);
        if p.seq <= self.received || p.next < self.reported || p.next > END || p.state > 4 {
            return None;
        }
        self.received = p.seq;
        self.authenticated = p.state;
        if self.initial.is_some_and(|(state, _)| state != p.state) {
            self.initial = None;
        }
        self.reported = p.next;
        let (seq, t) = self.recent[p.echo as usize % 8];
        self.visible = None;
        if p.echo != 0 && p.echo >= self.used && seq == p.echo && now >= t && now - t < 5 * SECOND {
            self.used = p.echo;
            self.initial = None;
            let until = (t + 5 * SECOND).min(now + 3 * SECOND).min(permit_until);
            self.visible = (p.state != 0 && now < until).then_some((p.state, until));
        }
        Some(p.next)
    }
}

#[test]
fn status_sequence_never_wraps() {
    let mut channel = Channel::new(&crate::security::Pair {
        send: Zeroizing::new([1; 32]),
        recv: Zeroizing::new([2; 32]),
    });
    channel.fresh.set_penultimate_sequence();
    let (c, a, b) = ([3; 48], [4; 32], [5; 32]);
    let last = channel.packet(0, 1, &c, &a, &b, || 42).unwrap();
    assert!(channel.send.bytes() == [0; 32]);
    assert!(channel.recv.bytes() == [2; 32]);
    assert_eq!(channel.fresh.send(1), None);
    assert_eq!(channel.fresh.sent, u64::MAX);
    assert_eq!(
        channel.packet(4 * SECOND, 4, &c, &a, &b, || 99).unwrap(),
        last
    );
    let reply = Report {
        seq: u64::MAX,
        echo: u64::MAX,
        next: 42,
        state: 4,
    };
    assert_eq!(
        channel.fresh.receive(reply, 5 * SECOND, 7 * SECOND),
        Some(42)
    );
    assert_eq!(channel.fresh.visible, None);
}
