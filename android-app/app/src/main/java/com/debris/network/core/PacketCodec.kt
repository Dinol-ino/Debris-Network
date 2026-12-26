package com.debris.network.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Binary packet codec matching rust-core/src/packet.rs byte-for-byte.
 * In release builds with NDK .so present, JNI calls delegate directly to debris-core.
 */
object PacketCodec {
    const val PROTOCOL_VERSION: Byte = 0x01
    const val MSG_BROADCAST_TEXT: Byte = 0x01
    const val MAX_PAYLOAD_BYTES: Int = 256
    const val DEFAULT_TTL: Byte = 15
    const val HEADER_SIZE: Int = 39
    const val SIGNATURE_SIZE: Int = 64
    const val MIN_PACKET_SIZE: Int = HEADER_SIZE + 1 + SIGNATURE_SIZE

    private val rng = SecureRandom()

    data class MeshPacket(
        val version: Byte = PROTOCOL_VERSION,
        val msgType: Byte = MSG_BROADCAST_TEXT,
        val flags: Byte = 0,
        val ttl: Byte = DEFAULT_TTL,
        val hopCount: Byte = 0,
        val msgId: ByteArray,
        val senderFp: ByteArray,
        val timestampSec: Long,
        val payload: ByteArray,
        val signature: ByteArray = ByteArray(SIGNATURE_SIZE)
    ) {
        fun msgIdHex(): String = msgId.joinToString("") { "%02x".format(it) }
        fun senderHex(): String = senderFp.joinToString("") { "%02x".format(it) }
        fun textUtf8(): String = payload.toString(Charsets.UTF_8)
    }

    fun newBroadcastText(senderFp: ByteArray, text: String, nowSec: Long = System.currentTimeMillis() / 1000L): MeshPacket {
        require(senderFp.size == 8) { "senderFp must be 8 bytes" }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty()) { "Message cannot be empty" }
        require(bytes.size <= MAX_PAYLOAD_BYTES) { "Message exceeds $MAX_PAYLOAD_BYTES UTF-8 bytes" }
        val msgId = ByteArray(16).also { rng.nextBytes(it) }
        return MeshPacket(
            msgId = msgId,
            senderFp = senderFp,
            timestampSec = nowSec,
            payload = bytes
        )
    }

    fun encode(pkt: MeshPacket): ByteArray {
        val total = HEADER_SIZE + pkt.payload.size + SIGNATURE_SIZE
        val buf = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
        buf.put(pkt.version)
        buf.put(pkt.msgType)
        buf.put(pkt.flags)
        buf.put(pkt.ttl)
        buf.put(pkt.hopCount)
        buf.put(pkt.msgId)
        buf.put(pkt.senderFp)
        buf.putLong(pkt.timestampSec)
        buf.putShort(pkt.payload.size.toShort())
        buf.put(pkt.payload)
        buf.put(pkt.signature)
        return buf.array()
    }

    fun decode(raw: ByteArray): MeshPacket {
        require(raw.size >= MIN_PACKET_SIZE) { "Packet too short: ${raw.size}" }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val version = buf.get()
        require(version == PROTOCOL_VERSION) { "Unsupported version: $version" }
        val msgType = buf.get()
        val flags = buf.get()
        val ttl = buf.get()
        val hopCount = buf.get()
        val msgId = ByteArray(16).also { buf.get(it) }
        val senderFp = ByteArray(8).also { buf.get(it) }
        val ts = buf.getLong()
        val payloadLen = buf.getShort().toInt() and 0xFFFF
        require(payloadLen in 1..MAX_PAYLOAD_BYTES) { "Invalid payloadLen: $payloadLen" }
        require(raw.size == HEADER_SIZE + payloadLen + SIGNATURE_SIZE) { "Length mismatch" }
        val payload = ByteArray(payloadLen).also { buf.get(it) }
        val sig = ByteArray(SIGNATURE_SIZE).also { buf.get(it) }
        return MeshPacket(version, msgType, flags, ttl, hopCount, msgId, senderFp, ts, payload, sig)
    }
}

