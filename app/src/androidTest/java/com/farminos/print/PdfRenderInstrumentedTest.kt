package com.farminos.print

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.farminos.print.render.PdfRendererPipeline
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class PdfRenderInstrumentedTest {
    @Test
    fun render58mmInvoiceWithoutClipping() {
        renderInvoice("invoice_58mm.pdf", 58)
    }

    @Test
    fun render80mmInvoiceWithoutClipping() {
        renderInvoice("invoice_80mm.pdf", 80)
    }

    @Test
    fun renderOdooSimplifiedInvoice80mm() {
        renderInvoice("Simplified Invoice (8mm) (15).pdf", 80)
    }

    @Test
    fun renderOdooSimplifiedInvoice58mm() {
        renderInvoice("Simplified Invoice (5mm) (1).pdf", 58)
    }

    private fun renderInvoice(
        assetName: String,
        paperWidthMm: Int,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetContext = instrumentation.targetContext
        val pdfFile = copyAssetToCache(instrumentation.context, targetContext, assetName)

        val preset =
            when (paperWidthMm) {
                58 -> com.farminos.print.render.PaperPresets.MM58
                80 -> com.farminos.print.render.PaperPresets.MM80
                else -> throw IllegalArgumentException("Unsupported width")
            }
        val settings =
            com.farminos.print.render.PaperPresets
                .applyPreset(DEFAULT_PRINTER_SETTINGS.toBuilder(), preset)
                .build()

        val start = System.currentTimeMillis()
        android.os.ParcelFileDescriptor.open(pdfFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            val (bitmaps, metrics) = PdfRendererPipeline.renderPdfPages(pfd, settings)
            assertTrue(bitmaps.isNotEmpty())
            val page = bitmaps.first()
            val printableWidth = PdfRendererPipeline.computePrintableWidthPx(settings, settings.dpi)
            assertTrue("Expected width $printableWidth got ${page.width}", page.width == printableWidth)
            val pixels = IntArray(page.width * page.height)
            page.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
            val grey = pixels.count { it != android.graphics.Color.BLACK && it != android.graphics.Color.WHITE }
            assertTrue("Output must be pure black/white, found $grey grey pixels", grey == 0)
            val lastLine = bitmapLastNonWhiteLine(page)
            assertTrue("Rendered page appears blank", lastLine > 10)
            assertTrue("Page height too small — possible clipping", page.height > lastLine)

            val outputDir = File(targetContext.getExternalFilesDir(null), "render_test_output").apply { mkdirs() }
            val png = File(outputDir, "${assetName.substringBefore('.').replace(' ', '_')}_${paperWidthMm}mm_render.png")
            FileOutputStream(png).use { stream ->
                page.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            val report =
                """
                {
                  "paperWidthMm": $paperWidthMm,
                  "dpi": ${metrics.dpi},
                  "printableWidthPx": ${metrics.printableWidthPx},
                  "pageWidthPx": ${page.width},
                  "pageHeightPx": ${page.height},
                  "lastContentLine": $lastLine,
                  "renderDurationMs": ${metrics.renderDurationMs},
                  "sourcePdf": "${pdfFile.absolutePath}",
                  "outputPng": "${png.absolutePath}"
                }
                """.trimIndent()
            File(outputDir, "${assetName.substringBefore('.').replace(' ', '_')}_${paperWidthMm}mm_report.json").writeText(report)
            recycleBitmaps(*bitmaps.toTypedArray())
        }
        assertTrue(System.currentTimeMillis() - start < 60_000)
    }

    private fun copyAssetToCache(
        assetContext: android.content.Context,
        targetContext: android.content.Context,
        assetName: String,
    ): File {
        val outDir = File(targetContext.filesDir, "test_pdfs").apply { mkdirs() }
        val out = File(outDir, assetName)
        assetContext.assets.open(assetName).use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }
}
