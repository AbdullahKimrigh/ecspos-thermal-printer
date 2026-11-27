package com.farminos.print.drivers

import com.farminos.print.render.MonoBitmap
import java.io.ByteArrayOutputStream

/*
 * Byte-level encoders for printer languages that receive the page as one raster graphic.
 * Each takes the final 1-bit page and returns the complete job for that page.
 *
 * Polarity: ZPL ^GF and StarPRNT raster use bit 1 = black; TSPL BITMAP and EPL2 GW use
 * bit 0 = black, so their data is inverted.
 */

private fun ByteArrayOutputStream.ascii(text: String) = write(text.toByteArray(Charsets.US_ASCII))

/** Zebra ZPL II: one ^GFA graphic field, ASCII hex with standard row compression. */
object ZplEncoder {
    private val HEX = "0123456789ABCDEF".toCharArray()

    /**
     * @param darkness 0 = printer default, otherwise 1..30 (sent as ~SD).
     */
    fun encode(
        image: MonoBitmap,
        darkness: Int = 0,
    ): ByteArray {
        val totalBytes = image.rowBytes * image.height
        val out = ByteArrayOutputStream(totalBytes * 2 + 64)
        if (darkness > 0) out.ascii("~SD%02d".format(darkness.coerceIn(1, 30)))
        out.ascii("^XA^LH0,0^PW${image.width}^LL${image.height}")
        out.ascii("^FO0,0^GFA,$totalBytes,$totalBytes,${image.rowBytes},")
        out.ascii(compressedHex(image))
        out.ascii("^FS^XZ")
        return out.toByteArray()
    }

    /**
     * ZPL ASCII-hex compression: ':' repeats the previous row, ',' fills the rest of the row
     * with zeros (white). Rows are otherwise written as plain uppercase hex.
     */
    fun compressedHex(image: MonoBitmap): String {
        val sb = StringBuilder(image.rowBytes * image.height * 2)
        var previous: ByteArray? = null
        for (y in 0 until image.height) {
            val row = image.row(y)
            if (previous != null && row.contentEquals(previous)) {
                sb.append(':')
                continue
            }
            var last = row.size - 1
            while (last >= 0 && row[last].toInt() == 0) last--
            if (last < 0) {
                sb.append(',')
            } else {
                for (i in 0..last) {
                    val v = row[i].toInt() and 0xFF
                    sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
                }
                if (last < row.size - 1) sb.append(',')
            }
            previous = row
        }
        return sb.toString()
    }
}

/** TSC TSPL / TSPL2 (TSC, Xprinter, many generic label printers). */
object TsplEncoder {
    /**
     * @param widthMm label/paper width.
     * @param heightMm label height (continuous media: the image height).
     * @param gapMm gap between labels, 0 for continuous media.
     * @param density 0 = printer default, otherwise 1..15.
     */
    fun encode(
        image: MonoBitmap,
        widthMm: Float,
        heightMm: Float,
        gapMm: Float,
        density: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream(image.data.size + 128)
        out.ascii("SIZE ${mm(widthMm)} mm,${mm(heightMm)} mm\r\n")
        out.ascii("GAP ${mm(gapMm)} mm,0 mm\r\n")
        out.ascii("DIRECTION 0,0\r\n")
        out.ascii("REFERENCE 0,0\r\n")
        if (density > 0) out.ascii("DENSITY ${density.coerceIn(1, 15)}\r\n")
        out.ascii("CLS\r\n")
        out.ascii("BITMAP 0,0,${image.rowBytes},${image.height},0,")
        out.write(image.invertedData())
        out.ascii("\r\nPRINT 1,1\r\n")
        return out.toByteArray()
    }

    private fun mm(value: Float): String =
        if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(java.util.Locale.US, value)
}

/** Eltron / Zebra EPL2. */
object EplEncoder {
    /**
     * @param labelHeightDots form length (continuous media: the image height).
     * @param gapDots gap between labels in dots, 0 for continuous media.
     * @param density 0 = printer default, otherwise 1..15.
     */
    fun encode(
        image: MonoBitmap,
        labelHeightDots: Int,
        gapDots: Int,
        density: Int = 0,
    ): ByteArray {
        val out = ByteArrayOutputStream(image.data.size + 96)
        out.ascii("\r\nN\r\n")
        out.ascii("q${image.rowBytes * 8}\r\n")
        out.ascii("Q$labelHeightDots,$gapDots\r\n")
        if (density > 0) out.ascii("D${density.coerceIn(1, 15)}\r\n")
        out.ascii("GW0,0,${image.rowBytes},${image.height},")
        out.write(image.invertedData())
        out.ascii("\r\nP1\r\n")
        return out.toByteArray()
    }
}

/** Star Micronics StarPRNT / Star Line raster mode (TSP100, TSP143, mC-Print, SM-L…). */
object StarEncoder {
    private const val ESC = 0x1B

    fun encode(
        image: MonoBitmap,
        cut: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream(image.data.size + image.height * 3 + 32)
        out.write(byteArrayOf(ESC.toByte(), '@'.code.toByte())) // initialise
        out.write(byteArrayOf(ESC.toByte(), '*'.code.toByte(), 'r'.code.toByte(), 'A'.code.toByte())) // enter raster
        // continuous page length (0 = as long as the data)
        out.write(byteArrayOf(ESC.toByte(), '*'.code.toByte(), 'r'.code.toByte(), 'P'.code.toByte(), '0'.code.toByte(), 0))
        for (y in 0 until image.height) {
            val row = image.row(y)
            out.write('b'.code)
            out.write(row.size and 0xFF)
            out.write((row.size shr 8) and 0xFF)
            out.write(row)
        }
        out.write(byteArrayOf(ESC.toByte(), '*'.code.toByte(), 'r'.code.toByte(), 'B'.code.toByte())) // quit raster
        if (cut) {
            out.write(byteArrayOf(ESC.toByte(), 'd'.code.toByte(), 3)) // feed to cutter + partial cut
        } else {
            out.write(byteArrayOf('\n'.code.toByte(), '\n'.code.toByte(), '\n'.code.toByte()))
        }
        return out.toByteArray()
    }
}
