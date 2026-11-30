package com.farminos.print.debug

import android.content.Context
import android.graphics.Bitmap
import com.farminos.print.PrinterDriver
import com.farminos.print.PrinterSettings
import com.farminos.print.logging.PrintLogger
import java.io.File
import java.io.FileOutputStream

class DummyDriver(
    private val context: Context,
    settings: PrinterSettings,
) : PrinterDriver(context, settings, null) {
    private var pageIndex = 0

    override fun printBitmap(bitmap: Bitmap) {
        pageIndex++
        val outputDir = File(context.getExternalFilesDir(null), "dummy_prints").apply { mkdirs() }
        val outputFile = File(outputDir, "page_${System.currentTimeMillis()}_$pageIndex.png")
        val mono = monochrome(bitmap)
        FileOutputStream(outputFile).use { stream ->
            mono.compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
        if (mono !== bitmap) mono.recycle()
        PrintLogger.info(
            PrintLogger.TAG_ESCPOS,
            "Dummy printer output saved",
            "file" to outputFile.absolutePath,
            "widthPx" to bitmap.width,
            "heightPx" to bitmap.height,
            "page" to pageIndex,
        )
    }

    override fun disconnect(force: Boolean) {
        PrintLogger.info(PrintLogger.TAG_ESCPOS, "Dummy printer disconnected", "pages" to pageIndex)
        pageIndex = 0
    }
}
