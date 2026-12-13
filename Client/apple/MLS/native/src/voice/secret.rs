use aes_gcm::{Aes256Gcm, KeyInit};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

// Fill fixed slots in place. Keep the inner Zeroizing private so its Clone
// and Debug implementations are unavailable to callers.
#[derive(Default)]
pub(super) struct Secret(Zeroizing<[u8; 32]>);

impl Secret {
    pub fn bytes(&self) -> &[u8] {
        self.0.as_ref()
    }

    pub fn cipher(&self) -> Aes256Gcm {
        Aes256Gcm::new((&*self.0).into())
    }

    pub fn write(&mut self, bytes: &[u8]) {
        self.0.copy_from_slice(bytes);
    }

    pub fn derive(&mut self, salt: &[u8], input: &[u8], info: &[&[u8]]) {
        hkdf::Hkdf::<sha2::Sha384>::new(Some(salt), input)
            .expand_multi_info(info, self.0.as_mut())
            .expect("32-byte HKDF");
    }

    #[cfg(test)]
    pub fn synthetic(bytes: &[u8]) -> Self {
        let mut key = Self::default();
        key.write(bytes);
        key
    }
}

impl Zeroize for Secret {
    fn zeroize(&mut self) {
        self.0.zeroize();
    }
}

// The inner Zeroizing wipes the slot on every drop, including unwinding.
impl ZeroizeOnDrop for Secret {}
