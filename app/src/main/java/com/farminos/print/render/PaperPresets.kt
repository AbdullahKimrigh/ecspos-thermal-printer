package com.farminos.print.render

import com.farminos.print.PrinterSettings

data class PaperPreset(
    val widthMm: Int,
    val widthCm: Float,
    val printableDotsAt203Dpi: Int,
    val label: String,
)

object PaperPresets {
    val MM58 =
        PaperPreset(
            widthMm = 58,
            widthCm = 5.8f,
            printableDotsAt203Dpi = 384,
            label = "58mm (Epson TM-P20II)",
        )

    val MM80 =
        PaperPreset(
            widthMm = 80,
            widthCm = 8.0f,
            printableDotsAt203Dpi = 576,
            label = "80mm",
        )

    val ALL = listOf(MM58, MM80)

    fun applyPreset(
        builder: PrinterSettings.Builder,
        preset: PaperPreset,
    ): PrinterSettings.Builder =
        builder
            .setPaperWidthMm(preset.widthMm)
            .setWidth(preset.widthCm)

    fun isEpsonMobile(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val normalized = name.uppercase()
        return normalized.contains("TM-P") ||
            normalized.contains("TM-P20") ||
            normalized.contains("TM-M") ||
            normalized.contains("EPSON")
    }

    fun epsonTmP20Defaults(builder: PrinterSettings.Builder): PrinterSettings.Builder =
        applyPreset(builder, MM58)
            .setKeepAlive(true)
            .setCut(false)
            .setChunkSize(128)
            .setAutoReconnect(true)
            .setRetryCount(3)
            .setConnectTimeoutMs(10000)
            .setDitherMode(com.farminos.print.DitherMode.THRESHOLD)
            .setDpi(203)
}
