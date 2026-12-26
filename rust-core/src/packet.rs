use crate::error::DebrisError;

pub const PROTOCOL_VERSION: u8 = 0x01;
pub const MAX_PAYLOAD_BYTES: usize = 256;
pub const DEFAULT_TTL: u8 = 15;
pub const MAX_TTL: u8 = 30;

/// Fixed binary header size before variable payload:
/// version(1) + type(1) + flags(1) + ttl(1) + hop_count(1) + msg_id(16) + sender_fp(8) + timestamp(8) + payload_len(2) = 39 bytes
pub const HEADER_SIZE: usize = 39;
pub const SIGNATURE_SIZE: usize = 64;
pub const MIN_PACKET_SIZE: usize = HEADER_SIZE + 1 + SIGNATURE_SIZE;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MessageType {
    BroadcastText = 0x01,
    DirectEncrypted = 0x02,
    PeerAnnounce = 0x03,
    Ack = 0x04,
    GroupEncrypted = 0x05,
}

impl TryFrom<u8> for MessageType {
    type Error = DebrisError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0x01 => Ok(Self::BroadcastText),
            0x02 => Ok(Self::DirectEncrypted),
            0x03 => Ok(Self::PeerAnnounce),
            0x04 => Ok(Self::Ack),
            0x05 => Ok(Self::GroupEncrypted),
            other => Err(DebrisError::UnknownMessageType(other)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Packet {
    pub version: u8,
    pub msg_type: MessageType,
    pub flags: u8,
    pub ttl: u8,
    pub hop_count: u8,
    pub msg_id: [u8; 16],
    pub sender_fp: [u8; 8],
    pub timestamp_sec: u64,
    pub payload: Vec<u8>,
    pub signature: [u8; SIGNATURE_SIZE],
}

impl Packet {
    /// Creates an unsigned packet with validated payload bounds.
    pub fn new(
        msg_type: MessageType,
        msg_id: [u8; 16],
        sender_fp: [u8; 8],
        timestamp_sec: u64,
        payload: Vec<u8>,
    ) -> Result<Self, DebrisError> {
        if payload.is_empty() {
            return Err(DebrisError::EmptyPayload);
        }
        if payload.len() > MAX_PAYLOAD_BYTES {
            return Err(DebrisError::PayloadTooLarge {
                max: MAX_PAYLOAD_BYTES,
                actual: payload.len(),
            });
        }
        Ok(Self {
            version: PROTOCOL_VERSION,
            msg_type,
            flags: 0,
            ttl: DEFAULT_TTL,
            hop_count: 0,
            msg_id,
            sender_fp,
            timestamp_sec,
            payload,
            signature: [0u8; SIGNATURE_SIZE],
        })
    }

    /// Canonical bytes covered by the sender's Ed25519 signature and AEAD AAD.
    /// Excludes mutable routing fields (`ttl`, `hop_count`) so intermediate relays
    /// can decrement TTL and increment hop_count without breaking end-to-end signatures.
    pub fn signing_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(37 + self.payload.len());
        out.push(self.version);
        out.push(self.msg_type as u8);
        out.push(self.flags);
        out.extend_from_slice(&self.msg_id);
        out.extend_from_slice(&self.sender_fp);
        out.extend_from_slice(&self.timestamp_sec.to_be_bytes());
        out.extend_from_slice(&(self.payload.len() as u16).to_be_bytes());
        out.extend_from_slice(&self.payload);
        out
    }

    /// Canonical AEAD Associated Authenticated Data binding immutable header metadata.
    pub fn dm_aad(
        version: u8,
        msg_type: MessageType,
        msg_id: &[u8; 16],
        sender_fp: &[u8; 8],
        timestamp_sec: u64,
    ) -> Vec<u8> {
        let mut aad = Vec::with_capacity(34);
        aad.push(version);
        aad.push(msg_type as u8);
        aad.extend_from_slice(msg_id);
        aad.extend_from_slice(sender_fp);
        aad.extend_from_slice(&timestamp_sec.to_be_bytes());
        aad
    }

    /// Serializes the packet into compact big-endian binary format for BLE transport.
    pub fn encode(&self) -> Result<Vec<u8>, DebrisError> {
        if self.payload.is_empty() {
            return Err(DebrisError::EmptyPayload);
        }
        if self.payload.len() > MAX_PAYLOAD_BYTES {
            return Err(DebrisError::PayloadTooLarge {
                max: MAX_PAYLOAD_BYTES,
                actual: self.payload.len(),
            });
        }
        if self.ttl > MAX_TTL {
            return Err(DebrisError::InvalidTtl(self.ttl));
        }
        let total = HEADER_SIZE + self.payload.len() + SIGNATURE_SIZE;
        let mut buf = Vec::with_capacity(total);
        buf.push(self.version);
        buf.push(self.msg_type as u8);
        buf.push(self.flags);
        buf.push(self.ttl);
        buf.push(self.hop_count);
        buf.extend_from_slice(&self.msg_id);
        buf.extend_from_slice(&self.sender_fp);
        buf.extend_from_slice(&self.timestamp_sec.to_be_bytes());
        buf.extend_from_slice(&(self.payload.len() as u16).to_be_bytes());
        buf.extend_from_slice(&self.payload);
        buf.extend_from_slice(&self.signature);
        Ok(buf)
    }

    /// Deserializes and validates a binary packet from BLE transport.
    pub fn decode(bytes: &[u8]) -> Result<Self, DebrisError> {
        if bytes.len() < MIN_PACKET_SIZE {
            return Err(DebrisError::PacketTooShort {
                expected: MIN_PACKET_SIZE,
                actual: bytes.len(),
            });
        }
        let version = bytes[0];
        if version != PROTOCOL_VERSION {
            return Err(DebrisError::UnsupportedVersion(version));
        }
        let msg_type = MessageType::try_from(bytes[1])?;
        let flags = bytes[2];
        let ttl = bytes[3];
        if ttl > MAX_TTL {
            return Err(DebrisError::InvalidTtl(ttl));
        }
        let hop_count = bytes[4];

        let mut msg_id = [0u8; 16];
        msg_id.copy_from_slice(&bytes[5..21]);

        let mut sender_fp = [0u8; 8];
        sender_fp.copy_from_slice(&bytes[21..29]);

        let mut ts_bytes = [0u8; 8];
        ts_bytes.copy_from_slice(&bytes[29..37]);
        let timestamp_sec = u64::from_be_bytes(ts_bytes);

        let payload_len = u16::from_be_bytes([bytes[37], bytes[38]]) as usize;
        if payload_len == 0 {
            return Err(DebrisError::EmptyPayload);
        }
        if payload_len > MAX_PAYLOAD_BYTES {
            return Err(DebrisError::PayloadTooLarge {
                max: MAX_PAYLOAD_BYTES,
                actual: payload_len,
            });
        }

        let expected_total = HEADER_SIZE + payload_len + SIGNATURE_SIZE;
        if bytes.len() != expected_total {
            return Err(DebrisError::LengthMismatch {
                expected: expected_total,
                actual: bytes.len(),
            });
        }

        let payload = bytes[HEADER_SIZE..HEADER_SIZE + payload_len].to_vec();
        let mut signature = [0u8; SIGNATURE_SIZE];
        signature.copy_from_slice(&bytes[HEADER_SIZE + payload_len..]);

        Ok(Self {
            version,
            msg_type,
            flags,
            ttl,
            hop_count,
            msg_id,
            sender_fp,
            timestamp_sec,
            payload,
            signature,
        })
    }

    pub fn payload_as_utf8(&self) -> Result<&str, DebrisError> {
        std::str::from_utf8(&self.payload).map_err(|_| DebrisError::InvalidUtf8)
    }
}
