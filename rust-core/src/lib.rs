pub mod crypto;
pub mod error;
pub mod jni_bridge;
pub mod packet;
pub mod router;

pub use crypto::{random_msg_id, NodeIdentity, PeerKeys};
pub use error::DebrisError;
pub use packet::{MessageType, Packet, MAX_PAYLOAD_BYTES};
pub use router::{IngestOutcome, MeshRouter, MAX_RELAY_QUEUE, PACKET_EXPIRY_SEC};

#[cfg(test)]
mod tests {
    use super::*;

    fn signed_announce(node: &NodeIdentity, now_sec: u64) -> Vec<u8> {
        let payload = node.build_peer_announce_payload().unwrap();
        let mut pkt = Packet::new(
            MessageType::PeerAnnounce,
            random_msg_id(),
            node.fingerprint(),
            now_sec,
            payload,
        )
        .unwrap();
        node.sign_packet(&mut pkt).unwrap();
        pkt.encode().unwrap()
    }

    #[test]
    fn packet_roundtrip_and_signature_survives_hop_relay() {
        let alice = NodeIdentity::generate();
        let alice_pub = alice.ed25519_public_bytes().unwrap();
        let now = 1_700_000_000;

        let mut bob_router = MeshRouter::new();
        // Alice announces her authenticated identity + bound X25519 key
        let announce = signed_announce(&alice, now);
        assert!(matches!(
            bob_router.ingest_raw(&announce, now + 1).unwrap(),
            IngestOutcome::Deliver { .. }
        ));
        assert_eq!(bob_router.peer_count(), 1);

        let mut pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            now + 2,
            b"hello mesh #debris".to_vec(),
        )
        .unwrap();
        alice.sign_packet(&mut pkt).unwrap();

        let raw = pkt.encode().unwrap();
        let outcome = bob_router.ingest_raw(&raw, now + 5).unwrap();

        match outcome {
            IngestOutcome::Deliver { packet, relayed } => {
                assert!(relayed);
                assert_eq!(packet.payload_as_utf8().unwrap(), "hello mesh #debris");
                NodeIdentity::verify_packet(&packet, &alice_pub).unwrap();
            }
            IngestOutcome::DropDuplicate => panic!("expected delivery"),
        }

        // Duplicate packet must be dropped
        assert_eq!(
            bob_router.ingest_raw(&raw, now + 6).unwrap(),
            IngestOutcome::DropDuplicate
        );

        // Relayed packet has ttl-1 and hop_count+1, and signature STILL verifies
        let batch = bob_router.drain_relay_batch(10, now + 7);
        assert_eq!(batch.len(), 2); // announce + text
        let relayed_pkt = Packet::decode(&batch[1]).unwrap();
        assert_eq!(relayed_pkt.ttl, pkt.ttl - 1);
        assert_eq!(relayed_pkt.hop_count, 1);
        NodeIdentity::verify_packet(&relayed_pkt, &alice_pub).unwrap();
    }

    #[test]
    fn unsigned_or_forged_packets_are_rejected_by_router() {
        let alice = NodeIdentity::generate();
        let mallory = NodeIdentity::generate();
        let now = 1_700_000_000;

        let mut bob_router = MeshRouter::new();
        bob_router
            .ingest_raw(&signed_announce(&alice, now), now)
            .unwrap();

        // Unknown sender rejected
        let mut unknown_pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            mallory.fingerprint(),
            now,
            b"spoof".to_vec(),
        )
        .unwrap();
        mallory.sign_packet(&mut unknown_pkt).unwrap();
        assert_eq!(
            bob_router
                .ingest_raw(&unknown_pkt.encode().unwrap(), now)
                .unwrap_err(),
            DebrisError::UnknownSender
        );

        // Known sender fingerprint with bad signature rejected
        let forged_pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            now,
            b"forged".to_vec(),
        )
        .unwrap();
        assert_eq!(
            bob_router
                .ingest_raw(&forged_pkt.encode().unwrap(), now)
                .unwrap_err(),
            DebrisError::InvalidSignature
        );
    }

    #[test]
    fn replay_timestamp_window_rejects_stale_and_future_packets() {
        let alice = NodeIdentity::generate();
        let now = 1_700_000_000;
        let mut router = MeshRouter::new();
        router
            .ingest_raw(&signed_announce(&alice, now), now)
            .unwrap();

        let mut stale = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            now - PACKET_EXPIRY_SEC - 10,
            b"old".to_vec(),
        )
        .unwrap();
        alice.sign_packet(&mut stale).unwrap();
        assert_eq!(
            router
                .ingest_raw(&stale.encode().unwrap(), now)
                .unwrap_err(),
            DebrisError::StaleOrFutureTimestamp
        );

        let mut future = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            now + 600,
            b"future".to_vec(),
        )
        .unwrap();
        alice.sign_packet(&mut future).unwrap();
        assert_eq!(
            router
                .ingest_raw(&future.encode().unwrap(), now)
                .unwrap_err(),
            DebrisError::StaleOrFutureTimestamp
        );
    }

    #[test]
    fn dm_hkdf_chacha20_with_aad_and_x25519_binding() {
        let mut alice = NodeIdentity::generate();
        let bob = NodeIdentity::generate();

        // Verify X25519 binding signature
        let bind_sig = alice.sign_x25519_binding().unwrap();
        NodeIdentity::verify_x25519_binding(
            &alice.ed25519_public_bytes().unwrap(),
            &alice.x25519_public_bytes().unwrap(),
            &bind_sig,
        )
        .unwrap();

        // Tampered X25519 key fails binding check
        let mut fake_x = alice.x25519_public_bytes().unwrap();
        fake_x[0] ^= 0xFF;
        assert_eq!(
            NodeIdentity::verify_x25519_binding(
                &alice.ed25519_public_bytes().unwrap(),
                &fake_x,
                &bind_sig
            )
            .unwrap_err(),
            DebrisError::InvalidSignature
        );

        let msg_id = random_msg_id();
        let aad = Packet::dm_aad(
            1,
            MessageType::DirectEncrypted,
            &msg_id,
            &alice.fingerprint(),
            1_700_000_000,
        );
        let secret = b"meet at sector 4";
        let ct = alice
            .encrypt_dm(
                &bob.x25519_public_bytes().unwrap(),
                &bob.fingerprint(),
                &msg_id,
                &aad,
                secret,
            )
            .unwrap();
        assert_ne!(ct, secret);

        // Wrong AAD must fail decryption
        let mut bad_aad = aad.clone();
        bad_aad[0] ^= 0x01;
        assert_eq!(
            bob.decrypt_dm(
                &alice.x25519_public_bytes().unwrap(),
                &alice.fingerprint(),
                &msg_id,
                &bad_aad,
                &ct
            )
            .unwrap_err(),
            DebrisError::CryptoFailure
        );

        let pt = bob
            .decrypt_dm(
                &alice.x25519_public_bytes().unwrap(),
                &alice.fingerprint(),
                &msg_id,
                &aad,
                &ct,
            )
            .unwrap();
        assert_eq!(pt, secret);

        alice.panic_wipe();
        assert_eq!(
            alice.x25519_public_bytes().unwrap_err(),
            DebrisError::IdentityWiped
        );
    }

    #[test]
    fn relay_queue_bounds_and_expiration() {
        let alice = NodeIdentity::generate();
        let now = 1_700_000_000;
        let mut router = MeshRouter::new();
        router
            .ingest_raw(&signed_announce(&alice, now), now)
            .unwrap();

        for i in 0..(MAX_RELAY_QUEUE + 10) {
            let mut pkt = Packet::new(
                MessageType::BroadcastText,
                random_msg_id(),
                alice.fingerprint(),
                now,
                format!("msg-{i}").into_bytes(),
            )
            .unwrap();
            alice.sign_packet(&mut pkt).unwrap();
            router.ingest_raw(&pkt.encode().unwrap(), now).unwrap();
        }
        assert_eq!(router.queued_count(), MAX_RELAY_QUEUE);

        // After PACKET_EXPIRY_SEC + 1, all queued packets are purged on drain
        let drained = router.drain_relay_batch(10, now + PACKET_EXPIRY_SEC + 1);
        assert!(drained.is_empty());
        assert_eq!(router.queued_count(), 0);
    }

    #[test]
    fn payload_over_256_bytes_is_rejected() {
        let alice = NodeIdentity::generate();
        let oversized = vec![b'a'; MAX_PAYLOAD_BYTES + 1];
        let err = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            1_700_000_000,
            oversized,
        )
        .unwrap_err();
        assert_eq!(
            err,
            DebrisError::PayloadTooLarge {
                max: MAX_PAYLOAD_BYTES,
                actual: MAX_PAYLOAD_BYTES + 1
            }
        );
    }

    #[test]
    fn ttl_zero_delivers_locally_without_relaying() {
        let alice = NodeIdentity::generate();
        let now = 1_700_000_000;
        let mut router = MeshRouter::new();
        router
            .ingest_raw(&signed_announce(&alice, now), now)
            .unwrap();
        // Drain announce first
        router.drain_relay_batch(10, now);

        let mut pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            alice.fingerprint(),
            now,
            b"final hop".to_vec(),
        )
        .unwrap();
        pkt.ttl = 0;
        alice.sign_packet(&mut pkt).unwrap();

        let outcome = router.ingest_raw(&pkt.encode().unwrap(), now).unwrap();
        assert!(matches!(
            outcome,
            IngestOutcome::Deliver { relayed: false, .. }
        ));
        assert_eq!(router.queued_count(), 0);
    }

    #[test]
    fn identity_seed_persistence_and_per_peer_store_and_forward() {
        let alice = NodeIdentity::generate();
        let seeds = alice.export_seeds().unwrap();
        let mut ed = [0u8; 32];
        let mut x = [0u8; 32];
        ed.copy_from_slice(&seeds[..32]);
        x.copy_from_slice(&seeds[32..64]);
        let restored = NodeIdentity::from_seeds(ed, x);
        assert_eq!(alice.fingerprint(), restored.fingerprint());
        assert_eq!(
            alice.ed25519_public_bytes().unwrap(),
            restored.ed25519_public_bytes().unwrap()
        );

        let now = 1_700_000_000;
        let mut router = MeshRouter::new();
        let mut pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            restored.fingerprint(),
            now,
            b"data mule packet".to_vec(),
        )
        .unwrap();
        restored.sign_packet(&mut pkt).unwrap();
        router.enqueue_outbound(&pkt, now).unwrap();

        // Peer B receives it once, not twice
        assert_eq!(router.packets_for_peer("AA:BB:CC:01", 8, now + 5).len(), 1);
        assert_eq!(router.packets_for_peer("AA:BB:CC:01", 8, now + 6).len(), 0);

        // Peer C walks into range later and ALSO receives it
        assert_eq!(router.packets_for_peer("AA:BB:CC:02", 8, now + 60).len(), 1);
    }

    #[test]
    fn peer_announce_carries_authenticated_nickname() {
        let mitchell = NodeIdentity::generate();
        let now = 1_700_000_000;
        let payload = mitchell.build_peer_announce_with_nick("Mitchell").unwrap();
        let mut pkt = Packet::new(
            MessageType::PeerAnnounce,
            random_msg_id(),
            mitchell.fingerprint(),
            now,
            payload,
        )
        .unwrap();
        mitchell.sign_packet(&mut pkt).unwrap();

        let mut reevan_router = MeshRouter::new();
        reevan_router
            .ingest_raw(&pkt.encode().unwrap(), now)
            .unwrap();
        let keys = reevan_router
            .get_peer_keys(&mitchell.fingerprint())
            .unwrap();
        assert_eq!(keys.nickname, "Mitchell");
    }

    #[test]
    fn group_encrypted_member_decrypts_and_non_member_fails() {
        let (gid, gkey) = crypto::derive_group_credentials("rescue", "delta-99").unwrap();
        let (_, wrong_key) = crypto::derive_group_credentials("rescue", "wrong-pass").unwrap();
        let msg_id = random_msg_id();
        let fp = [1u8; 8];
        let aad = Packet::dm_aad(1, MessageType::GroupEncrypted, &msg_id, &fp, 1_700_000_000);
        let payload =
            crypto::encrypt_group(&gid, &gkey, &msg_id, &aad, b"evac at north gate").unwrap();
        assert!(payload.len() <= MAX_PAYLOAD_BYTES);

        let pt = crypto::decrypt_group(&gid, &gkey, &msg_id, &aad, &payload).unwrap();
        assert_eq!(pt, b"evac at north gate");

        assert_eq!(
            crypto::decrypt_group(&gid, &wrong_key, &msg_id, &aad, &payload).unwrap_err(),
            DebrisError::CryptoFailure
        );
    }
}
