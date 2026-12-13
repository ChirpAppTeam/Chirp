//! v2 backup. The authenticated header fixes kind, site, salt and nonce.
//! Account backups authenticate root_seed || account_sync_key || account_id
//! together so a new device can issue its certificate entirely offline.
use super::{crypto::*, identity::Site, *};
use argon2::{Algorithm, Argon2, Block, Params, Version};
use zeroize::Zeroizing;

pub(super) const ACCOUNT_MATERIAL_LEN: usize = 96;

fn size(kind: &str) -> Result<usize> {
    match kind {
        "chirpkey" => Ok(ACCOUNT_MATERIAL_LEN),
        "chirproot" => Ok(32),
        _ => Err(INVALID),
    }
}
fn key(password: &[u8], salt: &[u8]) -> Result<Key> {
    if !(16..=1024).contains(&password.len()) || salt.len() != 16 {
        return Err(INVALID);
    }
    let params = Params::new(65536, 3, 4, Some(32)).map_err(|_| INVALID)?;
    let mut k = Zeroizing::new([0; 32]);
    // The crate's allocating convenience method frees its work area without
    // wiping it. Own the blocks so both success and error paths erase them.
    let mut blocks = Zeroizing::new(Vec::new());
    blocks
        .try_reserve_exact(params.block_count())
        .map_err(|_| "recovery memory unavailable")?;
    blocks.resize(params.block_count(), Block::new());
    Argon2::new(Algorithm::Argon2id, Version::V0x13, params)
        .hash_password_into_with_memory(password, salt, k.as_mut(), blocks.as_mut_slice())
        .map_err(|_| AUTH)?;
    Ok(k)
}
fn header(site: &Site, kind: &str, salt: &[u8], nonce: &[u8]) -> Vec<V> {
    vec![
        2.into(),
        kind.into(),
        b(site.sid),
        site.origin.as_str().into(),
        b(salt),
        b(nonce),
    ]
}
pub fn encrypt(site: &Site, kind: &str, password: &[u8], secret: &[u8]) -> Result<Vec<u8>> {
    let file = pack(site, kind, password, secret, random()?, random()?)?;
    let checked = Zeroizing::new(decrypt(site, kind, password, &file)?);
    check(&checked, secret)?;
    Ok(file)
}
pub(super) fn pack(
    site: &Site,
    kind: &str,
    password: &[u8],
    secret: &[u8],
    salt: [u8; 16],
    nonce: [u8; 12],
) -> Result<Vec<u8>> {
    if secret.len() != size(kind)? {
        return Err(INVALID);
    }
    let mut h = header(site, kind, &salt, &nonce);
    let ct = seal(
        key(password, &salt)?.as_ref(),
        nonce,
        &array(h.clone()),
        secret,
    )?;
    h.push(b(ct));
    Ok(array(h))
}
pub fn decrypt(site: &Site, kind: &str, password: &[u8], file: &[u8]) -> Result<Vec<u8>> {
    let v = decode(file)?;
    let [version, k, s, o, salt, nonce, c] = fields(&v)?;
    if num(version)? != 2
        || k.as_text() != Some(kind)
        || id(s)? != site.sid
        || o.as_text() != Some(&site.origin)
        || bytes(c)?.len() != size(kind)? + 16
    {
        return Err(INVALID);
    }
    let salt = bytes(salt)?;
    let nonce = fixed(bytes(nonce)?)?;
    let aad = array(header(site, kind, salt, &nonce));
    open(key(password, salt)?.as_ref(), nonce, &aad, bytes(c)?)
}
