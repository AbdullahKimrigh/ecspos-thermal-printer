package com.farminos.print.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.farminos.print.DitherMode
import com.farminos.print.Driver
import com.farminos.print.PrinterSettings
import com.farminos.print.ScalingMode
import com.farminos.print.addMargins
import com.farminos.print.bitmapCropWhiteEnd
import com.farminos.print.cmToDots
import com.farminos.print.logging.PrintLogger
import kotlin.math.ceil
import kotlin.math.max

data class RenderMetrics(
    val dpi: Int,
    val printableWidthPx: Int,
    val pageCount: Int,
    val pageHeightsPx: List<Int>,
    val renderDurationMs: Long,
)

object PdfRendererPipeline {
    /** Content is rendered at this multiple of the printer resolution, then box-averaged down. */
    private const val SUPERSAMPLE = 3

    /** Pixel budget of one render band (ARGB_8888 → 4 bytes each, ~16 MB). */
    private const val BAND_PIXELS = 4_000_000

    /** Whitespace kept around the detected ink, in printer dots. */
    private const val CONTENT_PADDING_PX = 4

    /** Pixel budget of the content-detection probe render. */
    private const val PROBE_PIXELS = 6_000_000

    /** ~4.9 m of paper at 203 dpi — protects against absurd page sizes. */
    private const val MAX_OUTPUT_HEIGHT = 40_000

    fun renderPdfPages(
        document: ParcelFileDescriptor,
        settings: PrinterSettings,
    ): Pair<List<Bitmap>, RenderMetrics> {
        val start = System.currentTimeMillis()
        val dpi = settings.dpi.coerceAtLeast(1)
        val printableWidthPx = computePrintableWidthPx(settings, dpi)
        val bitmaps = mutableListOf<Bitmap>()
        val heights = mutableListOf<Int>()

        PdfRenderer(document).use { renderer ->
            for (i in 0 until renderer.pageCount) {
                val bitmap = renderIndexedPage(renderer, i, settings)
                bitmaps.add(bitmap)
                heights.add(bitmap.height)
            }
            val metrics =
                RenderMetrics(
                    dpi = dpi,
                    printableWidthPx = printableWidthPx,
                    pageCount = renderer.pageCount,
                    pageHeightsPx = heights,
                    renderDurationMs = System.currentTimeMillis() - start,
                )
            PrintLogger.info(
                PrintLogger.TAG_RENDER,
                "Rendering completed",
                "dpi" to dpi,
                "printableWidthPx" to printableWidthPx,
                "pages" to renderer.pageCount,
                "durationMs" to metrics.renderDurationMs,
            )
            return bitmaps to metrics
        }
    }

    fun computePrintableWidthPx(
        settings: PrinterSettings,
        dpi: Int = settings.dpi,
    ): Int = PaperPresets.printableWidthPx(settings)

    fun renderIndexedPage(
        renderer: PdfRenderer,
        pageIndex: Int,
        settings: PrinterSettings,
    ): Bitmap {
        renderer.openPage(pageIndex).use { page ->
            return rasterizePage(page, settings)
        }
    }

    fun monoMode(settings: PrinterSettings): Monochrome.Mode =
        if (settings.ditherMode == DitherMode.DITHER) Monochrome.Mode.DITHER else Monochrome.Mode.TEXT

    /** Printer languages that print onto fixed-size labels and need the page clipped to the label height. */
    fun isLabelDriver(driver: Driver): Boolean =
        driver == Driver.CPCL || driver == Driver.ZPL || driver == Driver.TSPL || driver == Driver.EPL

    /**
     * Renders the page content to exactly `printableWidthPx` wide, already converted to pure
     * black/white:
     *  1. a probe render at printer resolution finds the ink bounds (Odoo A4 reports have wide
     *     margins; cropping them makes the text larger on narrow paper);
     *  2. only the content rectangle is rendered at [SUPERSAMPLE]× the printer resolution, in
     *     horizontal bands so long receipts never need one huge bitmap;
     *  3. each band is box-averaged down to printer resolution (exact integer factor);
     *  4. the whole page is converted to 1-bit in one pass (no seams between print chunks).
     */
    private fun rasterizePage(
        page: PdfRenderer.Page,
        settings: PrinterSettings,
    ): Bitmap {
        val dpi = settings.dpi.coerceAtLeast(1)
        val targetWidth = computePrintableWidthPx(settings, dpi)
        val gray = renderContentGray(page, targetWidth)
        val targetHeight = gray.size / targetWidth
        val sharpened = Monochrome.sharpen(gray, targetWidth, targetHeight)
        val mono = Monochrome.convert(sharpened, targetWidth, targetHeight, monoMode(settings))
        var prepared = ThermalPdfConverter.monoToBitmap(mono)
        if (settings.skipWhiteLinesAtPageEnd) {
            val cropped = bitmapCropWhiteEnd(prepared)
            if (cropped !== prepared) prepared.recycle()
            prepared = cropped
        }

        val finalHeight =
            if (isLabelDriver(settings.driver)) {
                val maxHeightPx =
                    cmToDots(settings.height, dpi) -
                        cmToDots(settings.marginTop, dpi) -
                        cmToDots(settings.marginBottom, dpi)
                prepared.height.coerceAtMost(maxHeightPx.coerceAtLeast(1))
            } else {
                prepared.height
            }
        if (finalHeight < prepared.height) {
            val clipped = Bitmap.createBitmap(prepared, 0, 0, prepared.width, finalHeight)
            if (clipped !== prepared) prepared.recycle()
            prepared = clipped
        }

        val marginLeftPx = cmToDots(settings.marginLeft, dpi)
        val marginTopPx = cmToDots(settings.marginTop, dpi)
        val marginRightPx = cmToDots(settings.marginRight, dpi)
        val marginBottomPx = cmToDots(settings.marginBottom, dpi)
        prepared =
            if (marginLeftPx == 0 && marginTopPx == 0 && marginRightPx == 0 && marginBottomPx == 0) {
                prepared
            } else {
                addMargins(prepared, marginLeftPx, marginTopPx, marginRightPx, marginBottomPx).also {
                    if (it !== prepared) prepared.recycle()
                }
            }
        return centerBitmapOnPaper(ThermalPdfConverter.padWidthToByte(prepared), settings)
    }

    /** Grey (0..255) pixels of the page's ink area, scaled to [targetWidth] wide. */
    private fun renderContentGray(
        page: PdfRenderer.Page,
        targetWidth: Int,
    ): IntArray {
        // 1. Probe at printer resolution to locate the content.
        // Very long pages are probed at a lower scale to stay inside the pixel budget.
        val probeScale =
            minOf(
                targetWidth.toFloat() / page.width.toFloat(),
                kotlin.math.sqrt(PROBE_PIXELS.toFloat() / (page.width.toFloat() * page.height.toFloat())),
            )
        val probeWidth = ceil(page.width * probeScale).toInt().coerceAtLeast(1)
        val probeHeight = ceil(page.height * probeScale).toInt().coerceAtLeast(1)
        val probe =
            Bitmap.createBitmap(probeWidth, probeHeight, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
            }
        page.render(probe, null, Matrix().apply { postScale(probeScale, probeScale) }, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        val bounds = ThermalPdfConverter.findContentBounds(probe)
        probe.recycle()

        // Content rectangle in PDF points, with a small safety margin around the ink.
        val pad = CONTENT_PADDING_PX * page.width.toFloat() / targetWidth
        val left: Float
        val top: Float
        val right: Float
        val bottom: Float
        if (bounds == null) {
            left = 0f
            top = 0f
            right = page.width.toFloat()
            bottom = page.height.toFloat()
        } else {
            left = (bounds.left / probeScale - pad).coerceAtLeast(0f)
            top = (bounds.top / probeScale - pad).coerceAtLeast(0f)
            right = (bounds.right / probeScale + pad).coerceAtMost(page.width.toFloat())
            bottom = (bounds.bottom / probeScale + pad).coerceAtMost(page.height.toFloat())
        }
        val contentWidthPt = (right - left).coerceAtLeast(1f)
        val contentHeightPt = (bottom - top).coerceAtLeast(1f)

        // 2–3. Render the content at SUPERSAMPLE× in bands and box-average each band down.
        val factor = SUPERSAMPLE
        val renderWidth = targetWidth * factor
        val scale = renderWidth / contentWidthPt
        val outHeight = ceil(contentHeightPt * targetWidth / contentWidthPt).toInt().coerceIn(1, MAX_OUTPUT_HEIGHT)
        val out = IntArray(targetWidth * outHeight)
        val bandOutRows = max(1, BAND_PIXELS / (renderWidth * factor))
        val band = Bitmap.createBitmap(renderWidth, bandOutRows * factor, Bitmap.Config.ARGB_8888)
        try {
            var outRow = 0
            while (outRow < outHeight) {
                val rows = minOf(bandOutRows, outHeight - outRow)
                band.eraseColor(Color.WHITE)
                val transform =
                    Matrix().apply {
                        postTranslate(-left, -top)
                        postScale(scale, scale)
                        postTranslate(0f, -(outRow * factor).toFloat())
                    }
                page.render(band, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                val bandGray = ThermalPdfConverter.toGray(band)
                val reduced = Monochrome.downscaleBox(bandGray, renderWidth, rows * factor, factor)
                System.arraycopy(reduced, 0, out, outRow * targetWidth, rows * targetWidth)
                outRow += rows
            }
        } finally {
            band.recycle()
        }
        return out
    }

    fun centerBitmapOnPaper(
        bitmap: Bitmap,
        settings: PrinterSettings,
    ): Bitmap {
        if (settings.scalingMode != ScalingMode.FIT_PRINTABLE) return bitmap
        val paperWidthPx = computePrintableWidthPx(settings)
        if (bitmap.width >= paperWidthPx) return bitmap
        val result =
            Bitmap.createBitmap(paperWidthPx, bitmap.height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
            }
        val left = (paperWidthPx - bitmap.width) / 2
        Canvas(result).drawBitmap(bitmap, left.toFloat(), 0f, Paint())
        if (result !== bitmap) bitmap.recycle()
        return ThermalPdfConverter.padWidthToByte(result)
    }
}
