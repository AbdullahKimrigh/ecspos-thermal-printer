package com.farminos.print.watcher

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintJobState
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class PdfDownloadWatcher(
    private val context: Context,
    private val repository: PrintQueueRepository,
    private val onNewPreviewJob: (jobId: Long) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observer: ContentObserver? = null
    private var lastProcessedId: Long = 0
    private val processedSafKeys = mutableSetOf<String>()

    fun start() {
        if (observer != null) return
        scope.launch {
            lastProcessedId = context.settingsDataStore.data.first().lastWatchedDownloadId
        }
        observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    scope.launch { scanAllSources() }
                }
            }.also {
                val resolver = context.contentResolver
                resolver.registerContentObserver(MediaStore.Downloads.EXTERNAL_CONTENT_URI, true, it)
                resolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, it)
            }
        scope.launch { scanAllSources() }
        PrintLogger.info(PrintLogger.TAG_WATCH, "PDF download watcher started")
    }

    fun stop() {
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        PrintLogger.info(PrintLogger.TAG_WATCH, "PDF download watcher stopped")
    }

    suspend fun scanAllSources() {
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        if (!settings.autoPrintEnabled || settings.defaultPrinter.isBlank()) return
        scanMediaStore(settings)
        scanPublicDownloadsFolder(settings)
        scanSafTree(settings)
    }

    private suspend fun scanMediaStore(settings: com.farminos.print.Settings) {
        val projection =
            mutableListOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
            )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.IS_PENDING)
            projection.add(MediaStore.MediaColumns.RELATIVE_PATH)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            projection.add(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        }

        runCatching {
            queryCollection(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection.toTypedArray(),
                settings,
                idGreaterThan = lastProcessedId,
                recentSeconds = null,
            )
        }.onFailure { error ->
            PrintLogger.warn(PrintLogger.TAG_WATCH, "Downloads scan failed", error)
        }
        runCatching {
            queryCollection(
                MediaStore.Files.getContentUri("external"),
                projection.toTypedArray(),
                settings,
                idGreaterThan = null,
                recentSeconds = 180,
            )
        }.onFailure { error ->
            PrintLogger.warn(PrintLogger.TAG_WATCH, "Files scan failed", error)
        }
    }

    private suspend fun queryCollection(
        collection: Uri,
        projection: Array<String>,
        settings: com.farminos.print.Settings,
        idGreaterThan: Long?,
        recentSeconds: Int?,
    ) {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (idGreaterThan != null) {
            clauses.add("${MediaStore.MediaColumns._ID} > ?")
            args.add(idGreaterThan.toString())
        }
        if (recentSeconds != null) {
            clauses.add("${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            args.add(((System.currentTimeMillis() / 1000L) - recentSeconds).toString())
        }
        val selection = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        context.contentResolver.query(
            collection,
            projection,
            selection,
            args.toTypedArray(),
            sort,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val pendingIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val pathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val ownerIdx = cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIdx)
                val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                val relativePath = if (pathIdx >= 0) cursor.getString(pathIdx).orEmpty() else ""
                val owner = if (ownerIdx >= 0) cursor.getString(ownerIdx).orEmpty() else ""
                val pending = if (pendingIdx >= 0) cursor.getInt(pendingIdx) else 0
                val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                if (!isCandidatePdf(name, mime, relativePath, owner, settings.watchFilenamePattern)) continue
                if (pending != 0) continue
                val contentUri = ContentUris.withAppendedId(collection, id)
                if (!waitUntilComplete(contentUri, size)) continue
                enqueueFromUri(
                    contentUri,
                    name.ifBlank { "odoo_$id.pdf" },
                    settings.defaultPrinter,
                    if (collection == MediaStore.Downloads.EXTERNAL_CONTENT_URI) id else null,
                )
            }
        }
    }

    private suspend fun waitUntilComplete(
        uri: Uri,
        initialSize: Long,
    ): Boolean {
        var lastSize = initialSize
        repeat(12) {
            delay(120)
            val size = querySize(uri) ?: return lastSize > 0
            if (size > 0 && size == lastSize) return true
            lastSize = size
        }
        return lastSize > 0
    }

    private fun querySize(uri: Uri): Long? {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getLong(0)
        }
        return null
    }

    private suspend fun scanPublicDownloadsFolder(settings: com.farminos.print.Settings) {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) ?: return
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (!isCandidatePdf(file.name, "application/pdf", "Download/", "", settings.watchFilenamePattern)) return@forEach
            if (file.lastModified() < System.currentTimeMillis() - 24 * 60 * 60 * 1000L) return@forEach
            val stable = waitForFileStable(file)
            if (!stable) return@forEach
            enqueueFromFile(file, settings.defaultPrinter)
        }
    }

    private suspend fun scanSafTree(settings: com.farminos.print.Settings) {
        val tree = settings.downloadsTreeUri.takeIf { it.isNotBlank() } ?: return
        val treeUri = Uri.parse(tree)
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return
        root.listFiles().forEach { doc ->
            if (!doc.isFile) return@forEach
            val name = doc.name.orEmpty()
            val mime = doc.type.orEmpty()
            if (!isCandidatePdf(name, mime, "Download/", "", settings.watchFilenamePattern)) return@forEach
            val key = "${doc.uri}|${doc.length()}|${doc.lastModified()}"
            if (!processedSafKeys.add(key)) return@forEach
            enqueueFromUri(doc.uri, name.ifBlank { "odoo.pdf" }, settings.defaultPrinter, null)
        }
    }

    private suspend fun waitForFileStable(file: File): Boolean {
        var last = file.length()
        repeat(8) {
            delay(100)
            val next = file.length()
            if (next > 0 && next == last) return true
            last = next
        }
        return last > 0
    }

    private suspend fun enqueueFromUri(
        uri: Uri,
        name: String,
        printerId: String,
        mediaId: Long?,
    ) {
        val localCopy = File(repository.jobsDirectory(), "watch_${System.currentTimeMillis()}_$name")
        val copied =
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    localCopy.outputStream().use { output -> input.copyTo(output) }
                }
            }.getOrNull()
        if (copied == null || !localCopy.exists() || localCopy.length() < 32) {
            localCopy.delete()
            return
        }
        enqueueLocal(localCopy, printerId, uri.toString(), mediaId)
    }

    private suspend fun enqueueFromFile(
        source: File,
        printerId: String,
    ) {
        if (!source.exists() || source.length() < 32) return
        val localCopy = File(repository.jobsDirectory(), "watch_${System.currentTimeMillis()}_${source.name}")
        source.copyTo(localCopy, overwrite = true)
        enqueueLocal(localCopy, printerId, source.absolutePath, null)
    }

    private suspend fun enqueueLocal(
        localCopy: File,
        printerId: String,
        sourceUri: String,
        mediaId: Long?,
    ) {
        val hash = repository.hashFile(localCopy.absolutePath)
        val jobId =
            repository.enqueue(
                sourcePath = localCopy.absolutePath,
                printerId = printerId,
                sourceUri = sourceUri,
                contentHash = hash,
                startState = PrintJobState.PENDING_PREVIEW,
            )
        PrintLogger.info(
            PrintLogger.TAG_WATCH,
            "New PDF ready for preview",
            "name" to localCopy.name,
            "jobId" to jobId,
            "uri" to sourceUri,
        )
        if (mediaId != null && mediaId > lastProcessedId) {
            lastProcessedId = mediaId
            context.settingsDataStore.updateData { current ->
                current.toBuilder().setLastWatchedDownloadId(mediaId).build()
            }
        }
        onNewPreviewJob(jobId)
    }

    private fun isCandidatePdf(
        name: String,
        mime: String,
        relativePath: String,
        ownerPackage: String,
        pattern: String,
    ): Boolean {
        val looksPdf =
            mime.equals("application/pdf", true) ||
                name.endsWith(".pdf", true)
        if (!looksPdf) return false
        if (relativePath.isNotBlank()) {
            val path = relativePath.lowercase()
            val inShared =
                path.contains("download") ||
                    path.contains("document") ||
                    path.contains("odoo")
            if (!inShared && mime.isBlank()) return false
        }
        if (pattern.isNotBlank()) {
            return try {
                Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(name)
            } catch (_: Exception) {
                name.endsWith(".pdf", ignoreCase = true)
            }
        }
        if (ownerPackage.contains("odoo", true) || nameLooksLikeOdoo(name)) {
            return true
        }
        return name.endsWith(".pdf", ignoreCase = true)
    }

    private fun nameLooksLikeOdoo(name: String): Boolean {
        val n = name.lowercase()
        return listOf(
            "invoice",
            "inv_",
            "so_",
            "po_",
            "quotation",
            "delivery",
            "picking",
            "report",
            "odoo",
            "فاتورة",
            "order",
        ).any { n.contains(it) }
    }
}
