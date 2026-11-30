package com.farminos.print.render

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A packed 1-bit image: [rowBytes] bytes per row, MSB first, bit set = black dot.
 * Every printer language encoder works from this so the dots that reach the paper are
 * decided exactly once, here, for the whole page.
 */
class MonoBitmap(
    val width: Int,
    val height: Int,
    val data: ByteArray = ByteArray(((width + 7) / 8) * height),
) {
    val rowBytes: Int = (width + 7) / 8

    init {
        require(width > 0 && height > 0) { "Empty bitmap ${width}x$height" }
        require(data.size == rowBytes * height) { "Data size ${data.size} != ${rowBytes * height}" }
    }

    fun isBlack(
        x: Int,
        y: Int,
    ): Boolean = (data[y * rowBytes + (x shr 3)].toInt() and (0x80 ushr (x and 7))) != 0

    fun setBlack(
        x: Int,
        y: Int,
    ) {
        val index = y * rowBytes + (x shr 3)
        data[index] = (data[index].toInt() or (0x80 ushr (x and 7))).toByte()
    }

    /** Copy of row [y] as packed bytes. */
    fun row(y: Int): ByteArray = data.copyOfRange(y * rowBytes, (y + 1) * rowBytes)

    /** Packed data with every bit flipped (for languages where 0 = black, e.g. TSPL and EPL). */
    fun invertedData(): ByteArray {
        val out = ByteArray(data.size)
        val padBits = rowBytes * 8 - width
        val lastMask = if (padBits == 0) 0xFF else (0xFF shl padBits) and 0xFF
        for (y in 0 until height) {
            val base = y * rowBytes
            for (i in 0 until rowBytes) {
                var v = data[base + i].toInt().inv() and 0xFF
                // keep the padding bits beyond the image width white (= 1 after inversion)
                if (i == rowBytes - 1 && padBits != 0) v = v or (lastMask.inv() and 0xFF)
                out[base + i] = v.toByte()
            }
        }
        return out
    }
}

/**
 * Greyscale → 1-bit conversion tuned for thermal printing of ERP documents (invoices,
 * receipts, labels): crisp text, solid barcodes, readable QR codes.
 *
 * Grey values are 0 (black) … 255 (white), one Int per pixel, row-major.
 */
object Monochrome {
    enum class Mode {
        /** Global threshold with a darkening bias — sharpest text and barcodes. */
        TEXT,

        /** Whole-page Floyd–Steinberg that leaves near-black/near-white pixels untouched. */
        DITHER,
    }

    /** Pixels at or below this are treated as solid black in DITHER mode. */
    private const val SNAP_BLACK = 56

    /** Pixels at or above this are treated as paper white in DITHER mode. */
    private const val SNAP_WHITE = 214

    /**
     * Extra grey levels added to the Otsu threshold. Thermal heads print thin strokes slightly
     * thinner than they are, so anti-aliased stroke edges are pulled to black on purpose.
     */
    private const val DARKEN_BIAS = 22

    fun convert(
        gray: IntArray,
        width: Int,
        height: Int,
        mode: Mode,
    ): MonoBitmap =
        when (mode) {
            Mode.TEXT -> threshold(gray, width, height, textThreshold(gray))
            Mode.DITHER -> ditherHybrid(gray, width, height)
        }

    /**
     * Threshold used by [Mode.TEXT]: Otsu on the page histogram plus [DARKEN_BIAS], kept within
     * [TEXT_THRESHOLD_MIN]..[TEXT_THRESHOLD_MAX].
     *
     * On a black-on-white invoice Otsu lands near 0 (two clean peaks), which would drop the
     * anti-aliased stroke edges and print thin, broken glyphs; the floor keeps any pixel with
     * more than ~35 % ink coverage. Grey text pushes Otsu up so it still comes out black, while
     * light table shading and borders (> 200) stay white instead of turning into blotches.
     */
    fun textThreshold(gray: IntArray): Int = (otsuThreshold(gray) + DARKEN_BIAS).coerceIn(TEXT_THRESHOLD_MIN, TEXT_THRESHOLD_MAX)

    private const val TEXT_THRESHOLD_MIN = 165
    private const val TEXT_THRESHOLD_MAX = 200

    fun threshold(
        gray: IntArray,
        width: Int,
        height: Int,
        level: Int,
    ): MonoBitmap {
        val mono = MonoBitmap(width, height)
        for (y in 0 until height) {
            val base = y * width
            for (x in 0 until width) {
                if (gray[base + x] < level) mono.setBlack(x, y)
            }
        }
        return mono
    }

    fun ditherHybrid(
        gray: IntArray,
        width: Int,
        height: Int,
    ): MonoBitmap {
        val mono = MonoBitmap(width, height)
        // Error buffers for the current and next row (Floyd–Steinberg), in 1/16 units.
        var current = IntArray(width + 2)
        var next = IntArray(width + 2)
        for (y in 0 until height) {
            val base = y * width
            for (x in 0 until width) {
                val original = gray[base + x]
                if (original <= SNAP_BLACK || original >= SNAP_WHITE) {
                    // Text and paper: no diffusion in or out, keeps edges clean.
                    if (original <= SNAP_BLACK) mono.setBlack(x, y)
                    continue
                }
                val value = (original + current[x + 1] / 16).coerceIn(0, 255)
                val black = value < 128
                if (black) mono.setBlack(x, y)
                val error = value - if (black) 0 else 255
                current[x + 2] += error * 7
                next[x] += error * 3
                next[x + 1] += error * 5
                next[x + 2] += error
            }
            val swap = current
            current = next
            next = swap
            next.fill(0)
        }
        return mono
    }

    /**
     * Area-average downscale by an integer [factor] (box filter). Every source pixel contributes
     * to exactly one destination pixel, which keeps thin strokes and barcode bars at their true
     * weight instead of aliasing like bilinear sampling does at 3:1.
     */
    fun downscaleBox(
        src: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        factor: Int,
    ): IntArray {
        require(factor >= 1)
        require(srcWidth % factor == 0) { "Width $srcWidth not a multiple of $factor" }
        if (factor == 1) return src.copyOf()
        val dstWidth = srcWidth / factor
        val dstHeight = (srcHeight + factor - 1) / factor
        val dst = IntArray(dstWidth * dstHeight)
        val sums = IntArray(dstWidth)
        for (dy in 0 until dstHeight) {
            sums.fill(0)
            val y0 = dy * factor
            val y1 = min(srcHeight, y0 + factor)
            for (sy in y0 until y1) {
                val rowBase = sy * srcWidth
                for (dx in 0 until dstWidth) {
                    var s = 0
                    val x0 = rowBase + dx * factor
                    for (k in 0 until factor) s += src[x0 + k]
                    sums[dx] += s
                }
            }
            val count = (y1 - y0) * factor
            // Rows missing at the bottom edge count as white paper.
            val missing = (factor - (y1 - y0)) * factor
            val denominator = count + missing
            for (dx in 0 until dstWidth) {
                dst[dy * dstWidth + dx] = (sums[dx] + missing * 255 + denominator / 2) / denominator
            }
        }
        return dst
    }

    /**
     * Light unsharp mask (3×3 box blur, [amount] of the difference added back). Separates
     * counters in small glyphs ("e", "a", "8") before thresholding. Returns a new array.
     */
    fun sharpen(
        gray: IntArray,
        width: Int,
        height: Int,
        amount: Float = 0.5f,
    ): IntArray {
        if (width < 3 || height < 3 || amount <= 0f) return gray.copyOf()
        val out = IntArray(gray.size)
        for (y in 0 until height) {
            val ym = max(0, y - 1)
            val yp = min(height - 1, y + 1)
            for (x in 0 until width) {
                val xm = max(0, x - 1)
                val xp = min(width - 1, x + 1)
                val blur =
                    (
                        gray[ym * width + xm] + gray[ym * width + x] + gray[ym * width + xp] +
                            gray[y * width + xm] + gray[y * width + x] + gray[y * width + xp] +
                            gray[yp * width + xm] + gray[yp * width + x] + gray[yp * width + xp]
                    ) / 9f
                val center = gray[y * width + x]
                out[y * width + x] = (center + amount * (center - blur)).roundToInt().coerceIn(0, 255)
            }
        }
        return out
    }

    fun otsuThreshold(gray: IntArray): Int {
        val histogram = IntArray(256)
        for (value in gray) histogram[value.coerceIn(0, 255)]++
        val total = gray.size.coerceAtLeast(1)
        var sum = 0L
        for (i in 0 until 256) sum += i.toLong() * histogram[i]
        var sumB = 0L
        var weightB = 0
        var maxVariance = -1.0
        var threshold = 128
        for (i in 0 until 256) {
            weightB += histogram[i]
            if (weightB == 0) continue
            val weightF = total - weightB
            if (weightF == 0) break
            sumB += i.toLong() * histogram[i]
            val meanB = sumB.toDouble() / weightB
            val meanF = (sum - sumB).toDouble() / weightF
            val variance = weightB.toDouble() * weightF * (meanB - meanF) * (meanB - meanF)
            if (variance > maxVariance) {
                maxVariance = variance
                // Otsu splits *after* bin i; "< threshold" is black, so i + 1 keeps bin i black.
                threshold = i + 1
            }
        }
        return threshold
    }
}
