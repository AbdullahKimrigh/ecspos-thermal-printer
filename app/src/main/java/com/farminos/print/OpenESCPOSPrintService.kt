package com.farminos.print

import android.app.Application
import android.content.pm.ApplicationInfo
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.citizen.port.android.BluetoothPort
import com.citizen.port.android.WiFiPort
import com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection
import com.dantsu.escposprinter.connection.tcp.TcpConnection
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.debug.DebugPrinterSetup
import com.farminos.print.receiver.BluetoothStateReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            appScope.launch {
                DebugPrinterSetup.ensureIfDebug(this@OpenESCPOSPrintService)
            }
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
