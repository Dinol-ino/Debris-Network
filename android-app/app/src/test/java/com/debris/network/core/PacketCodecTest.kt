package com.debris.network.core

import org.junit.Assert.*
import org.junit.Test

class PacketCodecTest {
    @Test
    fun roundtripBroadcastText() {
        val fp = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val pkt = PacketCodec.newBroadcastText(fp, "ping #mesh", 1_700_000_000L)
        val encoded = PacketCodec.encode(pkt)
        val decoded = PacketCodec.decode(encoded)
        assertEquals("ping #mesh", decoded.textUtf8())
        assertEquals(15, decoded.ttl.toInt())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOver256Bytes() {
        val fp = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        PacketCodec.newBroadcastText(fp, "x".repeat(257))
    }
}

