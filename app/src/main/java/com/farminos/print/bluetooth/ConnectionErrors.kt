package com.farminos.print.bluetooth

fun isPrinterConnectionError(error: Throwable): Boolean {
    val text = buildString {
        append(error.message.orEmpty())
        append(' ')
        append(error.toString())
        error.cause?.message?.let {
            append(' ')
            append(it)
        }
    }.lowercase()
    return text.contains("broken pipe") ||
        text.contains("epipe") ||
        text.contains("econnreset") ||
        text.contains("connection reset") ||
        text.contains("socket closed") ||
        text.contains("socket is closed") ||
        text.contains("not connected") ||
        text.contains("read failed") ||
        text.contains("write failed") ||
        text.contains("bt socket closed")
}

fun userFacingPrintError(error: Throwable): String {
    if (isPrinterConnectionError(error)) {
        return "Printer disconnected. Reconnecting…"
    }
    return error.message?.takeIf { it.isNotBlank() } ?: "Print failed"
}
