package com.farminos.print.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.farminos.print.logging.PrintLogger
import com.farminos.print.service.PrintForegroundService
import com.farminos.print.work.PrintQueueDrainWorker

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        PrintLogger.info(PrintLogger.TAG_SERVICE, "Boot completed — starting print service")
        PrintForegroundService.start(context)
        PrintQueueDrainWorker.enqueue(context)
    }
}
