use super::*;
use aes_gcm::{
    Aes256Gcm, Nonce,
    aead::{Aead, KeyInit, Payload},
};
use hmac::{Hmac, Mac};
use ml_dsa::{Keypair, MlDsa87, Signer, SigningKey, Verifier, VerifyingKey};
use ml_kem::{
    Decapsulate, KeyExport,
    ml_kem_1024::{DecapsulationKey, EncapsulationKey},
};
use sha2::{Digest, Sha384};
use subtle::ConstantTimeEq;
use zeroize::{Zeroize, Zeroizing};

pub type Key = Zeroizing<Id>;
pub fn random<const N: usize>() -> Result<[u8; N]> {
    let mut x = [0; N];
    getrandom::fill(&mut x).map_err(|_| "random source unavailable")?;
    Ok(x)
}
pub fn hash(parts: &[&[u8]]) -> Hash {
    let mut h = Sha384::new();
    for p in parts {
        h.update(p);
    }
    h.finalize().into()
}
pub fn check(a: &[u8], b: &[u8]) -> Result<()> {
    if bool::from(a.ct_eq(b)) {
        Ok(())
    } else {
        Err(AUTH)
    }
}
pub fn mac(key: &[u8], parts: &[&[u8]]) -> Hash {
    let mut h = <Hmac<Sha384> as KeyInit>::new_from_slice(key).expect("HMAC accepts all key sizes");
    for p in parts {
        h.update(p)
    }
    h.finalize().into_bytes().into()
}
pub fn derive<const N: usize>(salt: &[u8], ikm: &[u8], info: &[u8]) -> Zeroizing<[u8; N]> {
    let mut out = Zeroizing::new([0; N]);
    hkdf::Hkdf::<Sha384>::new(Some(salt), ikm)
        .expand(info, out.as_mut())
        .expect("fixed short HKDF output");
    out
}
pub fn seal(key: &[u8], nonce: [u8; 12], aad: &[u8], msg: &[u8]) -> Result<Vec<u8>> {
    Aes256Gcm::new_from_slice(key)
        .map_err(|_| INVALID)?
        .encrypt(&Nonce::from(nonce), Payload { msg, aad })
        .map_err(|_| AUTH)
}
pub fn open(key: &[u8], nonce: [u8; 12], aad: &[u8], msg: &[u8]) -> Result<Vec<u8>> {
    Aes256Gcm::new_from_slice(key)
        .map_err(|_| INVALID)?
        .decrypt(&Nonce::from(nonce), Payload { msg, aad })
        .map_err(|_| AUTH)
}
fn signing(seed: &[u8]) -> Result<SigningKey<MlDsa87>> {
    Ok(SigningKey::from_seed(seed.try_into().map_err(|_| INVALID)?))
}
pub fn verifying(pk: &[u8]) -> Result<VerifyingKey<MlDsa87>> {
    Ok(VerifyingKey::decode(pk.try_into().map_err(|_| INVALID)?))
}
pub fn public(seed: &[u8]) -> Result<Vec<u8>> {
    Ok(signing(seed)?.verifying_key().encode().to_vec())
}
pub fn sign(seed: &[u8], msg: &[u8]) -> Result<Vec<u8>> {
    Ok(signing(seed)?
        .try_sign(msg)
        .map_err(|_| AUTH)?
        .encode()
        .to_vec())
}
pub fn verify(pk: &[u8], msg: &[u8], sig: &[u8]) -> Result<()> {
    verifying(pk)?
        .verify(msg, &sig.try_into().map_err(|_| AUTH)?)
        .map_err(|_| AUTH)
}
fn dk(seed: &[u8]) -> Result<DecapsulationKey> {
    Ok(DecapsulationKey::from_seed(
        seed.try_into().map_err(|_| INVALID)?,
    ))
}
pub fn kem_public(seed: &[u8]) -> Result<Vec<u8>> {
    Ok(dk(seed)?.encapsulation_key().to_bytes().to_vec())
}
pub fn ek(pk: &[u8]) -> Result<EncapsulationKey> {
    EncapsulationKey::new(pk.try_into().map_err(|_| INVALID)?).map_err(|_| INVALID)
}
pub fn encapsulate(pk: &[u8]) -> Result<(Vec<u8>, Key)> {
    let coins = Zeroizing::new(random::<32>()?);
    let (ct, mut k) = ek(pk)?.encapsulate_deterministic((&*coins).into());
    let key = Zeroizing::new(k.into());
    k.zeroize();
    Ok((ct.to_vec(), key))
}
pub fn decapsulate(seed: &[u8], ct: &[u8]) -> Result<Key> {
    let mut k = dk(seed)?.decapsulate(ct.try_into().map_err(|_| INVALID)?);
    let key = Zeroizing::new(k.into());
    k.zeroize();
    Ok(key)
}
