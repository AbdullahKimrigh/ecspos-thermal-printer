package com.farminos.print.queue

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.farminos.print.PrinterSettings
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.bluetooth.isPrinterConnectionError
import com.farminos.print.bluetooth.userFacingPrintError
import com.farminos.print.createDriver
import com.farminos.print.logging.PrintLogger
import com.farminos.print.recycleBitmaps
import com.farminos.print.render.PdfRendererPipeline
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.io.File

class PrintQueueProcessor(
    private val context: Context,
    private val repository: PrintQueueRepository,
    private val connectionManager: BluetoothConnectionManager,
    private val onStatus: (String) -> Unit = {},
) {
    suspend fun processNextJob(): Boolean {
        val job = repository.claimNextPending() ?: return false
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        val printerSettings = settings.printersMap[job.printerId]
        if (printerSettings == null) {
            repository.markFailed(job, "Printer settings not found for ${job.printerId}")
            onStatus("Printer not configured")
            return true
        }
        if (job.retryCount >= job.maxRetries) {
            repository.markFailed(job, job.errorMessage ?: "Max retries exceeded")
            onStatus("Print failed")
            return true
        }

        try {
            val sourceFile = File(job.sourcePath)
            if (!sourceFile.exists()) {
                repository.markFailed(job, "Source file missing: ${job.sourcePath}")
                onStatus("File missing")
                return true
            }

            val effectiveSettings = applyPaperWidthOverride(printerSettings, job.paperWidthMm)
            onStatus("Printing…")
            connectionManager.withPrinterLock(job.printerId) {
                repository.updateState(job, PrintJobState.PRINTING)
                printPdfFile(sourceFile, effectiveSettings, job.copies)
            }
            repository.markCompleted(job)
            onStatus("Print service active")
            PrintLogger.info(PrintLogger.TAG_QUEUE, "Completed", "jobId" to job.id)
        } catch (exception: Exception) {
            PrintLogger.error(
                PrintLogger.TAG_QUEUE,
                "Job failed",
                exception,
                "jobId" to job.id,
            )
            connectionManager.invalidateAll()
            val message = userFacingPrintError(exception)
            onStatus(message)
            val retried = repository.markRetry(job)
            if (retried.retryCount >= retried.maxRetries) {
                repository.markFailed(retried, message)
            } else {
                val backoffMs =
                    if (isPrinterConnectionError(exception)) {
                        400L
                    } else {
                        (1000L * (1 shl retried.retryCount.coerceAtMost(4))).coerceAtMost(8_000L)
                    }
                delay(backoffMs)
            }
        }
        return true
    }

    private fun printPdfFile(
        file: File,
        settings: PrinterSettings,
        copies: Int,
    ) {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val driver = createDriver(context, settings, connectionManager)
                try {
                    repeat(copies.coerceAtLeast(1)) {
                        for (pageIndex in 0 until renderer.pageCount) {
                            val bitmap = PdfRendererPipeline.renderIndexedPage(renderer, pageIndex, settings)
                            try {
                                driver.printBitmap(bitmap)
                            } finally {
                                recycleBitmaps(bitmap)
                            }
                        }
                    }
                } finally {
                    driver.disconnect()
                }
            }
        }
    }

    private fun applyPaperWidthOverride(
        settings: PrinterSettings,
        paperWidthMm: Int,
    ): PrinterSettings {
        if (paperWidthMm <= 0) return settings
        val preset =
            when (paperWidthMm) {
                58 -> com.farminos.print.render.PaperPresets.MM58
                80 -> com.farminos.print.render.PaperPresets.MM80
                else -> return settings
            }
        return com.farminos.print.render.PaperPresets.applyPreset(settings.toBuilder(), preset).build()
    }
}
