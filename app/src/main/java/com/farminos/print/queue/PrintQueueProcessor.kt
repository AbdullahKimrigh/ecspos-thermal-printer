package com.farminos.print.queue

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import com.farminos.print.PrinterSettings
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.createDriver
import com.farminos.print.logging.PrintLogger
import com.farminos.print.pdfToBitmaps
import com.farminos.print.recycleBitmaps
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.math.pow

class PrintQueueProcessor(
    private val context: Context,
    private val repository: PrintQueueRepository,
    private val connectionManager: BluetoothConnectionManager,
) {
    suspend fun processNextJob(): Boolean {
        val job = repository.getNextPending() ?: return false
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        val printerSettings = settings.printersMap[job.printerId]
        if (printerSettings == null) {
            repository.markFailed(job, "Printer settings not found for ${job.printerId}")
            return true
        }
        if (job.retryCount >= job.maxRetries) {
            repository.markFailed(job, job.errorMessage ?: "Max retries exceeded")
            return true
        }

        try {
            repository.updateState(job, PrintJobState.RENDERING)
            val sourceFile = File(job.sourcePath)
            if (!sourceFile.exists()) {
                repository.markFailed(job, "Source file missing: ${job.sourcePath}")
                return true
            }

            val effectiveSettings = applyPaperWidthOverride(printerSettings, job.paperWidthMm)
            val bitmaps = renderSource(sourceFile, effectiveSettings)
            repository.updateState(job, PrintJobState.CONNECTING)

            connectionManager.withPrinterLock(job.printerId) {
                repository.updateState(job, PrintJobState.PRINTING)
                val driver = createDriver(context, effectiveSettings, connectionManager)
                try {
                    repeat(job.copies.coerceAtLeast(1)) {
                        bitmaps.forEach { bitmap ->
                            driver.printBitmap(bitmap)
                        }
                    }
                } finally {
                    driver.disconnect()
                    recycleBitmaps(*bitmaps.toTypedArray())
                }
            }
            repository.markCompleted(job)
            PrintLogger.info(PrintLogger.TAG_QUEUE, "Completed", "jobId" to job.id)
        } catch (exception: Exception) {
            PrintLogger.error(
                PrintLogger.TAG_QUEUE,
                "Job failed",
                exception,
                "jobId" to job.id,
            )
            connectionManager.invalidateAll()
            val retried = repository.markRetry(job)
            if (retried.retryCount >= retried.maxRetries) {
                repository.markFailed(retried, exception.message ?: exception.toString())
            } else {
                val backoffMs = (1000L * 2.0.pow(retried.retryCount.toDouble())).toLong()
                Thread.sleep(backoffMs.coerceAtMost(30_000L))
            }
        }
        return true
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

    private fun renderSource(
        file: File,
        settings: PrinterSettings,
    ): List<Bitmap> {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            return pdfToBitmaps(pfd, settings)
        }
    }
}
