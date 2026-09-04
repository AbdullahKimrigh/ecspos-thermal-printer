package com.farminos.print.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.farminos.print.PrintActivity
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
        if (!isSupportedAction(intent.action)) return
        val pendingResult = goAsync()
        scope.launch {
            try {
                handlePrintIntent(context, intent)
            } catch (exception: Exception) {
                PrintLogger.error(
                    PrintLogger.TAG_QUEUE,
                    "Odoo print intent failed",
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
        val html = intent.getStringExtra(EXTRA_HTML) ?: intent.getStringExtra("html")
        val htmlGz = intent.getStringExtra(EXTRA_HTML_GZ) ?: intent.getStringExtra("content")
        if (!html.isNullOrBlank() || !htmlGz.isNullOrBlank()) {
            launchHtmlActivity(context, html, htmlGz)
            return
        }
        val uri: Uri? = intent.data ?: intent.getParcelableExtra(EXTRA_PDF_URI)
        if (uri == null) {
            PrintLogger.warn(PrintLogger.TAG_QUEUE, "PRINT_PDF missing uri")
            return
        }
        DebugPrinterSetup.ensureIfDebug(context)
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        val printerId =
            intent.getStringExtra(EXTRA_PRINTER_ID)?.takeIf { it.isNotBlank() }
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
            "Received Odoo PRINT_PDF request",
            "jobId" to jobId,
            "uri" to uri,
        )
        PrintForegroundService.start(context)
    }

    private fun launchHtmlActivity(
        context: Context,
        html: String?,
        htmlGz: String?,
    ) {
        val launch =
            Intent(context, PrintActivity::class.java).apply {
                action = ACTION_PRINT_HTML
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!html.isNullOrBlank()) {
                    putExtra(EXTRA_HTML, html)
                }
                if (!htmlGz.isNullOrBlank()) {
                    putExtra("content", htmlGz)
                }
            }
        context.startActivity(launch)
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
        const val ACTION_PRINT_HTML = "com.openescpos.PRINT_HTML"
        const val ACTION_PRINT = "com.amk.ecspos.PRINT"
        const val EXTRA_PDF_URI = "pdf_uri"
        const val EXTRA_HTML = "html"
        const val EXTRA_HTML_GZ = "html_gz"
        const val EXTRA_COPIES = "copies"
        const val EXTRA_PAPER_WIDTH_MM = "paperWidth"
        const val EXTRA_PRINTER_ID = "printerId"

        fun isSupportedAction(action: String?): Boolean =
            action == ACTION_PRINT_PDF ||
                action == ACTION_PRINT_HTML ||
                action == ACTION_PRINT
    }
}
