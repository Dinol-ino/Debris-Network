package com.debris.network.ble

import org.junit.Assert.*
import org.junit.Test

class BleFrameCodecTest {
    @Test
    fun fragmentsAndReassemblesAtMinimumMtu23() {
        val payload = ByteArray(359) { (it % 251).toByte() }
        val frames = BleFrameCodec.fragment(payload, negotiatedMtu = 23)
        assertTrue(frames.size > 1)
        assertTrue(frames.all { it.size <= 20 })

        val buf = BleFrameCodec.ReassemblyBuffer()
        var result: ByteArray? = null
        // Deliver out of order
        for (frame in frames.reversed()) {
            result = buf.accept(frame)
        }
        assertArrayEquals(payload, result)
    }

    @Test
    fun singleFrameAtMtu512() {
        val payload = "hello #mesh".toByteArray(Charsets.UTF_8)
        val frames = BleFrameCodec.fragment(payload, negotiatedMtu = 512)
        assertEquals(1, frames.size)
        val buf = BleFrameCodec.ReassemblyBuffer()
        assertArrayEquals(payload, buf.accept(frames[0]))
    }
}

