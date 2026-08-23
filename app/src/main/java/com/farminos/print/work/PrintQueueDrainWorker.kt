package com.farminos.print.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintQueueProcessor
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.service.PrintForegroundService

class PrintQueueDrainWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        PrintLogger.info(PrintLogger.TAG_QUEUE, "WorkManager drain started")
        PrintForegroundService.start(applicationContext)
        val repository = PrintQueueRepository(applicationContext)
        val connectionManager = BluetoothConnectionManager(applicationContext)
        val processor = PrintQueueProcessor(applicationContext, repository, connectionManager)
        var processedCount = 0
        while (processor.processNextJob()) {
            processedCount++
            if (processedCount > 50) break
        }
        repository.purgeOldCompleted()
        PrintLogger.info(PrintLogger.TAG_QUEUE, "WorkManager drain finished", "processed" to processedCount)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "print_queue_drain"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PrintQueueDrainWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
