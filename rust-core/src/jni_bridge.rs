use std::sync::{Mutex, OnceLock};

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jlong, jstring};
use jni::JNIEnv;

use crate::crypto::{random_msg_id, NodeIdentity};
use crate::packet::{MessageType, Packet};
use crate::router::{IngestOutcome, MeshRouter};

struct NodeState {
    identity: NodeIdentity,
    router: MeshRouter,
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
        })
    });
    let mut guard = lock.lock().expect("debris state mutex poisoned");
    f(&mut guard)
}

#[no_mangle]
pub extern "system" fn Java_com_debris_network_core_DebrisNative_initNode<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jstring {
    let fp_hex = with_state(|s| {
        s.identity = NodeIdentity::generate();
        s.router.clear();
        s.identity.fingerprint_hex()
    });
    env.new_string(fp_hex)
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
        let payload = s.identity.build_peer_announce_payload().ok()?;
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

/// Ingests raw packet bytes, verifies Ed25519 signature + replay window + dedup,
/// and returns `"OK|<senderHex>|<hops>|<timestampSec>|<utf8Text>"` for BroadcastText,
/// `"PEER|<senderHex>"` for PeerAnnounce, `"DROP"` for duplicates, or `"ERR|<reason>"` on failure.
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
                    MessageType::PeerAnnounce => format!("PEER|{sender_hex}"),
                    MessageType::BroadcastText => {
                        let txt = packet.payload_as_utf8().unwrap_or("");
                        format!(
                            "OK|{sender_hex}|{}|{}|{txt}",
                            packet.hop_count, packet.timestamp_sec
                        )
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
pub extern "system" fn Java_com_debris_network_core_DebrisNative_drainNextRelay<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    now_sec: jlong,
) -> jbyteArray {
    let next = with_state(|s| {
        s.router
            .drain_relay_batch(1, now_sec.max(0) as u64)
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
pub extern "system" fn Java_com_debris_network_core_DebrisNative_panicWipe<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) {
    with_state(|s| {
        s.identity.panic_wipe();
        s.router.clear();
    });
}
