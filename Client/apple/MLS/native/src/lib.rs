//! Chirp v6 in-memory cryptographic core. The caller owns transport and storage.
mod clock;
mod crypto;
mod ffi;
mod identity;
mod recovery;
mod reports;
mod room;
mod security;
mod tunnel;
mod voice;
pub use ffi::*;
pub use voice::*;
#[cfg(test)]
mod tests;

type Result<T> = std::result::Result<T, &'static str>;
type Id = [u8; 32];
type Hash = [u8; 48];
const MAX_OBJECT: usize = 256 * 1024;
const INVALID: &str = "invalid v6 encoding";
const AUTH: &str = "authentication failed";
const STATE: &str = "invalid protocol state";
fn now() -> Result<u64> {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|t| t.as_secs())
        .map_err(|_| "clock unavailable")
}

use ciborium::Value as V;
fn b(x: impl AsRef<[u8]>) -> V {
    V::Bytes(x.as_ref().to_vec())
}
fn bytes(x: &V) -> Result<&[u8]> {
    x.as_bytes().map(Vec::as_slice).ok_or(INVALID)
}
fn fixed<const N: usize>(x: &[u8]) -> Result<[u8; N]> {
    x.try_into().map_err(|_| INVALID)
}
fn id(x: &V) -> Result<Id> {
    fixed(bytes(x)?)
}
fn num(x: &V) -> Result<u64> {
    x.as_integer()
        .and_then(|n| n.try_into().ok())
        .ok_or(INVALID)
}
fn fields<const N: usize>(v: &V) -> Result<&[V; N]> {
    v.as_array()
        .ok_or(INVALID)?
        .as_slice()
        .try_into()
        .map_err(|_| INVALID)
}
fn encode(v: &V) -> Vec<u8> {
    let mut out = Vec::new();
    ciborium::into_writer(v, &mut out).expect("encoding a CBOR value into Vec");
    out
}
fn array(xs: impl Into<Vec<V>>) -> Vec<u8> {
    encode(&V::Array(xs.into()))
}

// The v6 wire subset uses positional arrays, integers, byte/text strings,
// and the two fixed COSE maps. No extension fields, floats or arbitrary tags.
fn decode(input: &[u8]) -> Result<V> {
    if input.len() > MAX_OBJECT {
        return Err(INVALID);
    }
    let mut rest = input;
    let v: V =
        ciborium::de::from_reader_with_recursion_limit(&mut rest, 16).map_err(|_| INVALID)?;
    if !rest.is_empty() || encode(&v) != input {
        return Err(INVALID);
    }
    Ok(v)
}
