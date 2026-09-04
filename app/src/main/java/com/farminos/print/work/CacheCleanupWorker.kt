package com.farminos.print.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintQueueRepository
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs weekly to keep on-disk state from growing unbounded: clears the app's cache directory
 * (WebView/Html2Bitmap render scratch files, etc.) and drops finished print jobs — and their
 * leftover PDF/image files — older than a week.
 */
class CacheCleanupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val cacheBytesFreed = clearCacheDir(applicationContext.cacheDir)
        val purgedJobs = PrintQueueRepository(applicationContext).purgeOldJobs(MAX_AGE_MS)
        PrintLogger.info(
            PrintLogger.TAG_QUEUE,
            "Weekly cache cleanup completed",
            "cacheBytesFreed" to cacheBytesFreed,
            "purgedJobs" to purgedJobs,
        )
        return Result.success()
    }

    private fun clearCacheDir(dir: File): Long {
        var freed = 0L
        dir.listFiles()?.forEach { file ->
            freed += if (file.isDirectory) sizeOf(file) else file.length()
            file.deleteRecursively()
        }
        return freed
    }

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    companion object {
        private const val WORK_NAME = "weekly_cache_cleanup"
        private val MAX_AGE_MS = TimeUnit.DAYS.toMillis(7)

        fun schedule(context: Context) {
            val request =
                PeriodicWorkRequestBuilder<CacheCleanupWorker>(7, TimeUnit.DAYS)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
