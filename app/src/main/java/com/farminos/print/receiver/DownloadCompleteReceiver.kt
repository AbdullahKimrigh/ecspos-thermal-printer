package com.farminos.print.receiver

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.farminos.print.logging.PrintLogger
import com.farminos.print.service.PrintForegroundService

class DownloadCompleteReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        PrintLogger.info(PrintLogger.TAG_WATCH, "System download completed")
        PrintForegroundService.start(context)
    }
}
