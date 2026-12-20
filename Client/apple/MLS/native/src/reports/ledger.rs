use super::*;

// The media book owns these values. All comparisons at activation run under
// the same writer as PERMIT_FINISH and TRUST_SET. Retirement keeps only the
// current roster's high-water marks. No old keys or echo windows survive.
#[derive(Default)]
pub(crate) struct Ledger {
    current: Option<Baseline>,
    active: Option<Active>,
    next: Option<Proposal>,
}
struct Proposal {
    id: Id,
    scope: Scope,
    hard: u64,
    local: Row,
}
struct Baseline {
    scope: Scope,
    rows: Vec<Floor>,
    // Reserving a local revision for a proposal must neither publish it nor
    // make that number available for a different mask after cancellation.
    issued: Row,
}
#[derive(Clone, Copy, Default)]
struct Floor {
    row: Row,
    conflict: bool,
}
impl Floor {
    // Mandatory ready rows use compare directly and reject disagreement.
    // Authenticated supplements and normal reports share the active rule.
    fn accept(&mut self, row: Row) -> bool {
        match row.compare(self.row) {
            Err(_) => self.conflict = true,
            Ok(false) => return false,
            Ok(true) if row.rev > self.row.rev => {
                *self = Self {
                    row,
                    conflict: false,
                }
            }
            Ok(true) => (),
        }
        !self.conflict
    }
}
struct Active {
    id: Id,
    peers: Vec<Peer>,
}
struct Peer {
    keys: Directions,
    window: Window,
}
#[derive(Default)]
struct Window {
    sent: u64,
    received: u64,
    recent: [(u64, u64); 8],
    used_echo: u64,
    until: u64,
    initial: u64,
}
impl Window {
    fn reserve(&mut self, now: u64) -> Result<u64> {
        self.sent = self.sent.checked_add(1).ok_or(STATE)?;
        self.recent[self.sent as usize % 8] = (self.sent, now);
        Ok(self.sent)
    }
    fn receive(&mut self, floor: &mut Floor, row: Row, seq: u64, echo: u64, now: u64, end: u64) {
        if seq <= self.received {
            return;
        }
        self.received = seq;
        let previous = floor.row;
        let accepted = floor.accept(row);
        if floor.conflict || floor.row != previous {
            self.until = 0;
            self.initial = 0;
        }
        if !accepted {
            return;
        }
        let (saved, t) = self.recent[echo as usize % 8];
        if echo > self.used_echo && echo == saved && t <= now && now < t + 5 * SECOND {
            self.used_echo = echo;
            self.initial = 0;
            self.until = (t + 5 * SECOND).min(now + 3 * SECOND).min(end);
        }
    }
}

impl Ledger {
    pub fn prepare(&mut self, id: Id, scope: Scope, hard: u64) {
        self.next = Some(Proposal {
            id,
            scope,
            hard,
            local: Row::default(),
        });
    }
    pub fn forget_membership(&mut self) {
        self.current = None;
    }
    pub fn discard(&mut self) {
        self.next = None;
    }
    pub fn retire(&mut self) {
        self.active = None;
        self.discard();
    }
    fn live(&self, id: Id) -> bool {
        self.active.as_ref().is_some_and(|a| a.id == id)
    }
    pub fn set(&mut self, id: Id, mask: u16, now: u64) -> Result<u64> {
        if self.live(id) {
            let current = self.current.as_mut().ok_or(STATE)?;
            let i = current.scope.me;
            current.issued = current.issued.set(mask, current.scope.allowed(i))?;
            current.rows[i].row = current.issued;
            return Ok(current.issued.rev);
        }
        let p = self
            .next
            .as_mut()
            .filter(|p| p.id == id && now < p.hard)
            .ok_or(STATE)?;
        let allowed = p.scope.allowed(p.scope.me);
        p.local = if let Some(c) = self.current.as_mut().filter(|c| c.scope == p.scope) {
            c.issued = c.issued.set(mask, allowed)?;
            c.issued
        } else {
            p.local.set(mask, allowed)?
        };
        Ok(p.local.rev)
    }
    pub fn local(&self, id: Id, now: u64) -> Result<Row> {
        let p = self
            .next
            .as_ref()
            .filter(|p| p.id == id && now < p.hard)
            .ok_or(STATE)?;
        let mut row = p.local;
        if let Some(c) = self.current.as_ref().filter(|c| c.scope == p.scope) {
            let active = c.rows[p.scope.me].row;
            if !row.compare(active)? {
                row = active;
            }
        }
        row.validate(p.scope.allowed(p.scope.me))
    }
    // Recompute against the latest floors, including updates after VERIFY_READY.
    fn merge(&self, id: Id, ready: &Prepared, now: u64) -> Result<(Baseline, Vec<u64>)> {
        let scope = ready.scope;
        let snapshot = ready.verified.as_ref().ok_or(STATE)?;
        if self.next.as_ref().is_none_or(|p| p.scope != scope)
            || ready.active.len() + 1 != scope.count
        {
            return Err(STATE);
        }
        let same = self.current.as_ref().filter(|c| c.scope == scope);
        let mut rows = same
            .map(|c| c.rows.clone())
            .unwrap_or_else(|| vec![Floor::default(); scope.count]);
        let local = self.local(id, now)?;
        snapshot.rows[scope.me].compare(local)?;
        rows[scope.me].row = local;
        let mut deadlines = Vec::with_capacity(scope.count - 1);
        for i in scope.peers() {
            let row = snapshot.rows[i];
            let floor = &mut rows[i];
            if row.compare(floor.row)? {
                if row.rev > floor.row.rev {
                    *floor = Floor {
                        row,
                        conflict: false,
                    };
                }
                deadlines.push(ready.until);
            } else {
                // An authenticated snapshot that lost a race is not evidence
                // for the new round, but it is safe to finish a rotation.
                deadlines.push(0);
            }
        }
        let issued = same.map_or(local, |c| c.issued);
        Ok((
            Baseline {
                scope,
                rows,
                issued,
            },
            deadlines,
        ))
    }
    pub fn check(&self, id: Id, ready: &Prepared, now: u64) -> Result<()> {
        self.merge(id, ready, now).map(|_| ())
    }
    pub fn activate(
        &mut self,
        id: Id,
        ready: Prepared,
        now: u64,
        end: u64,
        rotation: Option<(&Activation, u64)>,
    ) -> Result<bool> {
        // Check *all* mandatory rows against the live floors first. Even a
        // higher supplement must never hide a conflicting ready.
        let (mut current, mut deadlines) = self.merge(id, &ready, now)?;
        let mut initial = vec![0; deadlines.len()];
        if let Some((decision, until)) = rotation {
            if decision.rows.len() != deadlines.len() {
                return Err(STATE);
            }
            deadlines.fill(0);
            for ((i, packet), slot) in current.scope.peers().zip(&decision.rows).zip(&mut initial) {
                if let Some(p) = packet
                    && current.rows[i].accept(p.row)
                {
                    *slot = until.min(end);
                }
            }
        }
        let fresh = initial.iter().any(|&t| t > now);
        let peers = ready
            .active
            .into_iter()
            .zip(deadlines)
            .zip(initial)
            .map(|((keys, until), initial)| Peer {
                keys,
                window: Window {
                    initial,
                    until: until.min(end),
                    ..Window::default()
                },
            })
            .collect();
        self.current = Some(current);
        self.active = Some(Active { id, peers });
        self.next = None;
        Ok(fresh)
    }
    pub fn cap(&mut self, end: u64) {
        if let Some(active) = &mut self.active {
            for p in &mut active.peers {
                p.window.until = p.window.until.min(end);
                p.window.initial = p.window.initial.min(end);
            }
        }
    }
    pub fn send(&mut self, id: Id, now: u64) -> Result<V> {
        let c = self.current.as_ref().ok_or(STATE)?;
        let a = self.active.as_mut().filter(|a| a.id == id).ok_or(STATE)?;
        let row = c.rows[c.scope.me].row;
        let mut out = Vec::with_capacity(a.peers.len());
        for peer in &mut a.peers {
            let seq = peer.window.reserve(now)?;
            let packet = peer.keys.send.seal(row, seq, peer.window.received)?;
            if seq == u64::MAX {
                peer.keys.send.key.zeroize();
            }
            out.push(V::Bytes(packet));
        }
        Ok(V::Array(out))
    }
    pub fn authenticate(&self, packets: &[V]) -> Result<Vec<Option<(Row, u64, u64)>>> {
        let scope = self.current.as_ref().ok_or(STATE)?.scope;
        let active = self.active.as_ref().ok_or(STATE)?;
        Ok(scope
            .peers()
            .zip(&active.peers)
            .zip(packets)
            .map(|((i, peer), packet)| {
                let V::Bytes(wire) = packet else {
                    return None;
                };
                peer.keys.recv.open(wire, true, scope.allowed(i)).ok()
            })
            .collect())
    }
    pub fn receive(
        &mut self,
        verified: Vec<Option<(Row, u64, u64)>>,
        now: u64,
        end: u64,
    ) -> Result<()> {
        let c = self.current.as_mut().ok_or(STATE)?;
        let a = self.active.as_mut().ok_or(STATE)?;
        for ((i, peer), packet) in c.scope.peers().zip(&mut a.peers).zip(verified) {
            peer.window.until = peer.window.until.min(end);
            peer.window.initial = peer.window.initial.min(end);
            if let Some((row, seq, echo)) = packet {
                peer.window
                    .receive(&mut c.rows[i], row, seq, echo, now, end);
            }
        }
        Ok(())
    }
    pub fn view(&self, id: Id, now: u64) -> Result<Vec<u8>> {
        let c = self.current.as_ref().ok_or(STATE)?;
        let a = self.active.as_ref().filter(|a| a.id == id).ok_or(STATE)?;
        let mut peers = a.peers.iter();
        let mut rows = Vec::with_capacity(c.scope.count);
        for (i, floor) in c.rows.iter().enumerate() {
            let row = floor.row;
            let (mask, ms, status) = if i == c.scope.me {
                (row.mask.into(), 0, "local")
            } else {
                let window = &peers.next().ok_or(STATE)?.window;
                let until = window.until.max(window.initial);
                let left = until.saturating_sub(now) / 1_000_000;
                if floor.conflict {
                    (V::Null, 0, "conflict")
                } else if left > 0 {
                    (row.mask.into(), left, "fresh")
                } else {
                    (V::Null, 0, "pending")
                }
            };
            rows.push(V::Array(vec![
                row.rev.into(),
                mask,
                ms.into(),
                status.into(),
            ]));
        }
        Ok(array([
            c.scope.revision.into(),
            b(c.scope.rh),
            V::Array(rows),
        ]))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotation_evidence_ready_first_even_when_proof_is_expired() {
        let data: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../../../internal/testv6/testdata/room-security-v1/rotation-clock.json"
        ))
        .unwrap();
        let cases = data["evidence"].as_array().unwrap();
        assert_eq!(cases.len(), 10);
        let (old, next) = ([5; 32], [6; 32]);
        let ready = |id| Prepared::for_audio_test([2; 32], vec![[1; 32]], id);
        for case in cases {
            let row = |field: &str| Row {
                rev: case[field][0].as_u64().unwrap(),
                mask: case[field][1].as_u64().unwrap() as u16,
            };
            for until in [0, SECOND] {
                let mut book = Ledger::default();
                let mut initial = ready(old);
                initial.verified.as_mut().unwrap().rows[0] = row("floor");
                book.prepare(old, initial.scope, 120 * SECOND);
                book.set(old, 0, 0).unwrap();
                book.activate(old, initial, 0, 120 * SECOND, None).unwrap();
                let mut candidate = ready(next);
                candidate.verified.as_mut().unwrap().rows[0] = row("ready");
                book.prepare(next, candidate.scope, 120 * SECOND);
                book.set(next, 0, 0).unwrap();
                let supplement = case["box"].as_array().map(|p| rotation::Supplement {
                    row: row("box"),
                    state: p[2].as_u64().unwrap() as u8,
                    sequence: p[3].as_u64().unwrap(),
                });
                let decision = Activation {
                    base: old,
                    host_until: 3 * SECOND,
                    grant_until: 3 * SECOND,
                    proof_until: until,
                    grace_until: 0,
                    rows: vec![supplement],
                };
                let result =
                    book.activate(next, candidate, 0, 120 * SECOND, Some((&decision, until)));
                let name = case["name"].as_str().unwrap();
                let status = case["trust"].as_str().unwrap();
                if status == "reject" {
                    assert!(result.is_err() && book.live(old), "{name}");
                    continue;
                }
                let fresh = status == "fresh" && until > 0;
                assert_eq!(result.unwrap(), fresh, "{name}");
                let view = decode(&book.view(next, 0).unwrap()).unwrap();
                let list = &fields::<3>(&view).unwrap()[2];
                let [rev, mask, left, state] = fields(&fields::<2>(list).unwrap()[0]).unwrap();
                assert_eq!(
                    num(rev).unwrap(),
                    case["revision"].as_u64().unwrap(),
                    "{name}"
                );
                assert_eq!(num(left).unwrap(), if fresh { 1000 } else { 0 }, "{name}");
                assert_eq!(num(mask).is_ok(), fresh);
                assert_eq!(
                    state.as_text().unwrap(),
                    if status == "fresh" && !fresh {
                        "pending"
                    } else {
                        status
                    }
                );
                let window = &book.active.as_ref().unwrap().peers[0].window;
                assert_eq!((window.sent, window.received, window.until), (0, 0, 0));
                if status == "conflict" {
                    book.send(next, 0).unwrap();
                    book.receive(vec![Some((row("floor"), 1, 1))], 0, 3 * SECOND)
                        .unwrap();
                    assert!(book.current.as_ref().unwrap().rows[0].conflict);
                    let high = Row { rev: 3, mask: 2 };
                    book.receive(vec![Some((high, 2, 0))], 0, 3 * SECOND)
                        .unwrap();
                    assert!(!book.current.as_ref().unwrap().rows[0].conflict);
                    assert_eq!(book.active.as_ref().unwrap().peers[0].window.until, 0);
                }
            }
        }
    }

    #[test]
    fn initial_proof_is_not_an_echo_or_a_fallback() {
        let mut window = Window {
            initial: SECOND,
            ..Window::default()
        };
        let row = Row { rev: 1, mask: 1 };
        let mut floor = Floor {
            row,
            conflict: false,
        };
        window.reserve(0).unwrap();
        window.receive(&mut floor, row, 1, 0, SECOND / 2, 3 * SECOND);
        assert_eq!((window.initial, window.until), (SECOND, 0));
        window.receive(&mut floor, row, 2, 1, SECOND / 2, 3 * SECOND);
        assert_eq!((window.initial, window.until), (0, 3 * SECOND));
        window.receive(
            &mut floor,
            Row { rev: 2, mask: 0 },
            3,
            0,
            SECOND / 2,
            3 * SECOND,
        );
        assert_eq!((window.initial, window.until), (0, 0));
    }

    #[test]
    fn permit_matrix_replay_conflict_and_higher_without_echo() {
        let mut window = Window::default();
        let mut floor = Floor::default();
        let high = Row { rev: 2, mask: 1 };
        let low = Row { rev: 1, mask: 0 };
        window.reserve(0).unwrap();
        window.receive(&mut floor, high, 1, 0, 0, 10 * SECOND);
        assert!(floor.row == high && window.until == 0);
        window.receive(&mut floor, high, 2, 1, SECOND, 10 * SECOND);
        assert_eq!(window.until, 4 * SECOND);
        window.reserve(2 * SECOND).unwrap();
        for (row, seq, echo) in [(low, 3, 2), (high, 2, 2), (high, 4, 1)] {
            window.receive(&mut floor, row, seq, echo, 2 * SECOND, 10 * SECOND);
            assert!(floor.row == high && !floor.conflict);
            assert_eq!(window.until, 4 * SECOND);
        }
        window.receive(&mut floor, high, 5, 2, 3 * SECOND, 10 * SECOND);
        assert_eq!(window.until, 6 * SECOND);
        window.receive(
            &mut floor,
            Row { rev: 2, mask: 0 },
            6,
            2,
            3 * SECOND,
            10 * SECOND,
        );
        assert!(floor.conflict && window.until == 0 && floor.row == high);
        let next = Row { rev: 3, mask: 0 };
        window.receive(&mut floor, next, 7, 0, 3 * SECOND, 10 * SECOND);
        assert!(floor.row == next && !floor.conflict && window.until == 0);
        window.receive(&mut floor, high, 8, 2, 3 * SECOND, 10 * SECOND);
        assert!(floor.row == next && window.until == 0);
    }

    #[test]
    fn sent_window_age_repeated_echo_and_exhaustion() {
        let mut w = Window::default();
        let mut floor = Floor::default();
        let row = Row { rev: 1, mask: 1 };
        for _ in 0..9 {
            w.reserve(0).unwrap();
        }
        for (seq, echo) in [(1, 0), (2, 1), (3, 10)] {
            w.receive(&mut floor, row, seq, echo, SECOND, 10 * SECOND);
            assert_eq!(w.until, 0);
        }
        w.receive(&mut floor, row, 4, 2, SECOND, 3 * SECOND);
        assert_eq!(w.until, 3 * SECOND);
        w.receive(&mut floor, row, 5, 2, 2 * SECOND, 10 * SECOND);
        assert_eq!(w.until, 3 * SECOND);
        w.receive(&mut floor, row, 6, 8, 4 * SECOND, 10 * SECOND);
        assert_eq!(w.until, 5 * SECOND);
        w.receive(&mut floor, row, 7, 9, 5 * SECOND, 10 * SECOND);
        assert_eq!(w.used_echo, 8);
        assert_eq!(w.until, 5 * SECOND);
        w.sent = u64::MAX - 1;
        assert_eq!(w.reserve(6 * SECOND).unwrap(), u64::MAX);
        assert!(w.reserve(6 * SECOND).is_err());
        assert_eq!(w.sent, u64::MAX);
        let terminal = Row {
            rev: u64::MAX,
            mask: 1,
        };
        assert!(terminal.set(1, 1).unwrap() == terminal);
        assert!(terminal.set(0, 1).is_err());
    }

    #[test]
    fn last_active_packet_is_spent_even_if_the_request_is_lost() {
        let id = [5; 32];
        let mut book = Ledger::default();
        let ready = Prepared::for_audio_test([1; 32], vec![[2; 32]], id);
        book.prepare(id, ready.scope, 120 * SECOND);
        book.set(id, 0, 0).unwrap();
        book.activate(id, ready, 0, 120 * SECOND, None).unwrap();
        book.active.as_mut().unwrap().peers[0].window.sent = u64::MAX - 1;
        let final_packet = book.send(id, 0).unwrap();
        assert_eq!(
            &bytes(&fields::<1>(&final_packet).unwrap()[0]).unwrap()[..8],
            &[0xff; 8]
        );
        assert!(book.send(id, 0).is_err());
        assert!(book.send(id, SECOND).is_err());
        let channel = &book.active.as_ref().unwrap().peers[0];
        assert_eq!(channel.window.sent, u64::MAX);
        assert!(channel.keys.send.key.iter().all(|x| *x == 0));
    }

    #[test]
    fn candidate_floor_matrix_before_check_and_under_activation_lock() {
        let id = [5; 32];
        let mut book = Ledger::default();
        let mut ready = Prepared::for_audio_test([1; 32], vec![[2; 32]], id);
        let scope = ready.scope;
        book.prepare(id, scope, 120 * SECOND);
        book.set(id, 2, 0).unwrap();
        ready.verified.as_mut().unwrap().rows[0].mask = 2;
        book.activate(id, ready, 0, 120 * SECOND, None).unwrap();
        let next = [6; 32];
        for recovery in [false, true] {
            if recovery {
                book.retire();
            }
            for (rev, mask, valid, fresh) in [
                (1, 0, true, false),
                (2, 1, true, true),
                (2, 0, false, false),
                (3, 0, true, true),
            ] {
                let mut ready = Prepared::for_audio_test([1; 32], vec![[2; 32]], next);
                let snap = ready.verified.as_mut().unwrap();
                snap.rows[0].mask = 2;
                snap.rows[1] = Row { rev, mask };
                book.prepare(next, scope, 120 * SECOND);
                book.current.as_mut().unwrap().rows[1].row = Row { rev: 2, mask: 1 };
                let check = book.merge(next, &ready, 0);
                assert_eq!(check.is_ok(), valid);
                if let Ok((current, deadlines)) = check {
                    assert_eq!(current.rows[1].row.rev, rev.max(2));
                    assert_eq!(deadlines[0] > 0, fresh);
                }
                assert_eq!(book.current.as_ref().unwrap().rows[1].row.rev, 2);
                book.discard();
            }
        }
        book.prepare(next, scope, 120 * SECOND);
        let mut ready = Prepared::for_audio_test([1; 32], vec![[2; 32]], next);
        let snap = ready.verified.as_mut().unwrap();
        snap.rows[0].mask = 2;
        snap.rows[1] = Row { rev: 3, mask: 0 };
        book.check(next, &ready, 0).unwrap();
        book.current.as_mut().unwrap().rows[1].row = Row { rev: 3, mask: 1 };
        assert!(book.check(next, &ready, 0).is_err());
        assert!(book.activate(next, ready, 0, 120 * SECOND, None).is_err());
        assert!(!book.live(next));
        book.current.as_mut().unwrap().issued = Row {
            rev: u64::MAX,
            mask: 2,
        };
        book.discard();
        book.prepare([7; 32], scope, 120 * SECOND);
        assert!(book.set([7; 32], 0, 0).is_err());
    }
}
