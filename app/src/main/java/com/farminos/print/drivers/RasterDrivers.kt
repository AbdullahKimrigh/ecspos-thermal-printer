package com.farminos.print.drivers

import android.content.Context
import android.graphics.Bitmap
import com.farminos.print.PrinterDriver
import com.farminos.print.PrinterSettings
import com.farminos.print.bluetooth.BluetoothConnectionManager
import com.farminos.print.bluetooth.isPrinterConnectionError
import com.farminos.print.cmToDots
import com.farminos.print.logging.PrintLogger
import com.farminos.print.pixelsToCm
import com.farminos.print.render.MonoBitmap
import com.farminos.print.render.PdfRendererPipeline
import com.farminos.print.render.ThermalPdfConverter
import com.farminos.print.transport.PrinterTransport
import com.farminos.print.transport.PrinterTransports

/**
 * Base for printer languages that take the page as one raster graphic over a raw byte
 * connection. Subclasses only turn the final 1-bit page into bytes.
 */
abstract class RasterPrinterDriver(
    private val context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : PrinterDriver(context, settings, connectionManager) {
    private var transport: PrinterTransport = PrinterTransports.open(context, settings, connectionManager)

    protected abstract val logTag: String

    protected abstract fun encode(image: MonoBitmap): ByteArray

    override fun printBitmap(bitmap: Bitmap) {
        val image = ThermalPdfConverter.toMonoBitmap(bitmap, PdfRendererPipeline.monoMode(settings))
        val job = encode(image)
        var attempt = 0
        while (true) {
            try {
                send(job, image.height)
                return
            } catch (exception: Exception) {
                if (!isPrinterConnectionError(exception) || attempt >= 1) {
                    disconnect(true)
                    throw exception
                }
                attempt++
                PrintLogger.warn(logTag, "Broken connection, reconnecting", exception)
                transport.close(true)
                Thread.sleep(250)
                transport = PrinterTransports.open(context, settings, connectionManager)
            }
        }
    }

    /** Writes in chunks, pacing by the paper length each chunk represents (speed limit). */
    private fun send(
        job: ByteArray,
        heightPx: Int,
    ) {
        val chunkSize = CHUNK_BYTES
        val totalCm = pixelsToCm(heightPx, settings.dpi.coerceAtLeast(1))
        var offset = 0
        while (offset < job.size) {
            val end = minOf(job.size, offset + chunkSize)
            transport.write(job.copyOfRange(offset, end))
            delayForLength(totalCm * (end - offset) / job.size)
            offset = end
        }
        if (settings.cut && settings.cutDelay > 0) {
            Thread.sleep((settings.cutDelay * 1000).toLong())
            lastTime = System.currentTimeMillis()
        }
    }

    override fun disconnect(force: Boolean) {
        transport.close(force)
    }

    /** Paper width in mm from the 58/80 preset, or the configured width. */
    protected fun paperWidthMm(): Float = if (settings.paperWidthMm > 0) settings.paperWidthMm.toFloat() else settings.width * 10f

    /** Label length in dots: the configured label height on gap media, the image itself on continuous media. */
    protected fun labelHeightDots(image: MonoBitmap): Int =
        if (settings.labelGapMm > 0f && settings.height > 0f) {
            cmToDots(settings.height, settings.dpi.coerceAtLeast(1))
        } else {
            image.height
        }

    protected fun mmToDots(mm: Float): Int = cmToDots(mm / 10f, settings.dpi.coerceAtLeast(1))

    companion object {
        private const val CHUNK_BYTES = 4096
    }
}

class ZplDriver(
    context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : RasterPrinterDriver(context, settings, connectionManager) {
    override val logTag = "ZPL"

    override fun encode(image: MonoBitmap): ByteArray = ZplEncoder.encode(image, settings.printDensity.coerceIn(0, 30))
}

class TsplDriver(
    context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : RasterPrinterDriver(context, settings, connectionManager) {
    override val logTag = "TSPL"

    override fun encode(image: MonoBitmap): ByteArray {
        val dpi = settings.dpi.coerceAtLeast(1)
        val heightMm = labelHeightDots(image) * 25.4f / dpi
        return TsplEncoder.encode(
            image = image,
            widthMm = paperWidthMm(),
            heightMm = (Math.round(heightMm * 10f) / 10f).coerceAtLeast(1f),
            gapMm = settings.labelGapMm.coerceAtLeast(0f),
            density = settings.printDensity.coerceIn(0, 15),
        )
    }
}

class EplDriver(
    context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : RasterPrinterDriver(context, settings, connectionManager) {
    override val logTag = "EPL"

    override fun encode(image: MonoBitmap): ByteArray =
        EplEncoder.encode(
            image = image,
            labelHeightDots = labelHeightDots(image),
            gapDots = mmToDots(settings.labelGapMm.coerceAtLeast(0f)),
            density = settings.printDensity.coerceIn(0, 15),
        )
}

class StarDriver(
    context: Context,
    settings: PrinterSettings,
    connectionManager: BluetoothConnectionManager? = null,
) : RasterPrinterDriver(context, settings, connectionManager) {
    override val logTag = "STAR"

    override fun encode(image: MonoBitmap): ByteArray = StarEncoder.encode(image, settings.cut)
}
