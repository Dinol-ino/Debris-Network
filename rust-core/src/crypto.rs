use chacha20poly1305::{
    aead::{Aead, KeyInit, Payload},
    ChaCha20Poly1305, Nonce,
};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use rand_core::{OsRng, RngCore};
use sha2::{Digest, Sha256};
use x25519_dalek::{PublicKey as X25519PublicKey, StaticSecret as X25519Secret};
use zeroize::Zeroize;

use crate::error::DebrisError;
use crate::packet::Packet;

const X25519_BIND_DOMAIN: &[u8] = b"debris-x25519-bind-v1";
const DM_HKDF_INFO: &[u8] = b"debris-network-dm-v2";
const GROUP_ID_DOMAIN: &[u8] = b"debris-group-id-v1";
const GROUP_HKDF_INFO: &[u8] = b"debris-group-key-v1";
pub const PEER_ANNOUNCE_LEN: usize = 32 + 32 + 64;
pub const MAX_NICKNAME_BYTES: usize = 24;
pub const GROUP_ID_LEN: usize = 4;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PeerKeys {
    pub ed25519_pub: [u8; 32],
    pub x25519_pub: [u8; 32],
    pub nickname: String,
}

/// Ephemeral or persisted node cryptographic identity.
/// Supports Ed25519 signing, authenticated X25519 ECDH key agreement, and Panic Wipe.
pub struct NodeIdentity {
    signing_key: Option<SigningKey>,
    x25519_secret: Option<X25519Secret>,
    fingerprint: [u8; 8],
}

impl NodeIdentity {
    /// Generates a fresh random cryptographic identity using OS CSPRNG.
    pub fn generate() -> Self {
        let mut ed_seed = [0u8; 32];
        OsRng.fill_bytes(&mut ed_seed);
        let mut x_seed = [0u8; 32];
        OsRng.fill_bytes(&mut x_seed);
        let identity = Self::from_seeds(ed_seed, x_seed);
        ed_seed.zeroize();
        x_seed.zeroize();
        identity
    }

    /// Restores a persisted identity from 32-byte Ed25519 and X25519 seeds.
    pub fn from_seeds(mut ed_seed: [u8; 32], mut x_seed: [u8; 32]) -> Self {
        let signing_key = SigningKey::from_bytes(&ed_seed);
        let x25519_secret = X25519Secret::from(x_seed);
        ed_seed.zeroize();
        x_seed.zeroize();
        let fingerprint = compute_fingerprint(signing_key.verifying_key().as_bytes());

        Self {
            signing_key: Some(signing_key),
            x25519_secret: Some(x25519_secret),
            fingerprint,
        }
    }

    /// Exports 64-byte `(ed_seed || x_seed)` for encrypted local persistence.
    pub fn export_seeds(&self) -> Result<[u8; 64], DebrisError> {
        let ed = self
            .signing_key
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let x = self
            .x25519_secret
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let mut out = [0u8; 64];
        out[..32].copy_from_slice(&ed.to_bytes());
        out[32..].copy_from_slice(&x.to_bytes());
        Ok(out)
    }

    pub fn fingerprint(&self) -> [u8; 8] {
        self.fingerprint
    }

    pub fn fingerprint_hex(&self) -> String {
        self.fingerprint
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect()
    }

    pub fn ed25519_public_bytes(&self) -> Result<[u8; 32], DebrisError> {
        let key = self
            .signing_key
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        Ok(key.verifying_key().to_bytes())
    }

    pub fn x25519_public_bytes(&self) -> Result<[u8; 32], DebrisError> {
        let sec = self
            .x25519_secret
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        Ok(X25519PublicKey::from(sec).to_bytes())
    }

    pub fn peer_keys(&self) -> Result<PeerKeys, DebrisError> {
        Ok(PeerKeys {
            ed25519_pub: self.ed25519_public_bytes()?,
            x25519_pub: self.x25519_public_bytes()?,
            nickname: String::new(),
        })
    }

    /// Signs `X25519_BIND_DOMAIN || x25519_pub` with Ed25519 to bind the X25519 key to this identity.
    pub fn sign_x25519_binding(&self) -> Result<[u8; 64], DebrisError> {
        let key = self
            .signing_key
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let x_pub = self.x25519_public_bytes()?;
        let mut msg = Vec::with_capacity(X25519_BIND_DOMAIN.len() + 32);
        msg.extend_from_slice(X25519_BIND_DOMAIN);
        msg.extend_from_slice(&x_pub);
        Ok(key.sign(&msg).to_bytes())
    }

    /// Builds the self-authenticating PeerAnnounce payload:
    /// `ed25519_pub(32) || x25519_pub(32) || ed25519_sig_over_x25519(64) || [nick_len(1) || nick_utf8]`.
    pub fn build_peer_announce_payload(&self) -> Result<Vec<u8>, DebrisError> {
        self.build_peer_announce_with_nick("")
    }

    pub fn build_peer_announce_with_nick(&self, nickname: &str) -> Result<Vec<u8>, DebrisError> {
        let ed_pub = self.ed25519_public_bytes()?;
        let x_pub = self.x25519_public_bytes()?;
        let bind_sig = self.sign_x25519_binding()?;
        let nick_bytes = clamp_utf8(nickname, MAX_NICKNAME_BYTES);
        let mut payload = Vec::with_capacity(PEER_ANNOUNCE_LEN + 1 + nick_bytes.len());
        payload.extend_from_slice(&ed_pub);
        payload.extend_from_slice(&x_pub);
        payload.extend_from_slice(&bind_sig);
        if !nick_bytes.is_empty() {
            payload.push(nick_bytes.len() as u8);
            payload.extend_from_slice(nick_bytes);
        }
        Ok(payload)
    }

    pub fn verify_x25519_binding(
        ed25519_pub: &[u8; 32],
        x25519_pub: &[u8; 32],
        binding_sig: &[u8; 64],
    ) -> Result<(), DebrisError> {
        let verifying_key =
            VerifyingKey::from_bytes(ed25519_pub).map_err(|_| DebrisError::InvalidSignature)?;
        let mut msg = Vec::with_capacity(X25519_BIND_DOMAIN.len() + 32);
        msg.extend_from_slice(X25519_BIND_DOMAIN);
        msg.extend_from_slice(x25519_pub);
        let sig = Signature::from_bytes(binding_sig);
        verifying_key
            .verify(&msg, &sig)
            .map_err(|_| DebrisError::InvalidSignature)
    }

    pub fn sign_packet(&self, packet: &mut Packet) -> Result<(), DebrisError> {
        let key = self
            .signing_key
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let msg = packet.signing_bytes();
        let sig: Signature = key.sign(&msg);
        packet.signature = sig.to_bytes();
        Ok(())
    }

    pub fn verify_packet(
        packet: &Packet,
        sender_ed25519_pub: &[u8; 32],
    ) -> Result<(), DebrisError> {
        let verifying_key = VerifyingKey::from_bytes(sender_ed25519_pub)
            .map_err(|_| DebrisError::InvalidSignature)?;
        let expected_fp = compute_fingerprint(sender_ed25519_pub);
        if expected_fp != packet.sender_fp {
            return Err(DebrisError::InvalidSignature);
        }
        let sig = Signature::from_bytes(&packet.signature);
        verifying_key
            .verify(&packet.signing_bytes(), &sig)
            .map_err(|_| DebrisError::InvalidSignature)
    }

    /// Encrypts a direct message payload using X25519 ECDH + HKDF-SHA256 + ChaCha20-Poly1305 AEAD
    /// with Associated Authenticated Data (`aad`) binding packet header metadata.
    pub fn encrypt_dm(
        &self,
        peer_x25519_pub: &[u8; 32],
        peer_fp: &[u8; 8],
        msg_id: &[u8; 16],
        aad: &[u8],
        plaintext: &[u8],
    ) -> Result<Vec<u8>, DebrisError> {
        let sec = self
            .x25519_secret
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let mut sym_key = derive_dm_key(sec, peer_x25519_pub, &self.fingerprint, peer_fp)?;
        let cipher =
            ChaCha20Poly1305::new_from_slice(&sym_key).map_err(|_| DebrisError::CryptoFailure)?;
        sym_key.zeroize();

        let nonce = Nonce::from_slice(&msg_id[..12]);
        cipher
            .encrypt(
                nonce,
                Payload {
                    msg: plaintext,
                    aad,
                },
            )
            .map_err(|_| DebrisError::CryptoFailure)
    }

    /// Decrypts a direct message payload from `peer_x25519_pub` with AAD verification.
    pub fn decrypt_dm(
        &self,
        peer_x25519_pub: &[u8; 32],
        peer_fp: &[u8; 8],
        msg_id: &[u8; 16],
        aad: &[u8],
        ciphertext: &[u8],
    ) -> Result<Vec<u8>, DebrisError> {
        let sec = self
            .x25519_secret
            .as_ref()
            .ok_or(DebrisError::IdentityWiped)?;
        let mut sym_key = derive_dm_key(sec, peer_x25519_pub, peer_fp, &self.fingerprint)?;
        let cipher =
            ChaCha20Poly1305::new_from_slice(&sym_key).map_err(|_| DebrisError::CryptoFailure)?;
        sym_key.zeroize();

        let nonce = Nonce::from_slice(&msg_id[..12]);
        cipher
            .decrypt(
                nonce,
                Payload {
                    msg: ciphertext,
                    aad,
                },
            )
            .map_err(|_| DebrisError::CryptoFailure)
    }

    /// Panic Wipe: immediately zeroes and drops private key material from memory.
    pub fn panic_wipe(&mut self) {
        self.signing_key = None;
        self.x25519_secret = None;
        self.fingerprint.zeroize();
    }
}

pub fn compute_fingerprint(ed25519_pub: &[u8; 32]) -> [u8; 8] {
    let digest = Sha256::digest(ed25519_pub);
    let mut fp = [0u8; 8];
    fp.copy_from_slice(&digest[..8]);
    fp
}

pub fn random_msg_id() -> [u8; 16] {
    let mut id = [0u8; 16];
    OsRng.fill_bytes(&mut id);
    id
}

fn clamp_utf8(s: &str, max_bytes: usize) -> &[u8] {
    let bytes = s.trim().as_bytes();
    if bytes.len() <= max_bytes {
        return bytes;
    }
    let mut end = max_bytes;
    while end > 0 && !s.trim().is_char_boundary(end) {
        end -= 1;
    }
    &bytes[..end]
}

/// Derives `(group_id[4], group_key[32])` from a channel name and shared passphrase.
pub fn derive_group_credentials(
    channel: &str,
    passphrase: &str,
) -> Result<([u8; GROUP_ID_LEN], [u8; 32]), DebrisError> {
    let norm_chan = channel.trim().to_ascii_lowercase();
    if norm_chan.is_empty() || passphrase.is_empty() {
        return Err(DebrisError::CryptoFailure);
    }
    let mut id_hasher = Sha256::new();
    id_hasher.update(GROUP_ID_DOMAIN);
    id_hasher.update(norm_chan.as_bytes());
    id_hasher.update(b":");
    id_hasher.update(passphrase.as_bytes());
    let id_digest = id_hasher.finalize();
    let mut group_id = [0u8; GROUP_ID_LEN];
    group_id.copy_from_slice(&id_digest[..GROUP_ID_LEN]);

    let hk = Hkdf::<Sha256>::new(Some(norm_chan.as_bytes()), passphrase.as_bytes());
    let mut group_key = [0u8; 32];
    hk.expand(GROUP_HKDF_INFO, &mut group_key)
        .map_err(|_| DebrisError::CryptoFailure)?;
    Ok((group_id, group_key))
}

/// Encrypts a group payload: `group_id(4B) || ChaCha20-Poly1305(ct + 16B tag)`.
pub fn encrypt_group(
    group_id: &[u8; GROUP_ID_LEN],
    group_key: &[u8; 32],
    msg_id: &[u8; 16],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<Vec<u8>, DebrisError> {
    let cipher =
        ChaCha20Poly1305::new_from_slice(group_key).map_err(|_| DebrisError::CryptoFailure)?;
    let mut full_aad = Vec::with_capacity(aad.len() + GROUP_ID_LEN);
    full_aad.extend_from_slice(aad);
    full_aad.extend_from_slice(group_id);
    let nonce = Nonce::from_slice(&msg_id[..12]);
    let ct = cipher
        .encrypt(
            nonce,
            Payload {
                msg: plaintext,
                aad: &full_aad,
            },
        )
        .map_err(|_| DebrisError::CryptoFailure)?;
    let mut out = Vec::with_capacity(GROUP_ID_LEN + ct.len());
    out.extend_from_slice(group_id);
    out.extend_from_slice(&ct);
    Ok(out)
}

/// Decrypts a group payload when `payload[..4]` matches `group_id`.
pub fn decrypt_group(
    group_id: &[u8; GROUP_ID_LEN],
    group_key: &[u8; 32],
    msg_id: &[u8; 16],
    aad: &[u8],
    payload: &[u8],
) -> Result<Vec<u8>, DebrisError> {
    if payload.len() <= GROUP_ID_LEN || &payload[..GROUP_ID_LEN] != group_id {
        return Err(DebrisError::CryptoFailure);
    }
    let cipher =
        ChaCha20Poly1305::new_from_slice(group_key).map_err(|_| DebrisError::CryptoFailure)?;
    let mut full_aad = Vec::with_capacity(aad.len() + GROUP_ID_LEN);
    full_aad.extend_from_slice(aad);
    full_aad.extend_from_slice(group_id);
    let nonce = Nonce::from_slice(&msg_id[..12]);
    cipher
        .decrypt(
            nonce,
            Payload {
                msg: &payload[GROUP_ID_LEN..],
                aad: &full_aad,
            },
        )
        .map_err(|_| DebrisError::CryptoFailure)
}

/// Derives `(group_id[4], group_key[32])` from a channel name and shared passphrase.
pub fn derive_group_credentials(
    channel: &str,
    passphrase: &str,
) -> Result<([u8; GROUP_ID_LEN], [u8; 32]), DebrisError> {
    let norm_chan = channel.trim().to_ascii_lowercase();
    if norm_chan.is_empty() || passphrase.is_empty() {
        return Err(DebrisError::CryptoFailure);
    }
    let mut id_hasher = Sha256::new();
    id_hasher.update(GROUP_ID_DOMAIN);
    id_hasher.update(norm_chan.as_bytes());
    id_hasher.update(b":");
    id_hasher.update(passphrase.as_bytes());
    let id_digest = id_hasher.finalize();
    let mut group_id = [0u8; GROUP_ID_LEN];
    group_id.copy_from_slice(&id_digest[..GROUP_ID_LEN]);

    let hk = Hkdf::<Sha256>::new(Some(norm_chan.as_bytes()), passphrase.as_bytes());
    let mut group_key = [0u8; 32];
    hk.expand(GROUP_HKDF_INFO, &mut group_key)
        .map_err(|_| DebrisError::CryptoFailure)?;
    Ok((group_id, group_key))
}

/// Encrypts a group payload: `group_id(4B) || ChaCha20-Poly1305(ct + 16B tag)`.
pub fn encrypt_group(
    group_id: &[u8; GROUP_ID_LEN],
    group_key: &[u8; 32],
    msg_id: &[u8; 16],
    aad: &[u8],
    plaintext: &[u8],
) -> Result<Vec<u8>, DebrisError> {
    let cipher = ChaCha20Poly1305::new_from_slice(group_key).map_err(|_| DebrisError::CryptoFailure)?;
    let mut full_aad = Vec::with_capacity(aad.len() + GROUP_ID_LEN);
    full_aad.extend_from_slice(aad);
    full_aad.extend_from_slice(group_id);
    let nonce = Nonce::from_slice(&msg_id[..12]);
    let ct = cipher
        .encrypt(
            nonce,
            Payload {
                msg: plaintext,
                aad: &full_aad,
            },
        )
        .map_err(|_| DebrisError::CryptoFailure)?;
    let mut out = Vec::with_capacity(GROUP_ID_LEN + ct.len());
    out.extend_from_slice(group_id);
    out.extend_from_slice(&ct);
    Ok(out)
}

/// Decrypts a group payload when `payload[..4]` matches `group_id`.
pub fn decrypt_group(
    group_id: &[u8; GROUP_ID_LEN],
    group_key: &[u8; 32],
    msg_id: &[u8; 16],
    aad: &[u8],
    payload: &[u8],
) -> Result<Vec<u8>, DebrisError> {
    if payload.len() <= GROUP_ID_LEN || &payload[..GROUP_ID_LEN] != group_id {
        return Err(DebrisError::CryptoFailure);
    }
    let cipher = ChaCha20Poly1305::new_from_slice(group_key).map_err(|_| DebrisError::CryptoFailure)?;
    let mut full_aad = Vec::with_capacity(aad.len() + GROUP_ID_LEN);
    full_aad.extend_from_slice(aad);
    full_aad.extend_from_slice(group_id);
    let nonce = Nonce::from_slice(&msg_id[..12]);
    cipher
        .decrypt(
            nonce,
            Payload {
                msg: &payload[GROUP_ID_LEN..],
                aad: &full_aad,
            },
        )
        .map_err(|_| DebrisError::CryptoFailure)
}

fn derive_dm_key(
    our_secret: &X25519Secret,
    peer_pub: &[u8; 32],
    sender_fp: &[u8; 8],
    recipient_fp: &[u8; 8],
) -> Result<[u8; 32], DebrisError> {
    let shared = our_secret.diffie_hellman(&X25519PublicKey::from(*peer_pub));
    let mut shared_bytes = *shared.as_bytes();
    let mut salt = [0u8; 16];
    salt[..8].copy_from_slice(sender_fp);
    salt[8..].copy_from_slice(recipient_fp);

    let hk = Hkdf::<Sha256>::new(Some(&salt), &shared_bytes);
    shared_bytes.zeroize();

    let mut okm = [0u8; 32];
    hk.expand(DM_HKDF_INFO, &mut okm)
        .map_err(|_| DebrisError::CryptoFailure)?;
    Ok(okm)
}
