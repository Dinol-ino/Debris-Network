package com.debris.network.core

/**
 * JNI bridge to the Rust `debris_core` shared library (`libdebris_core.so`).
 * All packet framing, Ed25519 signatures, X25519 key binding, HKDF+ChaCha20 DMs & Groups,
 * replay checks, and store-and-forward routing execute inside Rust.
 */
object DebrisNative {
    init {
        System.loadLibrary("debris_core")
    }

    external fun initOrLoadIdentity(seedBytes: ByteArray?): String
    external fun exportIdentitySeeds(): ByteArray?
    external fun setNickname(nick: String)
    external fun listPeers(): String
    external fun buildPeerAnnounce(nowSec: Long): ByteArray?
    external fun createBroadcastText(text: String, nowSec: Long): ByteArray?
    external fun createDirectEncrypted(peerFpHex: String, text: String, nowSec: Long): ByteArray?
    external fun joinGroup(channel: String, passphrase: String): String
    external fun leaveGroup(channel: String)
    external fun createGroupMessage(channel: String, text: String, nowSec: Long): ByteArray?
    external fun registerSavedPeer(fpHex: String, keys64: ByteArray, nick: String)
    external fun exportPeerKeys(fpHex: String): ByteArray?
    external fun ingestPacket(raw: ByteArray, nowSec: Long): String
    external fun nextPacketForPeer(peerAddr: String, nowSec: Long): ByteArray?
    external fun queuedCount(): Int
    external fun panicWipe()
}
