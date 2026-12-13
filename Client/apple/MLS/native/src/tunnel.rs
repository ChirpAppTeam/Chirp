//! Socket-free TLS 1.3. Only the pinned root and its delegated online key
//! can authenticate this connection. No client signing key is loadable.
use super::{identity::Site, *};
use aes_gcm::{
    Aes256Gcm,
    aead::{AeadInOut, KeyInit},
};
use ml_dsa::pkcs8::EncodePublicKey;
use rustls::{
    CipherSuite, ClientConfig, ClientConnection, ConnectionTrafficSecrets, ContentType,
    DigitallySignedStruct, Error, NamedGroup, ProtocolVersion, SignatureScheme,
    SupportedCipherSuite, Tls13CipherSuite,
    client::{
        Resumption,
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    },
    crypto::{self as tls, cipher::*, hash, hmac},
    pki_types::*,
};
use sha2::{Digest, Sha384};
use std::{
    io::{Read, Write},
    sync::Arc,
};
use zeroize::Zeroizing;

type Tls<T> = std::result::Result<T, Error>;
const GROUP: NamedGroup = NamedGroup::MLKEM1024;
const SIG: SignatureScheme = SignatureScheme::ML_DSA_87;
const SUITE: CipherSuite = CipherSuite::TLS13_AES_256_GCM_SHA384;
pub const LABEL: &[u8] = b"EXPORTER-Chirp-v6-binding";
fn failed() -> Error {
    Error::General("v6 TLS authentication failed".into())
}

#[derive(Debug)]
struct Provider;
impl tls::SecureRandom for Provider {
    fn fill(&self, out: &mut [u8]) -> std::result::Result<(), tls::GetRandomFailed> {
        getrandom::fill(out).map_err(|_| tls::GetRandomFailed)
    }
}
impl tls::KeyProvider for Provider {
    fn load_private_key(
        &self,
        _: PrivateKeyDer<'static>,
    ) -> Tls<Arc<dyn rustls::sign::SigningKey>> {
        Err(failed())
    }
}
struct Exchange {
    seed: Zeroizing<[u8; 64]>,
    public: Vec<u8>,
}
impl tls::SupportedKxGroup for Provider {
    fn name(&self) -> NamedGroup {
        GROUP
    }
    fn start(&self) -> Tls<Box<dyn tls::ActiveKeyExchange>> {
        let seed = Zeroizing::new(crypto::random().map_err(|_| failed())?);
        let public = crypto::kem_public(seed.as_ref()).map_err(|_| failed())?;
        Ok(Box::new(Exchange { seed, public }))
    }
}
impl tls::ActiveKeyExchange for Exchange {
    fn group(&self) -> NamedGroup {
        GROUP
    }
    fn pub_key(&self) -> &[u8] {
        &self.public
    }
    fn complete(self: Box<Self>, ct: &[u8]) -> Tls<tls::SharedSecret> {
        let k = crypto::decapsulate(self.seed.as_ref(), ct).map_err(|_| failed())?;
        Ok(tls::SharedSecret::from(k.as_slice()))
    }
}
struct Transcript(Sha384);
impl hash::Hash for Provider {
    fn start(&self) -> Box<dyn hash::Context> {
        Box::new(Transcript(Sha384::new()))
    }
    fn hash(&self, x: &[u8]) -> hash::Output {
        hash::Output::new(&Sha384::digest(x))
    }
    fn output_len(&self) -> usize {
        48
    }
    fn algorithm(&self) -> hash::HashAlgorithm {
        hash::HashAlgorithm::SHA384
    }
}
impl hash::Context for Transcript {
    fn update(&mut self, x: &[u8]) {
        self.0.update(x)
    }
    fn fork(&self) -> Box<dyn hash::Context> {
        Box::new(Self(self.0.clone()))
    }
    fn fork_finish(&self) -> hash::Output {
        hash::Output::new(&self.0.clone().finalize())
    }
    fn finish(self: Box<Self>) -> hash::Output {
        hash::Output::new(&self.0.finalize())
    }
}
struct MacKey(Zeroizing<Vec<u8>>);
impl hmac::Hmac for Provider {
    fn with_key(&self, k: &[u8]) -> Box<dyn hmac::Key> {
        Box::new(MacKey(Zeroizing::new(k.to_vec())))
    }
    fn hash_output_len(&self) -> usize {
        48
    }
}
impl hmac::Key for MacKey {
    fn tag_len(&self) -> usize {
        48
    }
    fn sign_concat(&self, first: &[u8], middle: &[&[u8]], last: &[u8]) -> hmac::Tag {
        let mut parts = vec![first];
        parts.extend_from_slice(middle);
        parts.push(last);
        hmac::Tag::new(&crypto::mac(&self.0, &parts))
    }
}
struct Record(AeadKey, Iv);
impl Tls13AeadAlgorithm for Provider {
    fn key_len(&self) -> usize {
        32
    }
    fn encrypter(&self, k: AeadKey, iv: Iv) -> Box<dyn MessageEncrypter> {
        Box::new(Record(k, iv))
    }
    fn decrypter(&self, k: AeadKey, iv: Iv) -> Box<dyn MessageDecrypter> {
        Box::new(Record(k, iv))
    }
    fn extract_keys(
        &self,
        key: AeadKey,
        iv: Iv,
    ) -> std::result::Result<ConnectionTrafficSecrets, UnsupportedOperationError> {
        Ok(ConnectionTrafficSecrets::Aes256Gcm { key, iv })
    }
}
impl MessageEncrypter for Record {
    fn encrypted_payload_len(&self, n: usize) -> usize {
        n + 1 + 16
    }
    fn encrypt(&mut self, m: OutboundPlainMessage<'_>, seq: u64) -> Tls<OutboundOpaqueMessage> {
        let n = self.encrypted_payload_len(m.payload.len());
        let mut p = PrefixedPayload::with_capacity(n);
        p.extend_from_chunks(&m.payload);
        p.extend_from_slice(&m.typ.to_array());
        let cipher = Aes256Gcm::new_from_slice(self.0.as_ref()).map_err(|_| Error::EncryptError)?;
        let tag = cipher
            .encrypt_inout_detached(
                &Nonce::new(&self.1, seq).0.into(),
                &make_tls13_aad(n),
                p.as_mut().into(),
            )
            .map_err(|_| Error::EncryptError)?;
        p.extend_from_slice(&tag);
        Ok(OutboundOpaqueMessage::new(
            ContentType::ApplicationData,
            ProtocolVersion::TLSv1_2,
            p,
        ))
    }
}
impl MessageDecrypter for Record {
    fn decrypt<'a>(
        &mut self,
        mut m: InboundOpaqueMessage<'a>,
        seq: u64,
    ) -> Tls<InboundPlainMessage<'a>> {
        let aad = make_tls13_aad(m.payload.len());
        let n = m.payload.len().checked_sub(16).ok_or(Error::DecryptError)?;
        let (ct, tag) = m.payload.split_at_mut(n);
        let cipher = Aes256Gcm::new_from_slice(self.0.as_ref()).map_err(|_| Error::DecryptError)?;
        cipher
            .decrypt_inout_detached(
                &Nonce::new(&self.1, seq).0.into(),
                &aad,
                ct.into(),
                (&*tag).try_into().map_err(|_| Error::DecryptError)?,
            )
            .map_err(|_| Error::DecryptError)?;
        m.payload.truncate(n);
        m.into_tls13_unpadded_message()
    }
}
impl SignatureVerificationAlgorithm for Provider {
    fn public_key_alg_id(&self) -> AlgorithmIdentifier {
        alg_id::ML_DSA_87
    }
    fn signature_alg_id(&self) -> AlgorithmIdentifier {
        alg_id::ML_DSA_87
    }
    fn verify_signature(
        &self,
        pk: &[u8],
        msg: &[u8],
        sig: &[u8],
    ) -> std::result::Result<(), InvalidSignature> {
        crypto::verify(pk, msg, sig).map_err(|_| InvalidSignature)
    }
}
const ALGORITHMS: tls::WebPkiSupportedAlgorithms = tls::WebPkiSupportedAlgorithms {
    all: &[&Provider],
    mapping: &[(SIG, &[&Provider])],
};
static TLS13: Tls13CipherSuite = Tls13CipherSuite {
    common: tls::CipherSuiteCommon {
        suite: SUITE,
        hash_provider: &Provider,
        confidentiality_limit: 1 << 24,
    },
    hkdf_provider: &tls::tls13::HkdfUsingHmac(&Provider),
    aead_alg: &Provider,
    quic: None,
};
#[derive(Debug)]
struct Pinned {
    root: CertificateDer<'static>,
    online_spki: Vec<u8>,
    expires: u64,
}
impl ServerCertVerifier for Pinned {
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![SIG]
    }
    fn verify_server_cert(
        &self,
        leaf: &CertificateDer<'_>,
        chain: &[CertificateDer<'_>],
        name: &ServerName<'_>,
        _: &[u8],
        time: UnixTime,
    ) -> Tls<ServerCertVerified> {
        if time.as_secs() >= self.expires || !(chain.is_empty() || chain == [self.root.clone()]) {
            return Err(failed());
        }
        let anchor = webpki::anchor_from_trusted_cert(&self.root).map_err(|_| failed())?;
        let cert = webpki::EndEntityCert::try_from(leaf).map_err(|_| failed())?;
        if cert.subject_public_key_info().as_ref() != self.online_spki {
            return Err(failed());
        }
        cert.verify_for_usage(
            ALGORITHMS.all,
            &[anchor],
            &[],
            time,
            webpki::KeyUsage::server_auth(),
            None,
            None,
        )
        .map_err(|_| failed())?;
        cert.verify_is_valid_for_subject_name(name)
            .map_err(|_| failed())?;
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Tls<HandshakeSignatureValid> {
        Err(failed())
    }
    fn verify_tls13_signature(
        &self,
        msg: &[u8],
        cert: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Tls<HandshakeSignatureValid> {
        if sig.scheme != SIG {
            return Err(failed());
        }
        tls::verify_tls13_signature(msg, cert, sig, &ALGORITHMS)
    }
}
fn spki(key: &[u8]) -> Result<Vec<u8>> {
    Ok(crypto::verifying(key)?
        .to_public_key_der()
        .map_err(|_| INVALID)?
        .as_bytes()
        .to_vec())
}
pub struct Tunnel {
    conn: ClientConnection,
    site: Site,
    server: identity::ServerKey,
}
impl Tunnel {
    pub fn new(
        site: Site,
        pin: &[u8],
        root: &[u8],
        der: &[u8],
        delegation: &[u8],
        manifest: &[u8],
        floor: u64,
    ) -> Result<(Self, u64)> {
        let server = identity::server(&site, pin, root, delegation, manifest, floor, now()?)?;
        let generation = server.generation;
        let root_der = CertificateDer::from(der.to_vec());
        let ca = webpki::EndEntityCert::try_from(&root_der).map_err(|_| INVALID)?;
        if ca.subject_public_key_info().as_ref() != spki(root)? {
            return Err(AUTH);
        }
        let verifier = Pinned {
            root: root_der,
            online_spki: spki(&server.online)?,
            expires: server.expires,
        };
        let provider = tls::CryptoProvider {
            cipher_suites: vec![SupportedCipherSuite::Tls13(&TLS13)],
            kx_groups: vec![&Provider],
            signature_verification_algorithms: ALGORITHMS,
            secure_random: &Provider,
            key_provider: &Provider,
        };
        let mut cfg = ClientConfig::builder_with_provider(Arc::new(provider))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|_| INVALID)?
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(verifier))
            .with_no_client_auth();
        cfg.resumption = Resumption::disabled();
        cfg.enable_early_data = false;
        cfg.alpn_protocols = vec![b"h2".to_vec()];
        let name =
            ServerName::try_from(identity::host(&site.origin)?.to_owned()).map_err(|_| INVALID)?;
        let conn = ClientConnection::new(Arc::new(cfg), name).map_err(|_| AUTH)?;
        Ok((Self { conn, site, server }, generation))
    }
    pub fn verify_status(
        &self,
        wire: &[u8],
        account: Id,
        device: Id,
        root: &[u8],
        nonce: Id,
        floor: u64,
    ) -> Result<Vec<u8>> {
        self.ready()?;
        self.server.verify_status(
            &self.site,
            wire,
            (account, device, root, nonce),
            floor,
            now()?,
        )
    }
    pub fn feed(&mut self, mut wire: &[u8]) -> Result<Vec<u8>> {
        let mut out = Zeroizing::new(Vec::new());
        while !wire.is_empty() {
            if self.conn.read_tls(&mut wire).map_err(|_| AUTH)? == 0 {
                return Err(AUTH);
            }
            let state = self.conn.process_new_packets().map_err(|_| AUTH)?;
            if state.peer_has_closed() {
                return Err("TLS peer closed");
            }
            if state.plaintext_bytes_to_read() != 0 {
                self.ready()?;
                let offset = out.len();
                out.resize(offset + state.plaintext_bytes_to_read(), 0);
                self.conn
                    .reader()
                    .read_exact(&mut out[offset..])
                    .map_err(|_| AUTH)?;
            }
        }
        Ok(std::mem::take(&mut *out))
    }
    pub fn drain(&mut self) -> Result<Vec<u8>> {
        let mut out = vec![];
        while self.conn.wants_write() {
            if self.conn.write_tls(&mut out).map_err(|_| AUTH)? == 0 {
                return Err(STATE);
            }
        }
        Ok(out)
    }
    fn ready(&self) -> Result<()> {
        if self.conn.is_handshaking()
            || self.conn.alpn_protocol() != Some(b"h2")
            || self.conn.protocol_version() != Some(ProtocolVersion::TLSv1_3)
            || self.conn.negotiated_cipher_suite().map(|s| s.suite()) != Some(SUITE)
            || self.conn.negotiated_key_exchange_group().map(|g| g.name()) != Some(GROUP)
        {
            return Err(STATE);
        }
        Ok(())
    }
    pub fn send(&mut self, plain: &[u8]) -> Result<Vec<u8>> {
        self.ready()?;
        let mut out = self.drain()?;
        for chunk in plain.chunks(16384) {
            self.conn.writer().write_all(chunk).map_err(|_| AUTH)?;
            out.extend(self.drain()?);
        }
        Ok(out)
    }
    pub fn binding(&self) -> Result<Hash> {
        self.ready()?;
        self.conn
            .export_keying_material([0; 48], LABEL, Some(&self.site.context()))
            .map_err(|_| AUTH)
    }
    pub fn online_expiry(&self) -> Result<u64> {
        self.ready()?;
        Ok(self.server.expires)
    }
}
