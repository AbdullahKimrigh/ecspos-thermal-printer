package com.farminos.print.drivers

import com.farminos.print.render.MonoBitmap
import com.farminos.print.render.Monochrome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LabelEncodersTest {
    /** 16x3: row 0 = left 8 px black, row 1 = same as row 0, row 2 = white. */
    private fun fixture(): MonoBitmap {
        val gray = IntArray(16 * 3) { 255 }
        for (y in 0 until 2) for (x in 0 until 8) gray[y * 16 + x] = 0
        return Monochrome.threshold(gray, 16, 3, 128)
    }

    private fun ascii(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1)

    @Test
    fun zplUsesGraphicFieldWithRowCompression() {
        val zpl = ascii(ZplEncoder.encode(fixture()))
        assertEquals("^XA^LH0,0^PW16^LL3^FO0,0^GFA,6,6,2,FF,:,^FS^XZ", zpl)
    }

    @Test
    fun zplDarknessIsPrefixed() {
        assertTrue(ascii(ZplEncoder.encode(fixture(), darkness = 15)).startsWith("~SD15^XA"))
    }

    @Test
    fun tsplBitmapIsInverted() {
        val bytes = TsplEncoder.encode(fixture(), widthMm = 58f, heightMm = 30f, gapMm = 2f, density = 8)
        val text = ascii(bytes)
        assertTrue(text.startsWith("SIZE 58 mm,30 mm\r\nGAP 2 mm,0 mm\r\n"))
        assertTrue(text.contains("DENSITY 8\r\n"))
        val header = "BITMAP 0,0,2,3,0,"
        val start = text.indexOf(header) + header.length
        val data = bytes.copyOfRange(start, start + 6)
        assertArrayEquals(byteArrayOf(0x00, 0xFF.toByte(), 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), data)
        assertTrue(text.endsWith("\r\nPRINT 1,1\r\n"))
    }

    @Test
    fun tsplFormatsFractionalSizes() {
        val text = ascii(TsplEncoder.encode(fixture(), widthMm = 50.5f, heightMm = 25f, gapMm = 0f))
        assertTrue(text, text.startsWith("SIZE 50.5 mm,25 mm\r\nGAP 0 mm,0 mm\r\n"))
    }

    @Test
    fun eplGraphicIsInverted() {
        val bytes = EplEncoder.encode(fixture(), labelHeightDots = 240, gapDots = 24)
        val text = ascii(bytes)
        assertTrue(text.startsWith("\r\nN\r\nq16\r\nQ240,24\r\nGW0,0,2,3,"))
        val start = text.indexOf("GW0,0,2,3,") + "GW0,0,2,3,".length
        assertEquals(0x00, bytes[start].toInt())
        assertEquals(0xFF, bytes[start + 1].toInt() and 0xFF)
        assertTrue(text.endsWith("\r\nP1\r\n"))
    }

    @Test
    fun starRasterRows() {
        val bytes = StarEncoder.encode(fixture(), cut = true)
        val expectedStart =
            byteArrayOf(0x1B, '@'.code.toByte(), 0x1B, '*'.code.toByte(), 'r'.code.toByte(), 'A'.code.toByte()) +
                byteArrayOf(0x1B, '*'.code.toByte(), 'r'.code.toByte(), 'P'.code.toByte(), '0'.code.toByte(), 0)
        assertArrayEquals(expectedStart, bytes.copyOfRange(0, expectedStart.size))
        val row0 = bytes.copyOfRange(expectedStart.size, expectedStart.size + 5)
        assertArrayEquals(byteArrayOf('b'.code.toByte(), 2, 0, 0xFF.toByte(), 0x00), row0)
        val tail = bytes.copyOfRange(bytes.size - 7, bytes.size)
        assertArrayEquals(
            byteArrayOf(0x1B, '*'.code.toByte(), 'r'.code.toByte(), 'B'.code.toByte(), 0x1B, 'd'.code.toByte(), 3),
            tail,
        )
    }
}
