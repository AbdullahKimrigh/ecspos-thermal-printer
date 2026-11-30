package com.farminos.print

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.farminos.print.queue.PrintJobEntity
import com.farminos.print.queue.PrintJobState
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.service.PrintForegroundService
import com.farminos.print.ui.theme.OpenESCPOSPrintServiceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil

@Composable
fun PreviewScreen(
    context: PrintActivity,
    jobId: Long,
    onClose: () -> Unit,
) {
    val settings: Settings by context.settingsDataStore.data.collectAsState(Settings.getDefaultInstance())
    var job by remember(jobId) { mutableStateOf<PrintJobEntity?>(null) }
    var pages by remember(jobId) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var loading by remember(jobId) { mutableStateOf(true) }
    var error by remember(jobId) { mutableStateOf<String?>(null) }
    var selectedPrinter by remember(jobId) { mutableStateOf("") }
    var confirmDelete by remember(jobId) { mutableStateOf(false) }
    var printing by remember(jobId) { mutableStateOf(false) }

    LaunchedEffect(jobId, settings.defaultPrinter) {
        loading = true
        error = null
        val repository = PrintQueueRepository(context)
        val loadedJob = repository.getById(jobId)
        job = loadedJob
        if (loadedJob == null) {
            error = "This document is no longer available."
            loading = false
            return@LaunchedEffect
        }
        selectedPrinter =
            loadedJob.printerId
                .takeIf { it.isNotBlank() && settings.printersMap.containsKey(it) }
                ?: settings.defaultPrinter
        val rendered =
            withContext(Dispatchers.IO) {
                runCatching {
                    // Show exactly the dots the printer will get when the printer is known.
                    val printer = settings.printersMap[selectedPrinter]
                    if (printer != null) {
                        renderPrinterPreview(loadedJob.sourcePath, printer)
                    } else {
                        renderPreviewPages(loadedJob.sourcePath)
                    }
                }.getOrElse { emptyList() }
            }
        pages = rendered
        if (rendered.isEmpty()) {
            error = "Could not render this PDF."
        }
        loading = false
    }

    OpenESCPOSPrintServiceTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onClose) { Text("Back") }
                    Text(
                        text = job?.let { File(it.sourcePath).name } ?: "Print preview",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(
                        onClick = { confirmDelete = true },
                        enabled = job != null,
                    ) { Text("Delete") }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        loading -> {
                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        }
                        error != null -> {
                            Text(
                                text = error.orEmpty(),
                                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                            )
                        }
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding =
                                    androidx.compose.foundation.layout
                                        .PaddingValues(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(pages) { page ->
                                    Image(
                                        bitmap = page.asImageBitmap(),
                                        contentDescription = "PDF page preview",
                                        modifier = Modifier.fillMaxWidth(),
                                        // keep printer dots crisp when scaled up to the screen
                                        filterQuality = androidx.compose.ui.graphics.FilterQuality.None,
                                    )
                                }
                            }
                        }
                    }
                }
                if (settings.printersMap.isNotEmpty()) {
                    MenuSelect(
                        label = "Printer",
                        options =
                            settings.printersMap
                                .filter { it.value.enabled }
                                .entries
                                .mapIndexed { index, entry -> Option(value = index, label = entry.value.name.ifBlank { entry.key }) }
                                .toTypedArray(),
                        selectedValue =
                            settings.printersMap
                                .filter { it.value.enabled }
                                .entries
                                .toList()
                                .indexOfFirst { it.key == selectedPrinter }
                                .coerceAtLeast(0),
                        onSelect = { index ->
                            selectedPrinter =
                                settings.printersMap
                                    .filter { it.value.enabled }
                                    .entries
                                    .toList()
                                    .getOrNull(index)
                                    ?.key
                                    ?: selectedPrinter
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val currentJob = job ?: return@Button
                            if (selectedPrinter.isBlank()) return@Button
                            printing = true
                            context.confirmPreviewJob(currentJob, selectedPrinter) { onClose() }
                        },
                        enabled = !loading && error == null && selectedPrinter.isNotBlank() && !printing,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (printing) "Queuing…" else "Print")
                    }
                }
                if (job?.state == PrintJobState.FAILED.name && !job?.errorMessage.isNullOrBlank()) {
                    Text(
                        text = "Last error: ${job?.errorMessage}",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    )
                }
            }
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("Delete this document?") },
                text = { Text("It will be removed from the print queue and history.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        val currentJob = job ?: return@TextButton
                        context.deletePreviewJob(currentJob) { onClose() }
                    }) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
                },
            )
        }
    }
}

@Composable
fun JobHistorySection(
    context: PrintActivity,
    onOpenJob: (Long) -> Unit,
) {
    val repository = remember { PrintQueueRepository(context) }
    val jobs by repository.observeRecentJobs().collectAsState(initial = emptyList())

    Text(
        "Recent documents",
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.fillMaxWidth().padding(10.dp),
    )
    if (jobs.isEmpty()) {
        Text(
            "Downloaded PDFs will show up here for preview and printing.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth().padding(10.dp),
        )
    }
    jobs.forEach { job ->
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .clickable(onClick = { onOpenJob(job.id) }),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(text = File(job.sourcePath).name)
                Text(
                    text = jobStateLabel(job.state),
                    color = MaterialTheme.colorScheme.secondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun jobStateLabel(state: String): String =
    when (state) {
        PrintJobState.PENDING_PREVIEW.name -> "Awaiting confirmation"
        PrintJobState.PENDING.name, PrintJobState.RETRYING.name -> "Queued to print"
        PrintJobState.RENDERING.name, PrintJobState.WAITING.name, PrintJobState.CONNECTING.name, PrintJobState.PRINTING.name -> "Printing…"
        PrintJobState.COMPLETED.name -> "Printed"
        PrintJobState.FAILED.name -> "Failed"
        PrintJobState.CANCELLED.name -> "Cancelled"
        else -> state
    }

private fun renderPrinterPreview(
    sourcePath: String,
    printer: PrinterSettings,
): List<Bitmap> {
    val file = File(sourcePath)
    if (!file.exists()) return emptyList()
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
        pdfToBitmaps(pfd, printer)
    }
}

private fun renderPreviewPages(
    sourcePath: String,
    maxWidthPx: Int = 900,
): List<Bitmap> {
    val file = File(sourcePath)
    if (!file.exists()) return emptyList()
    val pages = mutableListOf<Bitmap>()
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
        PdfRenderer(pfd).use { renderer ->
            for (i in 0 until renderer.pageCount) {
                renderer.openPage(i).use { page ->
                    val ratio = maxWidthPx.toFloat() / page.width.toFloat()
                    val width = maxWidthPx
                    val height = ceil(page.height * ratio).toInt().coerceAtLeast(1)
                    val bitmap =
                        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                            it.eraseColor(Color.WHITE)
                        }
                    val matrix = Matrix().apply { postScale(ratio, ratio) }
                    page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    pages.add(bitmap)
                }
            }
        }
    }
    return pages
}
