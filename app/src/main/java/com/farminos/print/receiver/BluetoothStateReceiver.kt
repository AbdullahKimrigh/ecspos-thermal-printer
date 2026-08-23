package com.farminos.print.receiver

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.farminos.print.OpenESCPOSPrintService
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.logging.PrintLogger

class BluetoothStateReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val device =
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                val address = device?.address
                if (address != null) {
                    PrintLogger.warn(
                        PrintLogger.TAG_BT,
                        "ACL disconnected",
                        null,
                        "address" to address,
                    )
                    val app = context.applicationContext as OpenESCPOSPrintService
                    app.connectionManager.invalidateEscPos(address)
                    app.connectionManager.invalidateCpcl(address)
                }
            }
            android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state =
                    intent.getIntExtra(
                        android.bluetooth.BluetoothAdapter.EXTRA_STATE,
                        android.bluetooth.BluetoothAdapter.ERROR,
                    )
                if (state == android.bluetooth.BluetoothAdapter.STATE_OFF) {
                    PrintLogger.warn(PrintLogger.TAG_BT, "Bluetooth adapter off — invalidating sockets")
                    (context.applicationContext as OpenESCPOSPrintService).connectionManager.invalidateAll()
                }
            }
        }
    }
}
