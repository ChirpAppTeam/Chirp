use super::*;
use aes_gcm::{Nonce, Tag, aead::AeadInOut};
pub const MAX: usize = 4096;
pub const EXTRA: usize = 30;
pub fn aad(c: &Hash, s: &Id, toc: u8, tail: &[u8]) -> [u8; 115] {
    let mut a = [0; 115];
    a[..20].copy_from_slice(b"chirp-voice-frame-v1");
    a[20..68].copy_from_slice(c);
    a[68..100].copy_from_slice(s);
    a[100] = toc;
    a[101..].copy_from_slice(tail);
    a
}
pub fn seal(
    k: &Secret,
    c: &Hash,
    s: &Id,
    i: u32,
    iv: [u8; 12],
    p: &[u8],
    wire: &mut [u8],
) -> Result<()> {
    let n = u16::try_from(i).map_err(|_| STATE)?;
    let (body, rest) = wire.split_at_mut(p.len());
    let (tag, tail) = rest.split_at_mut(16);
    tail[..2].copy_from_slice(&n.to_be_bytes());
    tail[2..].copy_from_slice(&iv);
    body.copy_from_slice(p);
    let g = k
        .cipher()
        .encrypt_inout_detached(
            &Nonce::from(iv),
            &aad(c, s, p[0], tail),
            (&mut body[1..]).into(),
        )
        .map_err(|_| AUTH)?;
    tag.copy_from_slice(&g);
    Ok(())
}
pub fn open(k: &Secret, c: &Hash, s: &Id, wire: &[u8], p: &mut [u8]) -> Result<()> {
    let (body, rest) = wire.split_at(p.len());
    let (tag, tail) = rest.split_at(16);
    let iv = fixed::<12>(&tail[2..])?;
    p.copy_from_slice(body);
    k.cipher()
        .decrypt_inout_detached(
            &Nonce::from(iv),
            &aad(c, s, body[0], tail),
            (&mut p[1..]).into(),
            &Tag::from(fixed::<16>(tag)?),
        )
        .map_err(|_| AUTH)
}
