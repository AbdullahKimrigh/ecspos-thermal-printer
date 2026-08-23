package com.farminos.print.watcher

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.service.PrintForegroundService
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class PdfDownloadWatcher(
    private val context: Context,
    private val repository: PrintQueueRepository,
    private val onNewJob: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observer: ContentObserver? = null
    private var lastProcessedId: Long = 0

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
                    scope.launch { scanDownloads() }
                }
            }.also {
                context.contentResolver.registerContentObserver(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    true,
                    it,
                )
            }
        scope.launch { scanDownloads() }
        PrintLogger.info(PrintLogger.TAG_WATCH, "PDF download watcher started")
    }

    fun stop() {
        observer?.let { context.contentResolver.unregisterContentObserver(it) }
        observer = null
        PrintLogger.info(PrintLogger.TAG_WATCH, "PDF download watcher stopped")
    }

    private suspend fun scanDownloads() {
        val settings: com.farminos.print.Settings = context.settingsDataStore.data.first()
        if (!settings.autoPrintEnabled || settings.defaultPrinter.isBlank()) return

        val projection =
            arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.DATA,
            )
        val selection = "${MediaStore.Downloads.MIME_TYPE} = ? AND ${MediaStore.Downloads._ID} > ?"
        val selectionArgs = arrayOf("application/pdf", lastProcessedId.toString())
        val sort = "${MediaStore.Downloads.DATE_ADDED} ASC"

        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sort,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
            val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATA)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idIdx)
                val name = cursor.getString(nameIdx) ?: continue
                if (!matchesPattern(name, settings.watchFilenamePattern)) continue
                val path = cursor.getString(dataIdx) ?: continue
                val source = File(path)
                if (!source.exists()) continue

                PrintLogger.info(
                    PrintLogger.TAG_WATCH,
                    "New PDF detected",
                    "name" to name,
                    "path" to path,
                    "id" to id,
                )
                val localCopy = File(repository.jobsDirectory(), "watch_${id}_$name")
                source.copyTo(localCopy, overwrite = true)
                val hash = repository.hashFile(localCopy.absolutePath)
                repository.enqueue(
                    sourcePath = localCopy.absolutePath,
                    printerId = settings.defaultPrinter,
                    sourceUri = path,
                    contentHash = hash,
                )
                lastProcessedId = id
                context.settingsDataStore.updateData { current ->
                    current.toBuilder().setLastWatchedDownloadId(id).build()
                }
                onNewJob()
            }
        }
    }

    private fun matchesPattern(
        name: String,
        pattern: String,
    ): Boolean {
        if (pattern.isBlank()) return name.endsWith(".pdf", ignoreCase = true)
        return try {
            Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(name)
        } catch (_: Exception) {
            name.endsWith(".pdf", ignoreCase = true)
        }
    }
}
