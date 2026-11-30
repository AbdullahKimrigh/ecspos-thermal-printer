package com.farminos.print.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import androidx.core.content.ContextCompat
import com.citizen.port.android.BluetoothPort
import com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection
import com.farminos.print.Interface
import com.farminos.print.PrinterSettings
import com.farminos.print.logging.PrintLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BluetoothConnectionManager(
    private val context: Context,
) {
    private val escPosSockets = ConcurrentHashMap<String, BluetoothConnection>()
    private val cpclSockets = ConcurrentHashMap<String, BluetoothPort>()
    private val rawSockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val printerLocks = ConcurrentHashMap<String, Mutex>()

    fun lockForPrinter(address: String): Mutex = printerLocks.getOrPut(address) { Mutex() }

    fun getEscPosConnection(settings: PrinterSettings): BluetoothConnection {
        require(settings.`interface` == Interface.BLUETOOTH) { "Not a Bluetooth printer" }
        val address = settings.address
        var socket = if (settings.keepAlive) escPosSockets[address] else null
        if (socket != null && socket.isConnected) {
            PrintLogger.debug(PrintLogger.TAG_BT, "Reusing ESC/POS connection", "address" to address)
            return socket
        }
        if (socket != null) {
            invalidateEscPos(address)
        }
        return connectEscPos(settings)
    }

    fun reconnectEscPos(settings: PrinterSettings): BluetoothConnection {
        invalidateEscPos(settings.address)
        return connectEscPos(settings)
    }

    fun getCpclConnection(settings: PrinterSettings): BluetoothPort {
        require(settings.`interface` == Interface.BLUETOOTH) { "Not a Bluetooth printer" }
        val address = settings.address
        var socket = if (settings.keepAlive) cpclSockets[address] else null
        if (socket != null && socket.isConnected) {
            PrintLogger.debug(PrintLogger.TAG_BT, "Reusing CPCL connection", "address" to address)
            return socket
        }
        if (socket != null) {
            invalidateCpcl(address)
        }
        return connectCpcl(settings)
    }

    private fun connectEscPos(settings: PrinterSettings): BluetoothConnection {
        val address = settings.address
        val timeoutMs = settings.connectTimeoutMs.coerceAtLeast(1000)
        val retries = settings.retryCount.coerceAtLeast(1)
        var lastError: Exception? = null
        repeat(retries) { attempt ->
            try {
                PrintLogger.info(
                    PrintLogger.TAG_BT,
                    "Connecting ESC/POS printer",
                    "address" to address,
                    "attempt" to attempt + 1,
                    "timeoutMs" to timeoutMs,
                )
                val bluetoothManager =
                    ContextCompat.getSystemService(context, BluetoothManager::class.java)
                        ?: throw IllegalStateException("BluetoothManager unavailable")
                val device = bluetoothManager.adapter.getRemoteDevice(address)
                val connection = BluetoothConnection(device)
                connection.connect()
                if (settings.keepAlive) {
                    escPosSockets[address] = connection
                }
                PrintLogger.info(PrintLogger.TAG_BT, "Connected", "address" to address)
                return connection
            } catch (exception: Exception) {
                lastError = exception
                PrintLogger.warn(
                    PrintLogger.TAG_BT,
                    "Connection attempt failed",
                    exception,
                    "address" to address,
                    "attempt" to attempt + 1,
                )
                invalidateEscPos(address)
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Could not connect to printer $address")
    }

    private fun connectCpcl(settings: PrinterSettings): BluetoothPort {
        val address = settings.address
        val retries = settings.retryCount.coerceAtLeast(1)
        var lastError: Exception? = null
        repeat(retries) { attempt ->
            try {
                PrintLogger.info(
                    PrintLogger.TAG_BT,
                    "Connecting CPCL printer",
                    "address" to address,
                    "attempt" to attempt + 1,
                )
                val port = BluetoothPort.getInstance()
                port.connect(address)
                val deadline = System.currentTimeMillis() + settings.connectTimeoutMs.coerceAtLeast(1000)
                while (!port.isConnected && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100)
                }
                if (!port.isConnected) {
                    throw IllegalStateException("CPCL connection timed out for $address")
                }
                cpclSockets[address] = port
                PrintLogger.info(PrintLogger.TAG_BT, "Connected", "address" to address)
                return port
            } catch (exception: Exception) {
                lastError = exception
                PrintLogger.warn(
                    PrintLogger.TAG_BT,
                    "CPCL connection attempt failed",
                    exception,
                    "address" to address,
                    "attempt" to attempt + 1,
                )
                invalidateCpcl(address)
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Could not connect to printer $address")
    }

    /** Raw RFCOMM (Serial Port Profile) socket, used by the ZPL / TSPL / EPL / Star drivers. */
    fun getRawConnection(settings: PrinterSettings): BluetoothSocket {
        require(settings.`interface` == Interface.BLUETOOTH) { "Not a Bluetooth printer" }
        val address = settings.address
        val existing = if (settings.keepAlive) rawSockets[address] else null
        if (existing != null && existing.isConnected) {
            PrintLogger.debug(PrintLogger.TAG_BT, "Reusing raw connection", "address" to address)
            return existing
        }
        if (existing != null) invalidateRaw(address)
        return connectRaw(settings)
    }

    @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is requested by PrintActivity before printers are listed
    private fun connectRaw(settings: PrinterSettings): BluetoothSocket {
        val address = settings.address
        val retries = settings.retryCount.coerceAtLeast(1)
        var lastError: Exception? = null
        repeat(retries) { attempt ->
            var socket: BluetoothSocket? = null
            try {
                PrintLogger.info(
                    PrintLogger.TAG_BT,
                    "Connecting raw SPP printer",
                    "address" to address,
                    "attempt" to attempt + 1,
                )
                val bluetoothManager =
                    ContextCompat.getSystemService(context, BluetoothManager::class.java)
                        ?: throw IllegalStateException("BluetoothManager unavailable")
                val adapter = bluetoothManager.adapter
                runCatching { adapter.cancelDiscovery() }
                val device = adapter.getRemoteDevice(address)
                // Some cheap label printers only accept insecure RFCOMM; try secure first.
                socket =
                    if (attempt % 2 == 0) {
                        device.createRfcommSocketToServiceRecord(SPP_UUID)
                    } else {
                        device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                    }
                socket.connect()
                rawSockets[address] = socket
                PrintLogger.info(PrintLogger.TAG_BT, "Connected", "address" to address)
                return socket
            } catch (exception: Exception) {
                lastError = exception
                runCatching { socket?.close() }
                PrintLogger.warn(
                    PrintLogger.TAG_BT,
                    "Raw connection attempt failed",
                    exception,
                    "address" to address,
                    "attempt" to attempt + 1,
                )
                Thread.sleep(500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Could not connect to printer $address")
    }

    fun invalidateRaw(address: String) {
        rawSockets.remove(address)?.let { socket ->
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    fun healthCheckEscPos(connection: BluetoothConnection): Boolean = connection.isConnected

    fun invalidateEscPos(address: String) {
        escPosSockets.remove(address)?.let { socket ->
            try {
                socket.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun invalidateCpcl(address: String) {
        cpclSockets.remove(address)?.let { socket ->
            try {
                if (socket.isConnected) socket.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun invalidateAll() {
        escPosSockets.keys.toList().forEach { invalidateEscPos(it) }
        cpclSockets.keys.toList().forEach { invalidateCpcl(it) }
        rawSockets.keys.toList().forEach { invalidateRaw(it) }
    }

    companion object {
        /** Standard Serial Port Profile UUID used by Bluetooth printers. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    suspend fun <T> withPrinterLock(
        address: String,
        block: suspend () -> T,
    ): T = lockForPrinter(address).withLock { block() }
}
