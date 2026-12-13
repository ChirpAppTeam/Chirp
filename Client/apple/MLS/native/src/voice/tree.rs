use super::*;

// Keys never move with metadata. Allocate the empty tree first, then fill its
// slots in place. A vacant slot is always zero. At most one future subtree of
// each height exists in the canonical decomposition of [next, END).
#[derive(Default)]
struct Slot {
    base: Option<u32>,
    key: Secret,
    until: u64,
}
impl Slot {
    fn clear(&mut self) {
        if self.base.take().is_some() {
            self.key.zeroize();
        }
        self.until = 0;
    }
    fn put(&mut self, base: u32, k: &[u8], until: u64) {
        self.key.write(k);
        self.base = Some(base);
        self.until = until;
    }
}

pub(super) struct Tree {
    pub c: Hash,
    pub s: Id,
    pub next: u32,
    future: [Slot; 17],
    late: [Slot; 32],
    // Only siblings of the single trial path. On success the left siblings
    // feed the late window and right siblings become the new frontier.
    siblings: [Slot; 16],
    leaf: Slot,
    height: usize,
}
#[cfg(test)]
thread_local! { static SPLITS: std::cell::Cell<u64> = const { std::cell::Cell::new(0) }; }
fn split(c: &Hash, s: &Id, key: &[u8], h: usize, base: u32, out: &mut Zeroizing<[u8; 64]>) {
    #[cfg(test)]
    SPLITS.set(SPLITS.get() + 1);
    hkdf::Hkdf::<sha2::Sha384>::new(Some(c), key)
        .expand_multi_info(
            &[
                b"chirp-voice-split-v1",
                s,
                &[16 - h as u8],
                &base.to_be_bytes(),
            ],
            out.as_mut(),
        )
        .expect("64-byte HKDF");
}
impl Tree {
    pub fn new(c: Hash, s: Id, export: &[u8]) -> Box<Self> {
        let mut t = Box::new(Self {
            c,
            s,
            next: 0,
            future: Default::default(),
            late: Default::default(),
            siblings: Default::default(),
            leaf: Slot::default(),
            height: 0,
        });
        t.future[16]
            .key
            .derive(&c, export, &[b"chirp-voice-init-v1", &s]);
        t.future[16].base = Some(0);
        t
    }
    pub fn expire(&mut self, now: u64) -> u64 {
        let mut next = u64::MAX;
        for slot in &mut self.late {
            if slot.base.is_some() {
                if now >= slot.until {
                    slot.clear()
                } else {
                    next = next.min(slot.until)
                }
            }
        }
        next
    }
    pub fn cancel(&mut self) {
        self.leaf.clear();
        for slot in &mut self.siblings[..self.height] {
            slot.clear()
        }
        self.height = 0;
    }
    pub fn admissible(&self, i: u32, now: u64) -> bool {
        let k = &self.late[i as usize % 32];
        i < END && (i >= self.next || (k.base == Some(i) && now < k.until))
    }
    pub fn trial(&mut self, i: u32, now: u64) -> Option<&Secret> {
        self.cancel();
        if !self.admissible(i, now) {
            return None;
        }
        if i < self.next {
            return Some(&self.late[i as usize % 32].key);
        }
        let (h, node) = self
            .future
            .iter()
            .enumerate()
            .find(|(h, k)| k.base == Some((i >> h) << h))?;
        self.height = h;
        let mut base = node.base?;
        self.leaf.put(base, node.key.bytes(), 0);
        for depth in (1..=h).rev() {
            let mut children = Zeroizing::new([0; 64]);
            split(
                &self.c,
                &self.s,
                self.leaf.key.bytes(),
                depth,
                base,
                &mut children,
            );
            let half = 1 << (depth - 1);
            let (l, r) = children.split_at(32);
            let sibling = &mut self.siblings[depth - 1];
            if i < base + half {
                sibling.put(base + half, r, 0);
                self.leaf.put(base, l, 0);
            } else {
                sibling.put(base, l, 0);
                base += half;
                self.leaf.put(base, r, 0);
            }
        }
        Some(&self.leaf.key)
    }
    // Called under the same direction lock as trial, after the final checks.
    pub fn commit(&mut self, i: u32, now: u64, receive: bool, include_target: bool) {
        if i < self.next {
            self.late[i as usize % 32].clear();
            return;
        }
        assert_eq!(self.leaf.base, Some(i));
        let floor = (i + u32::from(include_target)).saturating_sub(32);
        let until = now.saturating_add(500 * MS);
        if receive {
            for k in &mut self.late {
                if k.base.is_some_and(|n| n < floor) || k.until <= now {
                    k.clear()
                }
            }
        }
        for h in 0..=self.height {
            let old = &mut self.future[h];
            if receive
                && h < self.height
                && let Some(b) = old.base
            {
                cache(
                    &self.c,
                    &self.s,
                    &mut self.late,
                    floor,
                    until,
                    b,
                    h,
                    old.key.bytes(),
                );
            }
            old.clear();
            if h < self.height {
                let k = &self.siblings[h];
                let b = k.base.expect("trial sibling");
                if b > i {
                    old.put(b, k.key.bytes(), 0)
                } else if receive {
                    cache(
                        &self.c,
                        &self.s,
                        &mut self.late,
                        floor,
                        until,
                        b,
                        h,
                        k.key.bytes(),
                    )
                }
            }
        }
        if include_target {
            self.late[i as usize % 32].put(i, self.leaf.key.bytes(), until)
        }
        self.next = i + 1;
        self.cancel();
    }
    pub fn progress(&mut self, f: u32, now: u64) -> bool {
        if f <= self.next || f > END {
            return false;
        }
        self.trial(f - 1, now).expect("future leaf");
        self.commit(f - 1, now, true, true);
        true
    }
    pub fn allocate(&mut self, key: &mut Secret) -> Option<u32> {
        let i = self.next;
        key.write(self.trial(i, 0)?.bytes());
        self.commit(i, 0, false, false);
        Some(i)
    }
    #[cfg(test)]
    pub fn root(&self) -> &[u8] {
        self.future[16].key.bytes()
    }
    #[cfg(test)]
    pub fn inspect(&self) -> Vec<(u32, u64)> {
        let mut cursor = self.next;
        for (h, k) in self.future.iter().enumerate() {
            if let Some(b) = k.base {
                assert_eq!(b, cursor);
                assert_eq!(b % (1 << h), 0);
                cursor += 1 << h
            } else {
                assert!(k.key.bytes() == [0; 32])
            }
        }
        assert_eq!(cursor, END);
        for k in self.siblings.iter().chain([&self.leaf]) {
            assert!(k.base.is_none());
            assert!(k.key.bytes() == [0; 32])
        }
        let mut out = vec![];
        for k in &self.late {
            if let Some(n) = k.base {
                assert!(n < self.next);
                out.push((n, k.until))
            } else {
                assert!(k.key.bytes() == [0; 32])
            }
        }
        out.sort();
        out
    }
}
// Depth is bounded by 16. Discard entire prefixes without expanding them.
#[allow(clippy::too_many_arguments)]
fn cache(
    c: &Hash,
    s: &Id,
    late: &mut [Slot; 32],
    floor: u32,
    until: u64,
    b: u32,
    h: usize,
    key: &[u8],
) {
    if b + (1 << h) <= floor {
        return;
    }
    if h == 0 {
        late[b as usize % 32].put(b, key, until);
        return;
    }
    let mut k = Zeroizing::new([0; 64]);
    split(c, s, key, h, b, &mut k);
    cache(c, s, late, floor, until, b, h - 1, &k[..32]);
    cache(
        c,
        s,
        late,
        floor,
        until,
        b + (1 << (h - 1)),
        h - 1,
        &k[32..],
    );
}

#[test]
fn maximum_jump_shares_the_trial_path() {
    // Enumerate the distinct parents needed for a target and its 32
    // predecessors, independently of the production traversal.
    let cost = |i: u32| {
        (1..=16)
            .map(|k| (i >> k) - (i.saturating_sub(32) >> k) + 1)
            .sum::<u32>()
    };
    assert_eq!((0..END).map(cost).max(), Some(57));
    let mut t = Tree::new([1; 48], [2; 32], &[3; 32]);
    SPLITS.set(0);
    assert!(t.trial(32799, 0).is_some());
    assert_eq!(SPLITS.get(), 16);
    t.commit(32799, 0, true, false);
    assert_eq!(SPLITS.get(), 57);
    assert_eq!(t.inspect().len(), 32);
    t.expire(500 * MS);
    assert!(t.inspect().is_empty());
}
