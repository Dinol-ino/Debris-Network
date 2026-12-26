use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;
use zeroize::Zeroize;

use crate::crypto::{
    decrypt_group, derive_group_credentials, encrypt_group, random_msg_id, NodeIdentity, PeerKeys,
    GROUP_ID_LEN,
};
use crate::packet::{MessageType, Packet, PROTOCOL_VERSION};
use crate::router::{IngestOutcome, MeshRouter};

struct NodeState {
    identity: NodeIdentity,
    router: MeshRouter,
    nickname: String,
    groups: HashMap<[u8; GROUP_ID_LEN], (String, [u8; 32])>,
}

static STATE: OnceLock<Mutex<NodeState>> = OnceLock::new();

fn with_state<F, R>(f: F) -> R
where
    F: FnOnce(&mut NodeState) -> R,
{
    let lock = STATE.get_or_init(|| {
        Mutex::new(NodeState {
            identity: NodeIdentity::generate(),
            router: MeshRouter::new(),
            nickname: String::new(),
            groups: HashMap::new(),
        })
    });
    let mut guard = lock.lock().expect("debris state mutex poisoned");
    f(&mut guard)
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_initOrLoadIdentity<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    seed_bytes: JByteArray<'local>,
) -> jstring {
    let maybe_seeds = if seed_bytes.is_null() {
        None
    } else {
        env.convert_byte_array(&seed_bytes).ok()
    };

    let fp_hex = with_state(|s| {
        s.identity = match maybe_seeds {
            Some(ref b) if b.len() == 64 => {
                let mut ed = [0u8; 32];
                let mut x = [0u8; 32];
                ed.copy_from_slice(&b[..32]);
                x.copy_from_slice(&b[32..64]);
                NodeIdentity::from_seeds(ed, x)
            }
            _ => NodeIdentity::generate(),
        };
        s.router.clear();
        s.identity.fingerprint_hex()
    });

    env.new_string(fp_hex)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_exportIdentitySeeds<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jbyteArray {
    let seeds = with_state(|s| s.identity.export_seeds().ok());
    match seeds {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_setNickname<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    nick: JString<'local>,
) {
    if let Ok(s) = env.get_string(&nick) {
        let name: String = s.into();
        with_state(|st| {
            st.nickname = name.replace(['|', '\n', '\r'], "").trim().to_string();
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_listPeers<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jstring {
    let joined = with_state(|s| {
        s.router
            .list_peers()
            .into_iter()
            .map(|(fp, nick)| format!("{fp}|{nick}"))
            .collect::<Vec<_>>()
            .join("\n")
    });
    env.new_string(joined)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_buildPeerAnnounce<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let bytes = with_state(|s| {
        let payload = s.identity.build_peer_announce_with_nick(&s.nickname).ok()?;
        let mut pkt = Packet::new(
            MessageType::PeerAnnounce,
            random_msg_id(),
            s.identity.fingerprint(),
            now_sec.max(0) as u64,
            payload,
        )
        .ok()?;
        s.identity.sign_packet(&mut pkt).ok()?;
        let encoded = pkt.encode().ok()?;
        s.router
            .enqueue_outbound(&pkt, now_sec.max(0) as u64)
            .ok()?;
        Some(encoded)
    });
    match bytes {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_createBroadcastText<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    text: JString<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let input: String = match env.get_string(&text) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let bytes = with_state(|s| {
        let mut pkt = Packet::new(
            MessageType::BroadcastText,
            random_msg_id(),
            s.identity.fingerprint(),
            now_sec.max(0) as u64,
            input.into_bytes(),
        )
        .ok()?;
        s.identity.sign_packet(&mut pkt).ok()?;
        let encoded = pkt.encode().ok()?;
        s.router
            .enqueue_outbound(&pkt, now_sec.max(0) as u64)
            .ok()?;
        Some(encoded)
    });
    match bytes {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_createDirectEncrypted<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    peer_fp_hex: JString<'local>,
    text: JString<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let target_hex: String = match env.get_string(&peer_fp_hex) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let input: String = match env.get_string(&text) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };

    let bytes = with_state(|s| {
        let (peer_fp, peer_keys) = s.router.find_peer_by_hex(&target_hex)?;
        let msg_id = random_msg_id();
        let ts = now_sec.max(0) as u64;
        let aad = Packet::dm_aad(
            PROTOCOL_VERSION,
            MessageType::DirectEncrypted,
            &msg_id,
            &s.identity.fingerprint(),
            ts,
        );
        let ct = s
            .identity
            .encrypt_dm(
                &peer_keys.x25519_pub,
                &peer_fp,
                &msg_id,
                &aad,
                input.as_bytes(),
            )
            .ok()?;
        let mut pkt = Packet::new(
            MessageType::DirectEncrypted,
            msg_id,
            s.identity.fingerprint(),
            ts,
            ct,
        )
        .ok()?;
        s.identity.sign_packet(&mut pkt).ok()?;
        let encoded = pkt.encode().ok()?;
        s.router.enqueue_outbound(&pkt, ts).ok()?;
        Some(encoded)
    });

    match bytes {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Ingests raw packet bytes, verifies Ed25519 signature + replay window + dedup,
/// and returns:
/// - `"OK|<senderHex>|<hops>|<timestampSec>|<utf8Text>"` for BroadcastText
/// - `"DM|<senderHex>|<hops>|<timestampSec>|<utf8Plaintext>"` for DirectEncrypted addressed to us
/// - `"PEER|<senderHex>"` for PeerAnnounce
/// - `"DROP"` for duplicates, or `"ERR|<reason>"` on failure.
#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_ingestPacket<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    raw: JByteArray<'local>,
    now_sec: jlong,
) -> jstring {
    let bytes = match env.convert_byte_array(&raw) {
        Ok(b) => b,
        Err(_) => return std::ptr::null_mut(),
    };

    let result = with_state(
        |s| match s.router.ingest_raw(&bytes, now_sec.max(0) as u64) {
            Ok(IngestOutcome::DropDuplicate) => "DROP".to_string(),
            Ok(IngestOutcome::Deliver { packet, .. }) => {
                let sender_hex: String = packet
                    .sender_fp
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect();
                match packet.msg_type {
                    MessageType::PeerAnnounce => {
                        let nick = s
                            .router
                            .get_peer_keys(&packet.sender_fp)
                            .map(|k| k.nickname)
                            .unwrap_or_default();
                        format!("PEER|{sender_hex}|{nick}")
                    }
                    MessageType::BroadcastText => {
                        let txt = packet.payload_as_utf8().unwrap_or("");
                        format!(
                            "OK|{sender_hex}|{}|{}|{txt}",
                            packet.hop_count, packet.timestamp_sec
                        )
                    }
                    MessageType::DirectEncrypted => {
                        if let Some(peer) = s.router.get_peer_keys(&packet.sender_fp) {
                            let aad = Packet::dm_aad(
                                packet.version,
                                packet.msg_type,
                                &packet.msg_id,
                                &packet.sender_fp,
                                packet.timestamp_sec,
                            );
                            if let Ok(pt) = s.identity.decrypt_dm(
                                &peer.x25519_pub,
                                &packet.sender_fp,
                                &packet.msg_id,
                                &aad,
                                &packet.payload,
                            ) {
                                let txt = String::from_utf8_lossy(&pt);
                                return format!(
                                    "DM|{sender_hex}|{}|{}|{txt}",
                                    packet.hop_count, packet.timestamp_sec
                                );
                            }
                        }
                        format!("RELAY_DM|{sender_hex}")
                    }
                    MessageType::GroupEncrypted => {
                        if packet.payload.len() > GROUP_ID_LEN {
                            let mut gid = [0u8; GROUP_ID_LEN];
                            gid.copy_from_slice(&packet.payload[..GROUP_ID_LEN]);
                            if let Some((ch_name, gkey)) = s.groups.get(&gid) {
                                let aad = Packet::dm_aad(
                                    packet.version,
                                    packet.msg_type,
                                    &packet.msg_id,
                                    &packet.sender_fp,
                                    packet.timestamp_sec,
                                );
                                if let Ok(pt) =
                                    decrypt_group(&gid, gkey, &packet.msg_id, &aad, &packet.payload)
                                {
                                    let txt = String::from_utf8_lossy(&pt);
                                    return format!(
                                        "GRP|{ch_name}|{sender_hex}|{}|{}|{txt}",
                                        packet.hop_count, packet.timestamp_sec
                                    );
                                }
                            }
                        }
                        format!("RELAY_GRP|{sender_hex}")
                    }
                    _ => format!("CTRL|{sender_hex}"),
                }
            }
            Err(e) => format!("ERR|{e}"),
        },
    );

    env.new_string(result)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_nextPacketForPeer<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    peer_addr: JString<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let addr: String = match env.get_string(&peer_addr) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let next = with_state(|s| {
        s.router
            .packets_for_peer(&addr, 1, now_sec.max(0) as u64)
            .into_iter()
            .next()
    });
    match next {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_queuedCount<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jint {
    with_state(|s| s.router.queued_count() as jint)
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_joinGroup<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    channel: JString<'local>,
    passphrase: JString<'local>,
) -> jstring {
    let ch: String = match env.get_string(&channel) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let pass: String = match env.get_string(&passphrase) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let norm = ch.trim().trim_start_matches('#').to_ascii_lowercase();
    let id_hex = match derive_group_credentials(&norm, &pass) {
        Ok((gid, gkey)) => {
            with_state(|s| {
                s.groups.insert(gid, (norm, gkey));
            });
            gid.iter().map(|b| format!("{b:02x}")).collect::<String>()
        }
        Err(_) => String::new(),
    };
    env.new_string(id_hex)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_leaveGroup<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    channel: JString<'local>,
) {
    if let Ok(s) = env.get_string(&channel) {
        let ch: String = s.into();
        let norm = ch.trim().trim_start_matches('#').to_ascii_lowercase();
        with_state(|st| {
            st.groups.retain(|_, (name, key)| {
                if *name == norm {
                    key.zeroize();
                    false
                } else {
                    true
                }
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_createGroupMessage<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    channel: JString<'local>,
    text: JString<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let ch: String = match env.get_string(&channel) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let input: String = match env.get_string(&text) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let norm = ch.trim().trim_start_matches('#').to_ascii_lowercase();
    let bytes = with_state(|s| {
        let (&gid, (_, gkey)) = s.groups.iter().find(|(_, (name, _))| *name == norm)?;
        let msg_id = random_msg_id();
        let ts = now_sec.max(0) as u64;
        let aad = Packet::dm_aad(
            PROTOCOL_VERSION,
            MessageType::GroupEncrypted,
            &msg_id,
            &s.identity.fingerprint(),
            ts,
        );
        let payload = encrypt_group(&gid, gkey, &msg_id, &aad, input.as_bytes()).ok()?;
        let mut pkt = Packet::new(
            MessageType::GroupEncrypted,
            msg_id,
            s.identity.fingerprint(),
            ts,
            payload,
        )
        .ok()?;
        s.identity.sign_packet(&mut pkt).ok()?;
        let encoded = pkt.encode().ok()?;
        s.router.enqueue_outbound(&pkt, ts).ok()?;
        Some(encoded)
    });
    match bytes {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_registerSavedPeer<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    fp_hex: JString<'local>,
    keys_64: JByteArray<'local>,
    nick: JString<'local>,
) {
    let hex_str: String = match env.get_string(&fp_hex) {
        Ok(s) => s.into(),
        Err(_) => return,
    };
    let nick_str: String = match env.get_string(&nick) {
        Ok(s) => s.into(),
        Err(_) => String::new(),
    };
    let raw = match env.convert_byte_array(&keys_64) {
        Ok(b) if b.len() == 64 => b,
        _ => return,
    };
    if hex_str.len() != 16 {
        return;
    }
    let mut fp = [0u8; 8];
    for (i, slot) in fp.iter_mut().enumerate() {
        let Ok(byte) = u8::from_str_radix(&hex_str[i * 2..i * 2 + 2], 16) else {
            return;
        };
        *slot = byte;
    }
    let mut ed = [0u8; 32];
    let mut x = [0u8; 32];
    ed.copy_from_slice(&raw[..32]);
    x.copy_from_slice(&raw[32..64]);
    with_state(|s| {
        s.router.register_peer(
            fp,
            PeerKeys {
                ed25519_pub: ed,
                x25519_pub: x,
                nickname: nick_str,
            },
        );
    });
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_exportPeerKeys<'local>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    fp_hex: JString<'local>,
) -> jbyteArray {
    let hex_str: String = match env.get_string(&fp_hex) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let keys = with_state(|s| {
        let (_, k) = s.router.find_peer_by_hex(&hex_str)?;
        let mut out = Vec::with_capacity(64);
        out.extend_from_slice(&k.ed25519_pub);
        out.extend_from_slice(&k.x25519_pub);
        Some(out)
    });
    match keys {
        Some(b) => env
            .byte_array_from_slice(&b)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_panicWipe<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) {
    with_state(|s| {
        s.identity.panic_wipe();
        s.router.clear();
        s.nickname.clear();
        for (_, key) in s.groups.values_mut() {
            key.zeroize();
        }
        s.groups.clear();
    });
}
