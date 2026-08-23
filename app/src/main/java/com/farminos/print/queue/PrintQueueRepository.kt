package com.farminos.print.queue

import android.content.Context
import com.farminos.print.logging.PrintLogger
import java.io.File
import java.security.MessageDigest

class PrintQueueRepository(
    context: Context,
) {
    private val dao = PrintDatabase.get(context).printJobDao()
    private val jobsDir = File(context.filesDir, "print_jobs").apply { mkdirs() }

    fun jobsDirectory(): File = jobsDir

    suspend fun enqueue(
        sourcePath: String,
        printerId: String,
        copies: Int = 1,
        paperWidthMm: Int = 0,
        sourceUri: String? = null,
        maxRetries: Int = 3,
        contentHash: String? = null,
    ): Long {
        val hash = contentHash ?: hashFile(sourcePath)
        if (hash != null) {
            val existing = dao.findActiveByHash(hash)
            if (existing != null) {
                PrintLogger.info(
                    PrintLogger.TAG_QUEUE,
                    "Duplicate job skipped",
                    "hash" to hash,
                    "existingId" to existing.id,
                )
                return existing.id
            }
        }
        val job =
            PrintJobEntity(
                sourcePath = sourcePath,
                sourceUri = sourceUri,
                printerId = printerId,
                copies = copies,
                paperWidthMm = paperWidthMm,
                maxRetries = maxRetries,
                contentHash = hash,
            )
        val id = dao.insert(job)
        PrintLogger.info(
            PrintLogger.TAG_QUEUE,
            "Queue created",
            "jobId" to id,
            "printerId" to printerId,
            "path" to sourcePath,
        )
        return id
    }

    suspend fun copyToJobStorage(
        source: File,
        jobId: Long,
    ): File {
        val target = File(jobsDir, "job_$jobId.pdf")
        source.copyTo(target, overwrite = true)
        return target
    }

    suspend fun getNextPending(): PrintJobEntity? =
        dao.getNextJob(
            listOf(
                PrintJobState.PENDING.name,
                PrintJobState.RETRYING.name,
            ),
        )

    suspend fun updateState(
        job: PrintJobEntity,
        state: PrintJobState,
        error: String? = null,
    ) {
        dao.update(
            job.copy(
                state = state.name,
                updatedAt = System.currentTimeMillis(),
                errorMessage = error,
            ),
        )
        PrintLogger.info(
            PrintLogger.TAG_QUEUE,
            "Job state updated",
            "jobId" to job.id,
            "state" to state.name,
            "error" to error,
        )
    }

    suspend fun markRetry(job: PrintJobEntity): PrintJobEntity {
        val updated =
            job.copy(
                state = PrintJobState.RETRYING.name,
                retryCount = job.retryCount + 1,
                updatedAt = System.currentTimeMillis(),
            )
        dao.update(updated)
        return updated
    }

    suspend fun markFailed(
        job: PrintJobEntity,
        error: String,
    ) {
        updateState(job, PrintJobState.FAILED, error)
    }

    suspend fun markCompleted(job: PrintJobEntity) {
        updateState(job, PrintJobState.COMPLETED)
        File(job.sourcePath).takeIf { it.parentFile?.name == jobsDir.name }?.delete()
    }

    suspend fun getById(id: Long): PrintJobEntity? = dao.getById(id)

    suspend fun waitForCompletion(
        jobId: Long,
        timeoutMs: Long = 120_000L,
    ): PrintJobEntity? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val job = dao.getById(jobId) ?: return null
            when (job.state) {
                PrintJobState.COMPLETED.name -> return job
                PrintJobState.FAILED.name, PrintJobState.CANCELLED.name -> return job
            }
            kotlinx.coroutines.delay(300)
        }
        return dao.getById(jobId)
    }

    suspend fun purgeOldCompleted(maxAgeMs: Long = 7 * 24 * 60 * 60 * 1000L) {
        dao.purgeCompleted(System.currentTimeMillis() - maxAgeMs)
    }

    fun hashFile(path: String): String? {
        val file = File(path)
        if (!file.exists()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } > 0) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
