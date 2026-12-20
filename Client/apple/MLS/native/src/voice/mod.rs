//! All media state is admission-local and volatile. Public hosts get bindings, never keys.
use crate::{crypto::*, *};
use zeroize::{Zeroize, Zeroizing};
mod frame;
mod secret;
use secret::Secret;
mod progress;
mod tree;
pub(crate) use progress::status_key;
mod session;
pub(crate) use session::*;
#[cfg(test)]
mod tests;
const MS: u64 = 1_000_000;
const SECOND: u64 = 1000 * MS;
const END: u32 = 65536;
const PROFILE: &str = "chirp-voice-tree-v2";
pub(crate) type Roster = std::collections::BTreeMap<Id, (Id, Hash)>;
pub(crate) fn join_bytes(
    site: &identity::Site,
    room: &str,
    session: Id,
    round: Id,
    members: &Roster,
) -> Vec<u8> {
    array([
        PROFILE.into(),
        b(site.sid),
        site.origin.as_str().into(),
        room.into(),
        b(session),
        b(round),
        V::Array(
            members
                .iter()
                .map(|(e, (d, f))| V::Array(vec![b(e), b(d), b(f)]))
                .collect(),
        ),
    ])
}
mod ffi;
pub use ffi::*;
