package com.farminos.print.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.farminos.print.Driver
import com.farminos.print.PrinterSettings
import com.farminos.print.ScalingMode
import com.farminos.print.addMargins
import com.farminos.print.bitmapCropWhiteEnd
import com.farminos.print.cmToDots
import com.farminos.print.convertTransparentToWhite
import com.farminos.print.logging.PrintLogger
import kotlin.math.ceil

data class RenderMetrics(
    val dpi: Int,
    val printableWidthPx: Int,
    val pageCount: Int,
    val pageHeightsPx: List<Int>,
    val renderDurationMs: Long,
)

object PdfRendererPipeline {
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
                renderer.openPage(i).use { page ->
                    val bitmap = renderPage(page, settings, printableWidthPx, dpi)
                    val output =
                        if (settings.skipWhiteLinesAtPageEnd) {
                            bitmapCropWhiteEnd(bitmap)
                        } else {
                            bitmap
                        }
                    bitmaps.add(output)
                    heights.add(output.height)
                }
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
        dpi: Int,
    ): Int {
        val marginLeftPx = cmToDots(settings.marginLeft, dpi)
        val marginRightPx = cmToDots(settings.marginRight, dpi)
        val totalWidthPx = cmToDots(settings.width, dpi)
        return (totalWidthPx - marginLeftPx - marginRightPx).coerceAtLeast(1)
    }

    private fun renderPage(
        page: PdfRenderer.Page,
        settings: PrinterSettings,
        printableWidthPx: Int,
        dpi: Int,
    ): Bitmap {
        val ratio = printableWidthPx.toFloat() / page.width.toFloat()
        val contentHeightPx = ceil(page.height * ratio).toInt().coerceAtLeast(1)
        val marginLeftPx = cmToDots(settings.marginLeft, dpi)
        val marginTopPx = cmToDots(settings.marginTop, dpi)
        val marginRightPx = cmToDots(settings.marginRight, dpi)
        val marginBottomPx = cmToDots(settings.marginBottom, dpi)

        val contentBitmap =
            Bitmap.createBitmap(printableWidthPx, contentHeightPx, Bitmap.Config.ARGB_8888).also {
                convertTransparentToWhite(it)
            }
        val transform = Matrix().apply { postScale(ratio, ratio) }
        page.render(contentBitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

        val finalHeight =
            if (settings.driver == Driver.CPCL) {
                val maxHeightPx = cmToDots(settings.height, dpi) - marginTopPx - marginBottomPx
                contentHeightPx.coerceAtMost(maxHeightPx.coerceAtLeast(1))
            } else {
                contentHeightPx
            }

        val cropped =
            if (finalHeight < contentHeightPx) {
                Bitmap.createBitmap(contentBitmap, 0, 0, printableWidthPx, finalHeight).also {
                    if (it !== contentBitmap) contentBitmap.recycle()
                }
            } else {
                contentBitmap
            }

        return if (
            marginLeftPx == 0 &&
            marginTopPx == 0 &&
            marginRightPx == 0 &&
            marginBottomPx == 0
        ) {
            cropped
        } else {
            addMargins(cropped, marginLeftPx, marginTopPx, marginRightPx, marginBottomPx).also {
                if (it !== cropped) cropped.recycle()
            }
        }
    }

    fun centerBitmapOnPaper(
        bitmap: Bitmap,
        settings: PrinterSettings,
    ): Bitmap {
        if (settings.scalingMode != ScalingMode.FIT_PRINTABLE) return bitmap
        val dpi = settings.dpi.coerceAtLeast(1)
        val paperWidthPx = cmToDots(settings.width, dpi)
        if (bitmap.width >= paperWidthPx) return bitmap
        val result =
            Bitmap.createBitmap(paperWidthPx, bitmap.height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
            }
        val left = (paperWidthPx - bitmap.width) / 2
        Canvas(result).drawBitmap(bitmap, left.toFloat(), 0f, Paint())
        if (result !== bitmap) bitmap.recycle()
        return result
    }
}
