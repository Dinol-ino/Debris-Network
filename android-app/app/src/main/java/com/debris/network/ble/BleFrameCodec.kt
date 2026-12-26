package com.debris.network.ble

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE GATT fragmentation and reassembly codec.
 * Header (4 bytes): [tagHi(1B), tagLo(1B), chunkIndex(1B), totalChunks(1B)]
 * Ensures packets up to ~359 bytes transmit reliably even at minimum BLE MTU=23 (16B/chunk).
 */
object BleFrameCodec {
    const val CHUNK_HEADER_SIZE = 4
    const val ATT_OVERHEAD = 3
    private val rng = SecureRandom()

    fun maxChunkPayload(negotiatedMtu: Int): Int =
        (negotiatedMtu.coerceAtLeast(23) - ATT_OVERHEAD - CHUNK_HEADER_SIZE).coerceAtLeast(1)

    fun fragment(packet: ByteArray, negotiatedMtu: Int): List<ByteArray> {
        require(packet.isNotEmpty()) { "Cannot fragment empty packet" }
        val maxPayload = maxChunkPayload(negotiatedMtu)
        val totalChunks = (packet.size + maxPayload - 1) / maxPayload
        require(totalChunks <= 255) { "Packet too large for BLE framing: $totalChunks chunks" }

        val tag = ByteArray(2).also { rng.nextBytes(it) }
        val frames = ArrayList<ByteArray>(totalChunks)
        for (idx in 0 until totalChunks) {
            val start = idx * maxPayload
            val end = minOf(start + maxPayload, packet.size)
            val len = end - start
            val frame = ByteArray(CHUNK_HEADER_SIZE + len)
            frame[0] = tag[0]
            frame[1] = tag[1]
            frame[2] = idx.toByte()
            frame[3] = totalChunks.toByte()
            System.arraycopy(packet, start, frame, CHUNK_HEADER_SIZE, len)
            frames.add(frame)
        }
        return frames
    }

    class ReassemblyBuffer(private val maxEntries: Int = 64) {
        private data class Entry(
            val total: Int,
            val chunks: Array<ByteArray?>,
            var received: Int = 0,
            val createdAtMs: Long = System.currentTimeMillis()
        )

        private val pending = ConcurrentHashMap<Int, Entry>()

        fun accept(frame: ByteArray): ByteArray? {
            if (frame.size <= CHUNK_HEADER_SIZE) return null
            val tag = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
            val idx = frame[2].toInt() and 0xFF
            val total = frame[3].toInt() and 0xFF
            if (total == 0 || idx >= total) return null

            if (pending.size >= maxEntries) {
                val oldestKey = pending.entries.minByOrNull { it.value.createdAtMs }?.key
                if (oldestKey != null) pending.remove(oldestKey)
            }

            val entry = pending.getOrPut(tag) { Entry(total, arrayOfNulls(total)) }
            if (entry.total != total) return null
            if (entry.chunks[idx] == null) {
                entry.chunks[idx] = frame.copyOfRange(CHUNK_HEADER_SIZE, frame.size)
                entry.received += 1
            }

            if (entry.received == total) {
                pending.remove(tag)
                val totalBytes = entry.chunks.sumOf { it?.size ?: 0 }
                val out = ByteArray(totalBytes)
                var pos = 0
                for (c in entry.chunks) {
                    val chunk = c ?: return null
                    System.arraycopy(chunk, 0, out, pos, chunk.size)
                    pos += chunk.size
                }
                return out
            }
            return null
        }

        fun clear() = pending.clear()
    }
}

