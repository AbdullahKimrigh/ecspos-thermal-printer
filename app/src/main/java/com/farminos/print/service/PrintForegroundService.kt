package com.farminos.print.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.farminos.print.PrintActivity
import com.farminos.print.R
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintQueueProcessor
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.settingsDataStore
import com.farminos.print.watcher.PdfDownloadWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class PrintForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var drainJob: Job? = null
    private lateinit var repository: PrintQueueRepository
    private lateinit var processor: PrintQueueProcessor
    private lateinit var connectionManager: BluetoothConnectionManager
    private var pdfWatcher: PdfDownloadWatcher? = null

    override fun onCreate() {
        super.onCreate()
        repository = PrintQueueRepository(this)
        connectionManager = BluetoothConnectionManager(this)
        processor = PrintQueueProcessor(this, repository, connectionManager)
        createNotificationChannel()
        PrintLogger.info(PrintLogger.TAG_SERVICE, "Foreground service created")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DRAIN_QUEUE, null -> {
                startForegroundWithNotification()
                startQueueDrain()
                startWatcherIfEnabled()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        pdfWatcher?.stop()
        drainJob?.cancel()
        serviceScope.cancel()
        connectionManager.invalidateAll()
        PrintLogger.info(PrintLogger.TAG_SERVICE, "Foreground service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundWithNotification() {
        val notification = buildNotification("Print service active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startQueueDrain() {
        if (drainJob?.isActive == true) return
        drainJob =
            serviceScope.launch {
                PrintLogger.info(PrintLogger.TAG_QUEUE, "Queue drain started")
                while (isActive) {
                    val processed = processor.processNextJob()
                    if (!processed) {
                        kotlinx.coroutines.delay(2000)
                    }
                }
            }
    }

    private fun startWatcherIfEnabled() {
        serviceScope.launch {
            val settings: com.farminos.print.Settings = settingsDataStore.data.first()
            if (!settings.autoPrintEnabled || settings.defaultPrinter.isBlank()) {
                pdfWatcher?.stop()
                pdfWatcher = null
                return@launch
            }
            if (pdfWatcher == null) {
                pdfWatcher =
                    PdfDownloadWatcher(
                        context = this@PrintForegroundService,
                        repository = repository,
                        onNewJob = { ensureRunning() },
                    ).also { it.start() }
            }
        }
    }

    private fun ensureRunning() {
        updateNotification("Printing…")
        com.farminos.print.work.PrintQueueDrainWorker.enqueue(this)
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(content: String): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, PrintActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "Print Service",
                    NotificationManager.IMPORTANCE_LOW,
                )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_DRAIN_QUEUE = "com.farminos.print.action.DRAIN_QUEUE"
        const val ACTION_STOP = "com.farminos.print.action.STOP"
        private const val CHANNEL_ID = "print_service"
        private const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent =
                Intent(context, PrintForegroundService::class.java).apply {
                    action = ACTION_DRAIN_QUEUE
                }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, PrintForegroundService::class.java).apply {
                    action = ACTION_STOP
                },
            )
        }
    }
}
