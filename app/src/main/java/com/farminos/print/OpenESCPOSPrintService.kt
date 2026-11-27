package com.farminos.print

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.os.Build
import com.citizen.port.android.BluetoothPort
import com.citizen.port.android.WiFiPort
import com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection
import com.dantsu.escposprinter.connection.tcp.TcpConnection
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.debug.DebugPrinterSetup
import com.farminos.print.receiver.BluetoothStateReceiver
import com.farminos.print.render.PaperPresets
import com.farminos.print.service.PrintForegroundService
import com.farminos.print.settingsDataStore
import com.farminos.print.work.CacheCleanupWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class OpenESCPOSPrintService : Application() {
    val escPosBluetoothSockets: MutableMap<String, BluetoothConnection> = mutableMapOf()
    val escPosTcpSockets: MutableMap<String, TcpConnection> = mutableMapOf()
    val cpclBluetoothSockets: MutableMap<String, BluetoothPort> = mutableMapOf()
    val cpclTcpSockets: MutableMap<String, WiFiPort> = mutableMapOf()
    lateinit var connectionManager: BluetoothConnectionManager
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        connectionManager = BluetoothConnectionManager(this)
        registerBluetoothReceivers()
        CacheCleanupWorker.schedule(this)
        appScope.launch {
            migratePrinterDefaults()
            val settings = settingsDataStore.data.first()
            if ((settings.autoPrintEnabled && settings.defaultPrinter.isNotBlank()) || settings.apiEnabled) {
                PrintForegroundService.start(this@OpenESCPOSPrintService)
            }
            if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                DebugPrinterSetup.ensureIfDebug(this@OpenESCPOSPrintService)
            }
        }
    }

    private suspend fun migratePrinterDefaults() {
        settingsDataStore.updateData { current ->
            var changed = false
            val builder = current.toBuilder()
            current.printersMap.forEach { (id, printer) ->
                val printerBuilder = printer.toBuilder()
                var printerChanged = false
                if (printer.speedLimit == 2.0f) {
                    printerBuilder.speedLimit = 0f
                    printerChanged = true
                }
                if (PaperPresets.isEpsonMobile(printer.name) && !printer.keepAlive) {
                    printerBuilder.keepAlive = true
                    printerChanged = true
                }
                if (printer.paperWidthMm == 0) {
                    when {
                        printer.width in 5.4f..6.2f -> {
                            printerBuilder.paperWidthMm = 58
                            printerChanged = true
                        }
                        printer.width in 7.5f..8.5f -> {
                            printerBuilder.paperWidthMm = 80
                            printerChanged = true
                        }
                    }
                }
                if (printerChanged) {
                    builder.putPrinters(id, printerBuilder.build())
                    changed = true
                }
            }
            if (changed) builder.build() else current
        }
    }

    private fun registerBluetoothReceivers() {
        val receiver = BluetoothStateReceiver()
        val filter =
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }
}
