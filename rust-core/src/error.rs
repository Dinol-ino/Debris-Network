use thiserror::Error;

/// Errors returned by the Debris Network core protocol, crypto, and mesh router.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum DebrisError {
    #[error("packet too short: expected at least {expected} bytes, got {actual}")]
    PacketTooShort { expected: usize, actual: usize },

    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),

    #[error("unknown message type: {0}")]
    UnknownMessageType(u8),

    #[error("invalid ttl {0}: exceeds max ttl")]
    InvalidTtl(u8),

    #[error("payload exceeds max length of {max} bytes (got {actual})")]
    PayloadTooLarge { max: usize, actual: usize },

    #[error("payload cannot be empty")]
    EmptyPayload,

    #[error("packet length mismatch: expected {expected} bytes, got {actual}")]
    LengthMismatch { expected: usize, actual: usize },

    #[error("invalid utf-8 text payload")]
    InvalidUtf8,

    #[error("cryptographic signature verification failed")]
    InvalidSignature,

    #[error("unknown sender fingerprint (no verified PeerAnnounce received)")]
    UnknownSender,

    #[error("packet timestamp outside replay protection window")]
    StaleOrFutureTimestamp,

    #[error("encryption or decryption failed")]
    CryptoFailure,

    #[error("identity has been wiped")]
    IdentityWiped,
}
