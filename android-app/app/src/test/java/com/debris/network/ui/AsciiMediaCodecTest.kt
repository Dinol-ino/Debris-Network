package com.debris.network.ui

import org.junit.Assert.*
import org.junit.Test

class AsciiMediaCodecTest {
    @Test
    fun brailleSketchFitsInsideGroupPayloadLimit() {
        val pixels = BooleanArray(32 * 16) { it % 3 == 0 }
        val art = AsciiMediaCodec.brailleGridToString(pixels)
        val utf8Bytes = art.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected <= 236 bytes, got $utf8Bytes", utf8Bytes <= 236)
        assertEquals(4, art.lines().size)
    }
}

