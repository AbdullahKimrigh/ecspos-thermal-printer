package com.farminos.print.render

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonochromeTest {
    @Test
    fun packsMsbFirstWithBlackAsOne() {
        // 10 px wide → 2 bytes per row; black at x = 0, 7, 8
        val gray = IntArray(10) { 255 }
        gray[0] = 0
        gray[7] = 0
        gray[8] = 0
        val mono = Monochrome.threshold(gray, 10, 1, 128)
        assertEquals(2, mono.rowBytes)
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x80.toByte()), mono.data)
        assertTrue(mono.isBlack(7, 0))
        assertFalse(mono.isBlack(9, 0))
    }

    @Test
    fun invertedDataKeepsPaddingWhite() {
        val gray = IntArray(10) { 255 }
        gray[0] = 0
        val mono = Monochrome.threshold(gray, 10, 1, 128)
        // byte 0: 1000_0000 → 0111_1111; byte 1: pixels 8..9 white (00) + 6 padding bits → all 1
        assertArrayEquals(byteArrayOf(0x7F, 0xFF.toByte()), mono.invertedData())
    }

    @Test
    fun boxDownscaleAveragesEveryPixel() {
        // 6x3 source, factor 3 → 2x1: left block all black, right block 1/3 black
        val src = IntArray(18) { 255 }
        for (y in 0 until 3) for (x in 0 until 3) src[y * 6 + x] = 0
        for (y in 0 until 3) src[y * 6 + 3] = 0
        val dst = Monochrome.downscaleBox(src, 6, 3, 3)
        assertEquals(2, dst.size)
        assertEquals(0, dst[0])
        assertEquals(170, dst[1]) // (6 * 255) / 9
    }

    @Test
    fun boxDownscaleTreatsMissingBottomRowsAsPaper() {
        val src = IntArray(3 * 1) { 0 } // one black row, factor 3 → 1 px, 2 rows missing
        val dst = Monochrome.downscaleBox(src, 3, 1, 3)
        assertEquals(170, dst[0])
    }

    @Test
    fun textModeTurnsAntiAliasedEdgesBlack() {
        // A black stroke with light anti-aliased edges (160) on white: the darkening bias keeps the edges.
        val gray = IntArray(100) { 255 }
        for (i in 0 until 10) {
            gray[i * 10 + 4] = 0
            gray[i * 10 + 5] = 0
            gray[i * 10 + 3] = 160
            gray[i * 10 + 6] = 160
        }
        val mono = Monochrome.convert(gray, 10, 10, Monochrome.Mode.TEXT)
        for (y in 0 until 10) {
            assertTrue(mono.isBlack(3, y))
            assertTrue(mono.isBlack(4, y))
            assertTrue(mono.isBlack(6, y))
            assertFalse(mono.isBlack(2, y))
            assertFalse(mono.isBlack(7, y))
        }
    }

    @Test
    fun ditherLeavesSolidBlackAndWhiteUntouched() {
        val width = 16
        val gray = IntArray(width * 4) { i -> if (i % width < 8) 10 else 250 }
        val mono = Monochrome.convert(gray, width, 4, Monochrome.Mode.DITHER)
        for (y in 0 until 4) {
            for (x in 0 until width) assertEquals(x < 8, mono.isBlack(x, y))
        }
    }

    @Test
    fun ditherRendersMidGreyAsRoughlyHalfDots() {
        val width = 64
        val height = 64
        val mono = Monochrome.convert(IntArray(width * height) { 128 }, width, height, Monochrome.Mode.DITHER)
        var black = 0
        for (y in 0 until height) for (x in 0 until width) if (mono.isBlack(x, y)) black++
        val ratio = black.toDouble() / (width * height)
        assertTrue("ratio $ratio", ratio in 0.4..0.6)
    }

    @Test
    fun sharpenKeepsFlatAreasUnchanged() {
        val gray = IntArray(25) { 200 }
        assertArrayEquals(gray, Monochrome.sharpen(gray, 5, 5))
    }
}
