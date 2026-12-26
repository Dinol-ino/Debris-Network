use std::collections::{HashMap, HashSet, VecDeque};

use crate::crypto::{NodeIdentity, PeerKeys, MAX_NICKNAME_BYTES, PEER_ANNOUNCE_LEN};
use crate::error::DebrisError;
use crate::packet::{MessageType, Packet};

pub const MAX_SEEN_IDS: usize = 8192;
pub const MAX_RELAY_QUEUE: usize = 512;
pub const MAX_KNOWN_PEERS: usize = 1024;
pub const MAX_PEER_SYNC_TRACKED: usize = 64;
pub const PACKET_EXPIRY_SEC: u64 = 14400;
pub const MAX_FUTURE_SKEW_SEC: u64 = 300;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum IngestOutcome {
    /// Authenticated, non-duplicate packet delivered locally; `relayed` indicates relay queue push.
    Deliver { packet: Packet, relayed: bool },
    /// Packet was already seen (dedup cache hit) and dropped to prevent broadcast storms.
    DropDuplicate,
}

#[derive(Debug, Clone)]
struct QueuedPacket {
    msg_id: [u8; 16],
    encoded: Vec<u8>,
    enqueued_at_sec: u64,
}

/// Bounded deduplication + signature verification + replay window + store-and-forward router.
pub struct MeshRouter {
    seen_order: VecDeque<[u8; 16]>,
    seen_set: HashSet<[u8; 16]>,
    relay_queue: VecDeque<QueuedPacket>,
    known_peers: HashMap<[u8; 8], PeerKeys>,
    peer_order: VecDeque<[u8; 8]>,
    sent_to_peer: HashMap<String, HashSet<[u8; 16]>>,
}

impl Default for MeshRouter {
    fn default() -> Self {
        Self::new()
    }
}

impl MeshRouter {
    pub fn new() -> Self {
        Self {
            seen_order: VecDeque::with_capacity(MAX_SEEN_IDS),
            seen_set: HashSet::with_capacity(MAX_SEEN_IDS),
            relay_queue: VecDeque::with_capacity(MAX_RELAY_QUEUE),
            known_peers: HashMap::new(),
            peer_order: VecDeque::new(),
            sent_to_peer: HashMap::new(),
        }
    }

    pub fn seen_count(&self) -> usize {
        self.seen_set.len()
    }

    pub fn queued_count(&self) -> usize {
        self.relay_queue.len()
    }

    pub fn peer_count(&self) -> usize {
        self.known_peers.len()
    }

    pub fn get_peer_keys(&self, fp: &[u8; 8]) -> Option<PeerKeys> {
        self.known_peers.get(fp).cloned()
    }

    /// Finds a peer by full 16-char hex fingerprint or 4+ char prefix.
    pub fn find_peer_by_hex(&self, hex_prefix: &str) -> Option<([u8; 8], PeerKeys)> {
        let needle = hex_prefix.to_ascii_lowercase();
        if needle.len() < 4 {
            return None;
        }
        for (fp, keys) in &self.known_peers {
            let fp_hex: String = fp.iter().map(|b| format!("{b:02x}")).collect();
            if fp_hex.starts_with(&needle) {
                return Some((*fp, keys.clone()));
            }
        }
        None
    }

    /// Returns all known peers as `(fingerprint_hex, nickname)` pairs.
    pub fn list_peers(&self) -> Vec<(String, String)> {
        self.known_peers
            .iter()
            .map(|(fp, keys)| {
                let hex: String = fp.iter().map(|b| format!("{b:02x}")).collect();
                (hex, keys.nickname.clone())
            })
            .collect()
    }

    pub fn register_peer(&mut self, fp: [u8; 8], keys: PeerKeys) {
        if !self.known_peers.contains_key(&fp) {
            if self.peer_order.len() >= MAX_KNOWN_PEERS {
                if let Some(oldest) = self.peer_order.pop_front() {
                    self.known_peers.remove(&oldest);
                }
            }
            self.peer_order.push_back(fp);
        }
        self.known_peers.insert(fp, keys);
    }

    /// Marks a locally originated packet ID as seen and queues its encoded bytes for store-and-forward.
    pub fn enqueue_outbound(&mut self, packet: &Packet, now_sec: u64) -> Result<(), DebrisError> {
        self.record_seen(packet.msg_id);
        let encoded = packet.encode()?;
        self.push_queue(packet.msg_id, encoded, now_sec);
        Ok(())
    }

    /// Processes an incoming raw BLE packet:
    /// 1. Decodes & validates bounds.
    /// 2. Enforces replay timestamp window `[now_sec - PACKET_EXPIRY_SEC, now_sec + MAX_FUTURE_SKEW_SEC]`.
    /// 3. Drops duplicates using the bounded 4096-entry cache.
    /// 4. Authenticates Ed25519 signature (self-authenticating for PeerAnnounce; PeerDirectory lookup otherwise).
    /// 5. If `ttl > 0`, decrements `ttl`, increments `hop_count`, and queues for store-and-forward relay.
    pub fn ingest_raw(&mut self, raw: &[u8], now_sec: u64) -> Result<IngestOutcome, DebrisError> {
        let packet = Packet::decode(raw)?;

        if packet.timestamp_sec.saturating_add(PACKET_EXPIRY_SEC) < now_sec
            || packet.timestamp_sec > now_sec.saturating_add(MAX_FUTURE_SKEW_SEC)
        {
            return Err(DebrisError::StaleOrFutureTimestamp);
        }

        if self.seen_set.contains(&packet.msg_id) {
            return Ok(IngestOutcome::DropDuplicate);
        }

        match packet.msg_type {
            MessageType::PeerAnnounce => {
                if packet.payload.len() < PEER_ANNOUNCE_LEN {
                    return Err(DebrisError::InvalidSignature);
                }
                let mut ed_pub = [0u8; 32];
                let mut x_pub = [0u8; 32];
                let mut bind_sig = [0u8; 64];
                ed_pub.copy_from_slice(&packet.payload[..32]);
                x_pub.copy_from_slice(&packet.payload[32..64]);
                bind_sig.copy_from_slice(&packet.payload[64..128]);

                let nickname = if packet.payload.len() > PEER_ANNOUNCE_LEN {
                    let nick_len = packet.payload[PEER_ANNOUNCE_LEN] as usize;
                    if nick_len > MAX_NICKNAME_BYTES
                        || packet.payload.len() != PEER_ANNOUNCE_LEN + 1 + nick_len
                    {
                        return Err(DebrisError::InvalidSignature);
                    }
                    String::from_utf8(packet.payload[PEER_ANNOUNCE_LEN + 1..].to_vec())
                        .map_err(|_| DebrisError::InvalidUtf8)?
                } else {
                    String::new()
                };

                NodeIdentity::verify_packet(&packet, &ed_pub)?;
                NodeIdentity::verify_x25519_binding(&ed_pub, &x_pub, &bind_sig)?;
                self.register_peer(
                    packet.sender_fp,
                    PeerKeys {
                        ed25519_pub: ed_pub,
                        x25519_pub: x_pub,
                        nickname,
                    },
                );
            }
            _ => {
                let peer = self
                    .known_peers
                    .get(&packet.sender_fp)
                    .ok_or(DebrisError::UnknownSender)?;
                NodeIdentity::verify_packet(&packet, &peer.ed25519_pub)?;
            }
        }

        self.record_seen(packet.msg_id);

        let mut relayed = false;
        if packet.ttl > 0 {
            let mut forward = packet.clone();
            forward.ttl -= 1;
            forward.hop_count = forward.hop_count.saturating_add(1);
            if let Ok(encoded) = forward.encode() {
                self.push_queue(packet.msg_id, encoded, now_sec);
                relayed = true;
            }
        }

        Ok(IngestOutcome::Deliver { packet, relayed })
    }

    /// Store-and-forward sync for a specific peer address: returns up to `max_batch`
    /// non-expired packets not yet sent to `peer_addr`, while keeping them in the cache
    /// for other peers that may arrive later.
    pub fn packets_for_peer(
        &mut self,
        peer_addr: &str,
        max_batch: usize,
        now_sec: u64,
    ) -> Vec<Vec<u8>> {
        self.purge_expired(now_sec);
        if self.sent_to_peer.len() >= MAX_PEER_SYNC_TRACKED
            && !self.sent_to_peer.contains_key(peer_addr)
        {
            if let Some(first_key) = self.sent_to_peer.keys().next().cloned() {
                self.sent_to_peer.remove(&first_key);
            }
        }
        let sent_set = self.sent_to_peer.entry(peer_addr.to_string()).or_default();
        let mut out = Vec::new();
        for item in &self.relay_queue {
            if out.len() >= max_batch {
                break;
            }
            if sent_set.insert(item.msg_id) {
                out.push(item.encoded.clone());
            }
        }
        out
    }

    /// Drains up to `max_batch` non-expired packets for BLE transmission.
    pub fn drain_relay_batch(&mut self, max_batch: usize, now_sec: u64) -> Vec<Vec<u8>> {
        self.purge_expired(now_sec);
        let count = max_batch.min(self.relay_queue.len());
        let mut batch = Vec::with_capacity(count);
        for _ in 0..count {
            if let Some(item) = self.relay_queue.pop_front() {
                batch.push(item.encoded);
            }
        }
        batch
    }

    /// Clears all cached packet IDs, peer keys, sync tracking, and queued messages (Panic Wipe).
    pub fn clear(&mut self) {
        self.seen_order.clear();
        self.seen_set.clear();
        self.relay_queue.clear();
        self.known_peers.clear();
        self.peer_order.clear();
        self.sent_to_peer.clear();
    }

    fn record_seen(&mut self, id: [u8; 16]) {
        if self.seen_set.insert(id) {
            if self.seen_order.len() >= MAX_SEEN_IDS {
                if let Some(oldest) = self.seen_order.pop_front() {
                    self.seen_set.remove(&oldest);
                }
            }
            self.seen_order.push_back(id);
        }
    }

    fn push_queue(&mut self, msg_id: [u8; 16], encoded: Vec<u8>, now_sec: u64) {
        if self.relay_queue.len() >= MAX_RELAY_QUEUE {
            self.relay_queue.pop_front();
        }
        self.relay_queue.push_back(QueuedPacket {
            msg_id,
            encoded,
            enqueued_at_sec: now_sec,
        });
    }

    fn purge_expired(&mut self, now_sec: u64) {
        self.relay_queue
            .retain(|q| now_sec.saturating_sub(q.enqueued_at_sec) <= PACKET_EXPIRY_SEC);
    }
}
