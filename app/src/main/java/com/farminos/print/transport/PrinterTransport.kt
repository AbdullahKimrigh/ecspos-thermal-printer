package com.farminos.print.transport

import android.content.Context
import com.farminos.print.Interface
import com.farminos.print.PrinterSettings
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.logging.PrintLogger
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** A raw byte pipe to a printer (Bluetooth SPP or TCP port 9100). */
interface PrinterTransport {
    val isConnected: Boolean

    fun write(bytes: ByteArray)

    /** Closes the connection unless it is pooled for keep-alive and [force] is false. */
    fun close(force: Boolean)
}

private class StreamTransport(
    private val output: OutputStream,
    private val connected: () -> Boolean,
    private val keepAlive: Boolean,
    private val onClose: () -> Unit,
) : PrinterTransport {
    override val isConnected: Boolean get() = connected()

    override fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }

    override fun close(force: Boolean) {
        if (keepAlive && !force) return
        onClose()
    }
}

object PrinterTransports {
    private const val DEFAULT_TCP_PORT = 9100
    private val tcpPool = ConcurrentHashMap<String, Socket>()

    fun open(
        context: Context,
        settings: PrinterSettings,
        connectionManager: BluetoothConnectionManager?,
    ): PrinterTransport =
        when (settings.`interface`) {
            Interface.BLUETOOTH -> openBluetooth(context, settings, connectionManager)
            Interface.TCP_IP -> openTcp(settings)
            else -> throw IllegalStateException("Unknown interface")
        }

    private fun openBluetooth(
        context: Context,
        settings: PrinterSettings,
        connectionManager: BluetoothConnectionManager?,
    ): PrinterTransport {
        val manager = connectionManager ?: BluetoothConnectionManager(context)
        val socket = manager.getRawConnection(settings)
        return StreamTransport(
            output = socket.outputStream,
            connected = { socket.isConnected },
            keepAlive = settings.keepAlive,
            onClose = { manager.invalidateRaw(settings.address) },
        )
    }

    private fun openTcp(settings: PrinterSettings): PrinterTransport {
        val key = settings.address
        var socket = if (settings.keepAlive) tcpPool[key] else null
        if (socket == null || socket.isClosed || !socket.isConnected) {
            socket?.let { runCatching { it.close() } }
            val parts = settings.address.split(":")
            val host = parts[0]
            val port = parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_TCP_PORT
            PrintLogger.info(PrintLogger.TAG_QUEUE, "Connecting raw TCP printer", "host" to host, "port" to port)
            socket =
                Socket().apply {
                    tcpNoDelay = true
                    keepAlive = true
                    connect(InetSocketAddress(host, port), settings.connectTimeoutMs.coerceAtLeast(1000))
                }
            if (settings.keepAlive) tcpPool[key] = socket
        }
        val connected = socket
        return StreamTransport(
            output = connected.getOutputStream(),
            connected = { !connected.isClosed && connected.isConnected },
            keepAlive = settings.keepAlive,
            onClose = {
                tcpPool.remove(key, connected)
                runCatching { connected.close() }
            },
        )
    }
}
