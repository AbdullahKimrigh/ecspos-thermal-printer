package com.farminos.print.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.farminos.print.Driver
import com.farminos.print.DitherMode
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

    private fun rasterizePage(
        page: PdfRenderer.Page,
        settings: PrinterSettings,
    ): Bitmap {
        val dpi = settings.dpi.coerceAtLeast(1)
        val printableWidthPx = computePrintableWidthPx(settings, dpi)
        val superWidth = (printableWidthPx * 2).coerceIn(printableWidthPx, 1024)
        val ratio = superWidth.toFloat() / page.width.toFloat()
        val superHeight = ceil(page.height * ratio).toInt().coerceAtLeast(1)
        val safeHeight = max(1, superHeight.coerceAtMost(16_000_000 / superWidth))

        val supersampled =
            Bitmap.createBitmap(superWidth, safeHeight, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
            }
        val transform = Matrix().apply { postScale(ratio, ratio) }
        page.render(supersampled, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

        var prepared = ThermalPdfConverter.cropContent(supersampled)
        prepared = ThermalPdfConverter.scaleToWidth(prepared, printableWidthPx)
        if (settings.ditherMode != DitherMode.DITHER) {
            prepared = ThermalPdfConverter.binarizeForThreshold(prepared)
        }
        if (settings.skipWhiteLinesAtPageEnd) {
            val cropped = bitmapCropWhiteEnd(prepared)
            if (cropped !== prepared) prepared.recycle()
            prepared = cropped
        }

        val finalHeight =
            if (settings.driver == Driver.CPCL) {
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
