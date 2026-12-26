package com.debris.network.core

/**
 * JNI bridge to the Rust `debris_core` shared library (`libdebris_core.so`).
 * All packet framing, Ed25519 signatures, X25519 key binding, replay checks,
 * and store-and-forward routing execute inside Rust.
 */
object DebrisNative {
    init {
        System.loadLibrary("debris_core")
    }

    external fun initNode(): String
    external fun buildPeerAnnounce(nowSec: Long): ByteArray?
    external fun createBroadcastText(text: String, nowSec: Long): ByteArray?
    external fun ingestPacket(raw: ByteArray, nowSec: Long): String
    external fun drainNextRelay(nowSec: Long): ByteArray?
    external fun panicWipe()
}

