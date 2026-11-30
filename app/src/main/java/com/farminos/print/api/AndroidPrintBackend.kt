package com.farminos.print.api

import android.content.Context
import com.farminos.print.Driver
import com.farminos.print.Interface
import com.farminos.print.queue.PrintJobState
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

class AndroidPrintBackend(
    private val context: Context,
    private val repository: PrintQueueRepository,
    /** Called after a job is queued: wakes the queue, or shows the preview notification. */
    private val onJobQueued: (jobId: Long, preview: Boolean) -> Unit,
) : PrintBackend {
    override suspend fun access(): ApiAccess {
        val settings = context.settingsDataStore.data.first()
        return ApiAccess(
            token = settings.apiToken,
            allowedOrigins = settings.apiAllowedOriginsList.map { it.trim() }.filter { it.isNotEmpty() },
        )
    }

    override suspend fun status(): JSONObject {
        val settings = context.settingsDataStore.data.first()
        val default = settings.printersMap[settings.defaultPrinter]
        return JSONObject()
            .put("app", "thermal-printer")
            .put("version", appVersion())
            .put("apiVersion", API_VERSION)
            .put("ready", default != null && default.enabled)
            .put("accepts", "application/pdf")
    }

    override suspend fun printers(): List<ApiPrinter> {
        val settings = context.settingsDataStore.data.first()
        return settings.printersMap.map { (id, printer) ->
            ApiPrinter(
                id = id,
                name = printer.name,
                driver = driverName(printer.driver),
                connection = if (printer.`interface` == Interface.TCP_IP) "tcp" else "bluetooth",
                paperWidthMm = printer.paperWidthMm.takeIf { it > 0 } ?: Math.round(printer.width * 10),
                enabled = printer.enabled,
                isDefault = id == settings.defaultPrinter,
            )
        }
    }

    override suspend fun enqueuePdf(
        pdf: ByteArray,
        options: PrintOptions,
    ): EnqueueResult {
        val settings = context.settingsDataStore.data.first()
        val printerId = options.printerId ?: settings.defaultPrinter.takeIf { it.isNotBlank() }
        if (printerId == null) return EnqueueResult.NoDefaultPrinter
        val printer = settings.printersMap[printerId] ?: return EnqueueResult.UnknownPrinter(printerId)
        if (!printer.enabled) return EnqueueResult.PrinterDisabled(printerId)

        val file = File(repository.jobsDirectory(), "api_${System.currentTimeMillis()}_${randomSuffix()}.pdf")
        file.writeBytes(pdf)
        val startState = if (options.preview) PrintJobState.PENDING_PREVIEW else PrintJobState.PENDING
        val jobId =
            repository.enqueue(
                sourcePath = file.absolutePath,
                printerId = printerId,
                copies = options.copies,
                paperWidthMm = options.paperWidthMm,
                sourceUri = "api",
                startState = startState,
            )
        val job = repository.getById(jobId)
        if (job != null && job.sourcePath != file.absolutePath) {
            // Same PDF is already waiting in the queue (double click): reuse that job.
            file.delete()
        }
        onJobQueued(jobId, job?.state == PrintJobState.PENDING_PREVIEW.name)
        return EnqueueResult.Queued(jobId, job?.state ?: startState.name, job?.printerId ?: printerId)
    }

    override suspend fun job(id: Long): ApiJob? =
        repository.getById(id)?.let {
            ApiJob(
                id = it.id,
                state = it.state,
                printerId = it.printerId,
                copies = it.copies,
                retryCount = it.retryCount,
                error = it.errorMessage,
                createdAt = it.createdAt,
                updatedAt = it.updatedAt,
            )
        }

    override suspend fun cancel(id: Long): CancelResult {
        val job = repository.getById(id) ?: return CancelResult.NotFound
        val cancellable =
            setOf(PrintJobState.PENDING.name, PrintJobState.RETRYING.name, PrintJobState.PENDING_PREVIEW.name)
        if (job.state !in cancellable) return CancelResult.NotCancellable(job.state)
        repository.cancel(job)
        return CancelResult.Cancelled
    }

    private fun appVersion(): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""

    private fun randomSuffix(): String = Integer.toHexString(random.nextInt(0x1000000))

    companion object {
        const val API_VERSION = 1
        const val DEFAULT_PORT = 8089
        private val random = SecureRandom()
        private const val TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

        fun generateToken(length: Int = 32): String =
            buildString(length) { repeat(length) { append(TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)]) } }

        fun effectivePort(configured: Int): Int = if (configured in 1024..65535) configured else DEFAULT_PORT

        fun driverName(driver: Driver): String =
            when (driver) {
                Driver.ESC_POS -> "escpos"
                Driver.CPCL -> "cpcl"
                Driver.ZPL -> "zpl"
                Driver.TSPL -> "tspl"
                Driver.EPL -> "epl"
                Driver.STAR -> "star"
                Driver.DUMMY -> "dummy"
                else -> "unknown"
            }
    }
}
