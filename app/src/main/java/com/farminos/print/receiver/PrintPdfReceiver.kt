package com.farminos.print.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.farminos.print.debug.DebugPrinterSetup
import com.farminos.print.logging.PrintLogger
import com.farminos.print.openPdfInputStream
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.service.PrintForegroundService
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class PrintPdfReceiver : BroadcastReceiver() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != ACTION_PRINT_PDF) return
        val pendingResult = goAsync()
        scope.launch {
            try {
                handlePrintIntent(context, intent)
            } catch (exception: Exception) {
                PrintLogger.error(
                    PrintLogger.TAG_QUEUE,
                    "PRINT_PDF failed",
                    exception,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handlePrintIntent(
        context: Context,
        intent: Intent,
    ) {
        val uri: Uri? = intent.data ?: intent.getParcelableExtra(EXTRA_PDF_URI)
        if (uri == null) {
            PrintLogger.warn(PrintLogger.TAG_QUEUE, "PRINT_PDF missing uri")
            return
        }
        DebugPrinterSetup.ensureIfDebug(context)
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        val printerId = intent.getStringExtra(EXTRA_PRINTER_ID)?.takeIf { it.isNotBlank() }
            ?: settings.defaultPrinter
        if (printerId.isBlank()) {
            PrintLogger.warn(PrintLogger.TAG_QUEUE, "No default printer configured")
            return
        }
        val copies = intent.getIntExtra(EXTRA_COPIES, 1).coerceAtLeast(1)
        val paperWidthMm = intent.getIntExtra(EXTRA_PAPER_WIDTH_MM, 0)
        val repository = PrintQueueRepository(context)
        val localFile = copyUriToJobStorage(context, uri, repository)
        val jobId =
            repository.enqueue(
                sourcePath = localFile.absolutePath,
                printerId = printerId,
                copies = copies,
                paperWidthMm = paperWidthMm,
                sourceUri = uri.toString(),
            )
        PrintLogger.info(
            PrintLogger.TAG_QUEUE,
            "Received PRINT_PDF request",
            "jobId" to jobId,
            "uri" to uri,
        )
        PrintForegroundService.start(context)
    }

    private suspend fun copyUriToJobStorage(
        context: Context,
        uri: Uri,
        repository: PrintQueueRepository,
    ): File {
        val temp = File(repository.jobsDirectory(), "incoming_${System.currentTimeMillis()}.pdf")
        openPdfInputStream(context, uri)?.use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("Cannot read PDF uri: $uri")
        return temp
    }

    companion object {
        const val ACTION_PRINT_PDF = "com.openescpos.PRINT_PDF"
        const val EXTRA_PDF_URI = "pdf_uri"
        const val EXTRA_COPIES = "copies"
        const val EXTRA_PAPER_WIDTH_MM = "paperWidth"
        const val EXTRA_PRINTER_ID = "printerId"
    }
}
