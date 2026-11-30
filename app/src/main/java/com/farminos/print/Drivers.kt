package com.farminos.print

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.bluetooth.isPrinterConnectionError
import com.farminos.print.debug.DummyDriver
import com.farminos.print.drivers.EplDriver
import com.farminos.print.drivers.StarDriver
import com.farminos.print.drivers.TsplDriver
import com.farminos.print.drivers.ZplDriver
import com.farminos.print.logging.PrintLogger

// Closeable printer driver abstraction
abstract class PrinterDriver(
    context: Context,
    protected val settings: PrinterSettings,
    protected val connectionManager: BluetoothConnectionManager? = null,
) {
    protected var lastTime: Long? = null

    protected fun disconnectOnError(block: () -> Unit) {
        try {
            block()
        } catch (exception: Exception) {
            disconnect(true)
            throw exception
        }
    }

    protected fun delayForLength(cm: Float) {
        val now = System.currentTimeMillis()
        if (lastTime != null && settings.speedLimit > 0) {
            val elapsed = now - lastTime!!
            val duration = (cm / settings.speedLimit * 1000).toLong()
            Thread.sleep(Math.max(0, duration - elapsed))
        } else if (lastTime != null) {
            Thread.sleep(12)
        }
        lastTime = now
    }

    protected fun useDither(): Boolean = settings.ditherMode == DitherMode.DITHER

    protected fun chunkSizePx(): Int {
        val requested = settings.chunkSize.takeIf { it > 0 } ?: 192
        return (requested.coerceIn(24, 240) / 8) * 8
    }

    /**
     * Pure black/white version of [bitmap] (the same instance when it already is one, e.g. PDF
     * pages from PdfRendererPipeline). Drivers must never let a printer library dither again.
     */
    protected fun monochrome(bitmap: Bitmap): Bitmap =
        com.farminos.print.render.ThermalPdfConverter.ensureMonochrome(
            bitmap,
            com.farminos.print.render.PdfRendererPipeline
                .monoMode(settings),
        )

    abstract fun printBitmap(bitmap: Bitmap)

    abstract fun disconnect(force: Boolean = false)

    fun printDocument(document: ParcelFileDescriptor) {
        val pages = pdfToBitmaps(document, settings)
        try {
            pages.forEach { page ->
                val bitmap = if (settings.skipWhiteLinesAtPageEnd) bitmapCropWhiteEnd(page) else page
                printBitmap(bitmap)
                if (bitmap !== page) recycleBitmaps(page)
            }
        } finally {
            recycleBitmaps(*pages.toTypedArray())
        }
        document.close()
    }
}

class EscPosDriver(
    private var context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : PrinterDriver(context, settings, connectionManager) {
    private var commands: EscPosPrinterCommandsWrapper

    private fun getBluetoothSocket(settings: PrinterSettings): com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection {
        if (connectionManager != null) {
            return connectionManager.getEscPosConnection(settings)
        }
        val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
        var socket: com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection? = null
        if (settings.keepAlive) {
            socket = app.escPosBluetoothSockets[settings.address]
        }
        if (socket == null || !socket.isConnected) {
            if (socket != null) app.escPosBluetoothSockets.remove(settings.address)
            val bluetoothManager =
                androidx.core.content.ContextCompat.getSystemService(
                    context,
                    android.bluetooth.BluetoothManager::class.java,
                )!!
            val device = bluetoothManager.adapter.getRemoteDevice(settings.address)
            socket =
                com.dantsu.escposprinter.connection.bluetooth
                    .BluetoothConnection(device)
            if (settings.keepAlive) {
                app.escPosBluetoothSockets[settings.address] = socket
            }
        }
        return socket
    }

    private fun getTcpSocket(settings: PrinterSettings): com.dantsu.escposprinter.connection.tcp.TcpConnection {
        val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
        var socket: com.dantsu.escposprinter.connection.tcp.TcpConnection? = null
        if (settings.keepAlive) {
            socket = app.escPosTcpSockets[settings.name]
        }
        if (socket == null || !socket.isConnected) {
            if (socket != null) app.escPosTcpSockets.remove(settings.name)
            val addressAndPort = settings.address.split(":")
            socket =
                com.dantsu.escposprinter.connection.tcp.TcpConnection(
                    addressAndPort[0],
                    addressAndPort.getOrNull(1)?.toIntOrNull() ?: 9100,
                    settings.connectTimeoutMs.coerceAtLeast(1000),
                )
            app.escPosTcpSockets[settings.name] = socket
        }
        return socket
    }

    init {
        commands = openCommands()
        PrintLogger.info(PrintLogger.TAG_ESCPOS, "Driver initialized", "printer" to settings.name)
    }

    private fun openCommands(): EscPosPrinterCommandsWrapper {
        val socket =
            when (settings.`interface`) {
                Interface.BLUETOOTH -> getBluetoothSocket(settings)
                Interface.TCP_IP -> getTcpSocket(settings)
                else -> throw Exception("Unknown interface")
            }
        val wrapper = EscPosPrinterCommandsWrapper(socket)
        if (!socket.isConnected) {
            wrapper.connect()
        } else {
            runCatching { wrapper.connect() }
        }
        wrapper.reset()
        if (settings.printDensity > 0) {
            wrapper.setPrintDensity(settings.printDensity)
        }
        return wrapper
    }

    private fun reconnectCommands() {
        val manager = connectionManager
        if (manager != null && settings.`interface` == Interface.BLUETOOTH) {
            manager.reconnectEscPos(settings)
        } else if (settings.`interface` == Interface.BLUETOOTH) {
            val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
            app.escPosBluetoothSockets.remove(settings.address)
        } else {
            val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
            app.escPosTcpSockets.remove(settings.name)
        }
        Thread.sleep(250)
        commands = openCommands()
    }

    override fun printBitmap(bitmap: Bitmap) {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                printBitmapOnce(bitmap)
                return
            } catch (exception: Exception) {
                lastError = exception
                if (!isPrinterConnectionError(exception) || attempt == 2) {
                    throw exception
                }
                PrintLogger.warn(
                    PrintLogger.TAG_ESCPOS,
                    "Broken connection, reconnecting",
                    exception,
                    "attempt" to attempt + 1,
                )
                reconnectCommands()
            }
        }
        throw lastError ?: IllegalStateException("Print failed")
    }

    private fun printBitmapOnce(bitmap: Bitmap) {
        val mono = monochrome(bitmap)
        val prepared =
            com.farminos.print.render.ThermalPdfConverter
                .padWidthToByte(mono)
        val heightPx = chunkSizePx()
        try {
            for (slice in bitmapSlices(prepared, heightPx)) {
                try {
                    // The page is already 1-bit for its full height; dithering here would work
                    // per slice and leave seams, so DantSu only packs the bits.
                    commands.printImage(
                        com.dantsu.escposprinter.EscPosPrinterCommands
                            .bitmapToBytes(slice, false),
                    )
                    delayForLength(pixelsToCm(slice.height, settings.dpi))
                } finally {
                    if (slice !== prepared) recycleBitmaps(slice)
                }
            }
            commands.feedPaper(32)
        } finally {
            if (prepared !== bitmap) recycleBitmaps(prepared)
            if (mono !== bitmap && mono !== prepared) recycleBitmaps(mono)
        }
        if (settings.cut) {
            commands.cutPaper()
            if (settings.cutDelay > 0) {
                Thread.sleep((settings.cutDelay * 1000).toLong())
                lastTime = System.currentTimeMillis()
            }
        }
    }

    override fun disconnect(force: Boolean) {
        if (settings.keepAlive && !force) return
        Thread.sleep(200)
        try {
            commands.disconnect()
        } finally {
            if (connectionManager != null && settings.`interface` == Interface.BLUETOOTH) {
                if (force || !settings.keepAlive) {
                    connectionManager.invalidateEscPos(settings.address)
                }
            } else {
                val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
                when (settings.`interface`) {
                    Interface.BLUETOOTH -> app.escPosBluetoothSockets.remove(settings.address)
                    Interface.TCP_IP -> app.escPosTcpSockets.remove(settings.name)
                    else -> throw Exception("Unknown interface")
                }
            }
        }
    }
}

private class EscPosPrinterCommandsWrapper(
    socket: com.dantsu.escposprinter.connection.DeviceConnection,
) {
    private val commands = com.dantsu.escposprinter.EscPosPrinterCommands(socket)

    fun connect() = commands.connect()

    fun reset() = commands.reset()

    fun printImage(bytes: ByteArray) = commands.printImage(bytes)

    fun feedPaper(dots: Int) {
        commands.feedPaper(dots)
    }

    fun cutPaper() = commands.cutPaper()

    fun disconnect() = commands.disconnect()

    fun setPrintDensity(density: Int) {
        // Density tuning is printer-specific; reserved for future ESC/POS extensions.
    }
}

class CpclDriver(
    private var context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : PrinterDriver(context, settings, connectionManager) {
    private val socket: com.citizen.port.android.PortInterface
    private val requestHandlerThread: Thread
    private val cpclPrinter: com.citizen.jpos.printer.CPCLPrinter

    private fun getBluetoothSocket(settings: PrinterSettings): com.citizen.port.android.BluetoothPort {
        if (connectionManager != null) {
            return connectionManager.getCpclConnection(settings)
        }
        val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
        var socket: com.citizen.port.android.BluetoothPort? = null
        if (settings.keepAlive) {
            socket = app.cpclBluetoothSockets[settings.address]
        }
        if (socket == null || !socket.isConnected) {
            socket =
                com.citizen.port.android.BluetoothPort
                    .getInstance()
            socket.connect(settings.address)
            app.cpclBluetoothSockets[settings.address] = socket
        }
        return socket!!
    }

    private fun getTcpSocket(settings: PrinterSettings): com.citizen.port.android.WiFiPort {
        val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
        var socket: com.citizen.port.android.WiFiPort? = null
        if (settings.keepAlive) {
            socket = app.cpclTcpSockets[settings.name]
        }
        if (socket == null || !socket.isConnected) {
            socket =
                com.citizen.port.android.WiFiPort
                    .getInstance()
            val addressAndPort = settings.address.split(":")
            socket.connect(addressAndPort[0], addressAndPort.getOrNull(1)?.toIntOrNull() ?: 9100)
            app.cpclTcpSockets[settings.name] = socket
        }
        return socket!!
    }

    private fun printerCheck() {
        val checkStatus = cpclPrinter.printerCheck(5000)
        if (checkStatus != com.citizen.jpos.command.CPCLConst.CMP_SUCCESS) {
            throw Exception("Printer check failed: $checkStatus, please try again")
        }
        val status = cpclPrinter.status()
        if (status != com.citizen.jpos.command.CPCLConst.CMP_SUCCESS) {
            throw Exception("Printer status failed: $status, please try again")
        }
    }

    init {
        socket =
            when (settings.`interface`) {
                Interface.BLUETOOTH -> getBluetoothSocket(settings)
                Interface.TCP_IP -> getTcpSocket(settings)
                else -> throw Exception("Unknown interface")
            }
        while (!socket.isConnected) {
            Thread.sleep(100)
        }
        requestHandlerThread =
            Thread(
                com.citizen.request.android
                    .RequestHandler(),
            )
        requestHandlerThread.start()
        cpclPrinter =
            com.citizen.jpos.printer
                .CPCLPrinter()
        disconnectOnError {
            printerCheck()
        }
    }

    override fun printBitmap(bitmap: Bitmap) {
        delayForLength(0F)
        disconnectOnError {
            cpclPrinter.setForm(0, settings.dpi, settings.dpi, (settings.height * 100).toInt(), 1)
            cpclPrinter.setMedia(com.citizen.jpos.command.CPCLConst.CMP_CPCL_LABEL)
        }
        val tileSize = 36
        val mono = monochrome(bitmap)
        val tiles = bitmapNonEmptyTiles(mono, tileSize).toList()
        try {
            tiles.forEach {
                val tileBitmap = Bitmap.createBitmap(mono, it.x, it.y, it.width, it.height)
                disconnectOnError {
                    cpclPrinter.printBitmap(tileBitmap, it.x, it.y)
                }
                if (tileBitmap !== mono) tileBitmap.recycle()
            }
        } finally {
            if (mono !== bitmap) recycleBitmaps(mono)
        }
        disconnectOnError {
            cpclPrinter.printForm()
        }
        delayForLength(settings.height)
    }

    override fun disconnect(force: Boolean) {
        if (requestHandlerThread.isAlive) {
            requestHandlerThread.interrupt()
        }
        if (settings.keepAlive && !force) return
        if (socket.isConnected) {
            socket.disconnect()
        }
        if (connectionManager != null && settings.`interface` == Interface.BLUETOOTH) {
            if (force || !settings.keepAlive) {
                connectionManager.invalidateCpcl(settings.address)
            }
        } else {
            val app: OpenESCPOSPrintService = context.applicationContext as OpenESCPOSPrintService
            when (settings.`interface`) {
                Interface.BLUETOOTH -> app.cpclBluetoothSockets.remove(settings.address)
                Interface.TCP_IP -> app.cpclTcpSockets.remove(settings.name)
                else -> throw Exception("Unknown interface")
            }
        }
    }
}

fun createDriver(
    ctx: Context,
    printerSettings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
): PrinterDriver {
    val driverClass =
        when (printerSettings.driver) {
            Driver.ESC_POS -> ::EscPosDriver
            Driver.CPCL -> ::CpclDriver
            Driver.DUMMY -> { ctx, settings, _ -> DummyDriver(ctx, settings) }
            Driver.ZPL -> ::ZplDriver
            Driver.TSPL -> ::TsplDriver
            Driver.EPL -> ::EplDriver
            Driver.STAR -> ::StarDriver
            else -> throw Exception("Unrecognized driver in settings")
        }
    return driverClass(ctx, printerSettings, connectionManager)
}
