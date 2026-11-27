package com.farminos.print.queue

import android.content.Context
import com.farminos.print.logging.PrintLogger
import kotlinx.coroutines.flow.Flow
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
        startState: PrintJobState = PrintJobState.PENDING,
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
                state = startState.name,
            )
        val id = dao.insert(job)
        PrintLogger.info(
            PrintLogger.TAG_QUEUE,
            "Queue created",
            "jobId" to id,
            "printerId" to printerId,
            "path" to sourcePath,
            "state" to startState.name,
        )
        return id
    }

    /** Moves a job that is awaiting user confirmation in the preview screen into the actual print queue. */
    suspend fun confirmPreview(
        job: PrintJobEntity,
        printerId: String,
        copies: Int = job.copies,
    ) {
        dao.update(
            job.copy(
                printerId = printerId,
                copies = copies,
                state = PrintJobState.PENDING.name,
                retryCount = 0,
                errorMessage = null,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** Marks a job that has not started printing as cancelled and removes its stored PDF. */
    suspend fun cancel(job: PrintJobEntity) {
        updateState(job, PrintJobState.CANCELLED)
        File(job.sourcePath).takeIf { it.parentFile?.name == jobsDir.name }?.delete()
    }

    suspend fun deleteJob(job: PrintJobEntity) {
        File(job.sourcePath).takeIf { it.parentFile?.name == jobsDir.name }?.delete()
        dao.deleteById(job.id)
    }

    fun observeRecentJobs(): Flow<List<PrintJobEntity>> = dao.observeRecentJobs()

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

    suspend fun claimNextPending(): PrintJobEntity? {
        val job = getNextPending() ?: return null
        val claimed =
            job.copy(
                state = PrintJobState.RENDERING.name,
                updatedAt = System.currentTimeMillis(),
                errorMessage = null,
            )
        dao.update(claimed)
        return claimed
    }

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

    /** Deletes finished jobs (completed/failed/cancelled) older than [maxAgeMs], including their leftover files. */
    suspend fun purgeOldJobs(maxAgeMs: Long = 7 * 24 * 60 * 60 * 1000L): Int {
        val stale = dao.getOldTerminalJobs(System.currentTimeMillis() - maxAgeMs)
        stale.forEach { deleteJob(it) }
        return stale.size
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
