package com.debris.network.ui

/**
 * Encodes 1-bit touch sketches into compact Unicode Braille text
 * that fits inside a single 236-byte encrypted BLE mesh packet.
 */
object AsciiMediaCodec {
    // 32x16 pixels -> 16x4 Braille chars = 64*3 + 3 = 195 UTF-8 bytes (fits in all channels)
    fun brailleGridToString(pixels: BooleanArray, width: Int = 32, height: Int = 16): String {
        val cols = width / 2
        val rows = height / 4
        val sb = StringBuilder(cols * rows + rows)
        for (br in 0 until rows) {
            for (bc in 0 until cols) {
                var mask = 0
                val px0 = bc * 2
                val py0 = br * 4
                if (pixel(pixels, width, px0, py0)) mask = mask or 0x01
                if (pixel(pixels, width, px0, py0 + 1)) mask = mask or 0x02
                if (pixel(pixels, width, px0, py0 + 2)) mask = mask or 0x04
                if (pixel(pixels, width, px0 + 1, py0)) mask = mask or 0x08
                if (pixel(pixels, width, px0 + 1, py0 + 1)) mask = mask or 0x10
                if (pixel(pixels, width, px0 + 1, py0 + 2)) mask = mask or 0x20
                if (pixel(pixels, width, px0, py0 + 3)) mask = mask or 0x40
                if (pixel(pixels, width, px0 + 1, py0 + 3)) mask = mask or 0x80
                sb.append((0x2800 + mask).toChar())
            }
            if (br < rows - 1) sb.append('\n')
        }
        return sb.toString()
    }

    private fun pixel(pixels: BooleanArray, width: Int, x: Int, y: Int): Boolean {
        val idx = y * width + x
        return idx in pixels.indices && pixels[idx]
    }
}
