use super::*;
use crate::identity::{Device, Site};
use std::collections::{BTreeMap, BTreeSet};

const PROFILE: &str = "chirp-room-security-v1";

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Identity {
    pub account: Id,
    pub device: Id,
    pub fingerprint: Hash,
}

impl From<&Device> for Identity {
    fn from(d: &Device) -> Self {
        Self {
            account: d.account,
            device: d.device,
            fingerprint: d.fingerprint,
        }
    }
}

pub(crate) type Roster = BTreeMap<Id, Identity>;

pub(crate) fn roster(v: &V) -> Result<Roster> {
    let mut result = Roster::new();
    let rows = v.as_array().ok_or(INVALID)?;
    if rows.is_empty() || rows.len() > room::MAX_ROOM_MEMBERS {
        return Err(INVALID);
    }
    for row in rows {
        let [e, a, d, f] = fields(row)?;
        let entry = id(e)?;
        if result
            .last_key_value()
            .is_some_and(|(last, _)| *last >= entry)
        {
            return Err(AUTH);
        }
        result.insert(
            entry,
            Identity {
                account: id(a)?,
                device: id(d)?,
                fingerprint: fixed(bytes(f)?)?,
            },
        );
    }
    let mut accounts = BTreeSet::new();
    let mut devices = BTreeSet::new();
    if !result
        .values()
        .all(|i| accounts.insert(i.account) && devices.insert(i.device))
    {
        return Err(AUTH);
    }
    Ok(result)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Kind {
    First,
    Add,
    Rotate(Id),
    Rebuild,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct Target {
    pub kind: Kind,
    pub revision: u64,
}

impl Target {
    pub fn parse(v: &V) -> Result<Self> {
        let [kind, base, r] = fields(v)?;
        let kind = match kind.as_text().ok_or(INVALID)? {
            "first" => Kind::First,
            "add" => Kind::Add,
            "rotate" => Kind::Rotate(id(base)?),
            "rebuild" => Kind::Rebuild,
            _ => return Err(AUTH),
        };
        let target = Self {
            kind,
            revision: num(r)?,
        };
        // Only a rotation carries a base. Every other kind must encode null.
        if target.revision == 0 || target.value() != *v {
            return Err(AUTH);
        }
        Ok(target)
    }

    pub fn value(self) -> V {
        let (kind, base) = match self.kind {
            Kind::First => ("first", V::Null),
            Kind::Add => ("add", V::Null),
            Kind::Rotate(id) => ("rotate", b(id)),
            Kind::Rebuild => ("rebuild", V::Null),
        };
        V::Array(vec![kind.into(), base, self.revision.into()])
    }

    pub fn validate(
        &self,
        roster: &Roster,
        previous: Option<&(u64, Roster)>,
        active: Option<Id>,
    ) -> Result<()> {
        // The coordinator initializes a new session at revision 1. A joining
        // endpoint cannot know the base round or the exact prior revision.
        let n = roster.len();
        let r = self.revision;
        let valid = match (self.kind, previous) {
            (Kind::First, None) => n == 1 && r == 2,
            (Kind::Add, None) => n >= 2 && r > n as u64,
            (Kind::Add, Some((old, members))) => {
                active.is_some()
                    && old.checked_add(1) == Some(r)
                    && n == members.len() + 1
                    && members.iter().all(|(e, i)| roster.get(e) == Some(i))
            }
            (Kind::Rotate(base), Some((old, members))) => {
                active == Some(base) && r == *old && roster == members
            }
            (Kind::Rebuild, Some((old, members))) => {
                active.is_none()
                    && ((r == *old && roster == members)
                        || (r > *old
                            && n < members.len()
                            && roster.iter().all(|(e, i)| members.get(e) == Some(i))))
            }
            _ => false,
        };
        if valid { Ok(()) } else { Err(AUTH) }
    }
}

pub(crate) struct Context {
    pub(super) site: V,
    pub binding: Hash,
    pub scope: Scope,
    pub(super) round: Id,
}
impl Context {
    pub fn new(
        site: &Site,
        room: &str,
        session: Id,
        round: Id,
        roster: &Roster,
        target: Target,
        me: Id,
    ) -> Result<Self> {
        let index = roster.keys().position(|e| *e == me).ok_or(AUTH)?;
        let s = V::Array(vec![
            PROFILE.into(),
            b(site.sid),
            site.origin.as_str().into(),
            room.into(),
            b(session),
        ]);
        let members = V::Array(
            roster
                .iter()
                .map(|(e, i)| V::Array(vec![b(e), b(i.account), b(i.device), b(i.fingerprint)]))
                .collect(),
        );
        let voice = roster
            .iter()
            .map(|(e, i)| (*e, (i.device, i.fingerprint)))
            .collect();
        let j = hash(&[&voice::join_bytes(site, room, session, round, &voice)]);
        let rh = hash(&[&array([
            "roster".into(),
            s.clone(),
            target.revision.into(),
            members.clone(),
        ])]);
        let binding = hash(&[&array([
            "round".into(),
            s.clone(),
            b(round),
            target.value(),
            members,
            b(j),
        ])]);
        Ok(Self {
            site: s,
            binding,
            round,
            scope: Scope {
                revision: target.revision,
                rh,
                me: index,
                count: roster.len(),
            },
        })
    }
    pub(super) fn direction(&self, confirmation: &Hash, phase: &str, a: &Id, z: &Id) -> V {
        V::Array(vec![
            self.site.clone(),
            b(self.binding),
            b(confirmation),
            b(self.round),
            phase.into(),
            b(a),
            b(z),
        ])
    }
}
