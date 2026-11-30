package com.farminos.print.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ThermalPdfConverter {
    fun alignWidthToByte(width: Int): Int = (width.coerceAtLeast(8) / 8) * 8

    fun padWidthToByte(bitmap: Bitmap): Bitmap {
        val aligned = alignWidthToByte(bitmap.width)
        if (aligned == bitmap.width) return bitmap
        val padded =
            Bitmap.createBitmap(aligned, bitmap.height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
            }
        Canvas(padded).drawBitmap(bitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        if (padded !== bitmap) bitmap.recycle()
        return padded
    }

    fun cropContent(
        bitmap: Bitmap,
        paddingPx: Int = 4,
    ): Bitmap {
        val bounds = findInkBounds(bitmap) ?: return bitmap
        bounds.inset(-paddingPx, -paddingPx)
        bounds.left = bounds.left.coerceAtLeast(0)
        bounds.top = bounds.top.coerceAtLeast(0)
        bounds.right = bounds.right.coerceAtMost(bitmap.width)
        bounds.bottom = bounds.bottom.coerceAtMost(bitmap.height)
        val width = bounds.width().coerceAtLeast(1)
        val height = bounds.height().coerceAtLeast(1)
        if (width == bitmap.width && height == bitmap.height && bounds.left == 0 && bounds.top == 0) {
            return bitmap
        }
        val cropped = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, width, height)
        if (cropped !== bitmap) bitmap.recycle()
        return cropped
    }

    fun scaleToWidth(
        bitmap: Bitmap,
        targetWidth: Int,
    ): Bitmap {
        val width = alignWidthToByte(targetWidth)
        if (bitmap.width == width) return padWidthToByte(bitmap)
        val height = max(1, (bitmap.height * (width.toFloat() / bitmap.width)).roundToInt())
        val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
        if (scaled !== bitmap) bitmap.recycle()
        return padWidthToByte(scaled)
    }

    /** Luminance 0..255 per pixel, transparent pixels composited onto white paper. */
    fun toGray(bitmap: Bitmap): IntArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = p ushr 24
            val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
            pixels[i] = if (a == 255) lum else (lum * a + 255 * (255 - a)) / 255
        }
        return pixels
    }

    fun monoToBitmap(mono: MonoBitmap): Bitmap {
        val width = mono.width
        val height = mono.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val base = y * width
            for (x in 0 until width) {
                pixels[base + x] = if (mono.isBlack(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Packs a bitmap that is already pure black/white, or converts it with [mode] if it is not. */
    fun toMonoBitmap(
        bitmap: Bitmap,
        mode: Monochrome.Mode,
    ): MonoBitmap {
        val gray = toGray(bitmap)
        val isPure = gray.all { it == 0 || it == 255 }
        return if (isPure) {
            Monochrome.threshold(gray, bitmap.width, bitmap.height, 128)
        } else {
            val sharpened = Monochrome.sharpen(gray, bitmap.width, bitmap.height)
            Monochrome.convert(sharpened, bitmap.width, bitmap.height, mode)
        }
    }

    /**
     * Returns [bitmap] itself if every pixel is already pure black or white, otherwise a new
     * pure black/white bitmap. Lets drivers accept images from any source (share intent, HTML)
     * while PDF pages that went through [PdfRendererPipeline] pass through untouched.
     */
    fun ensureMonochrome(
        bitmap: Bitmap,
        mode: Monochrome.Mode,
    ): Bitmap {
        val gray = toGray(bitmap)
        if (gray.all { it == 0 || it == 255 }) return bitmap
        val sharpened = Monochrome.sharpen(gray, bitmap.width, bitmap.height)
        return monoToBitmap(Monochrome.convert(sharpened, bitmap.width, bitmap.height, mode))
    }

    fun findContentBounds(bitmap: Bitmap): Rect? = findInkBounds(bitmap)

    fun binarizeForThreshold(bitmap: Bitmap): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val threshold = otsuThreshold(pixels)
        for (i in pixels.indices) {
            pixels[i] = if (luminance(pixels[i]) < threshold) Color.BLACK else Color.WHITE
        }
        val output =
            if (bitmap.isMutable) {
                bitmap
            } else {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
        output.setPixels(pixels, 0, width, 0, 0, width, height)
        if (output !== bitmap) bitmap.recycle()
        return output
    }

    private fun findInkBounds(bitmap: Bitmap): Rect? {
        val width = bitmap.width
        val height = bitmap.height
        val row = IntArray(width)
        var top = 0
        while (top < height && !rowHasInk(bitmap, row, top)) top++
        if (top >= height) return null
        var bottom = height - 1
        while (bottom > top && !rowHasInk(bitmap, row, bottom)) bottom--
        var left = 0
        while (left < width && !columnHasInk(bitmap, left, top, bottom)) left++
        var right = width - 1
        while (right > left && !columnHasInk(bitmap, right, top, bottom)) right--
        return Rect(left, top, right + 1, bottom + 1)
    }

    private fun rowHasInk(
        bitmap: Bitmap,
        row: IntArray,
        y: Int,
    ): Boolean {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        return row.any { !isPaperWhite(it) }
    }

    private fun columnHasInk(
        bitmap: Bitmap,
        x: Int,
        top: Int,
        bottom: Int,
    ): Boolean {
        val height = bottom - top + 1
        val column = IntArray(height)
        bitmap.getPixels(column, 0, 1, x, top, 1, height)
        return column.any { !isPaperWhite(it) }
    }

    private fun isPaperWhite(pixel: Int): Boolean =
        Color.red(pixel) > 246 &&
            Color.green(pixel) > 246 &&
            Color.blue(pixel) > 246 &&
            Color.alpha(pixel) > 16

    private fun luminance(pixel: Int): Int {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    private fun otsuThreshold(pixels: IntArray): Int {
        val histogram = IntArray(256)
        for (pixel in pixels) {
            histogram[min(255, luminance(pixel))]++
        }
        val total = pixels.size.coerceAtLeast(1)
        var sum = 0L
        for (i in histogram.indices) {
            sum += i * histogram[i]
        }
        var sumB = 0L
        var weightB = 0
        var maxVariance = -1.0
        var threshold = 165
        for (i in histogram.indices) {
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
                threshold = i
            }
        }
        return threshold.coerceIn(120, 200)
    }
}
