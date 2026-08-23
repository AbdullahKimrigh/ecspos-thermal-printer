package com.farminos.print.logging

import android.util.Log

object PrintLogger {
    const val TAG_QUEUE = "PrintQueue"
    const val TAG_RENDER = "PdfRender"
    const val TAG_BT = "BtConn"
    const val TAG_ESCPOS = "EscPos"
    const val TAG_WATCH = "PdfWatch"
    const val TAG_SERVICE = "PrintService"

    fun info(
        tag: String,
        message: String,
        vararg extras: Pair<String, Any?>,
    ) {
        Log.i(tag, format(message, extras))
    }

    fun debug(
        tag: String,
        message: String,
        vararg extras: Pair<String, Any?>,
    ) {
        Log.d(tag, format(message, extras))
    }

    fun warn(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        vararg extras: Pair<String, Any?>,
    ) {
        Log.w(tag, format(message, extras), throwable)
    }

    fun error(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        vararg extras: Pair<String, Any?>,
    ) {
        Log.e(tag, format(message, extras), throwable)
    }

    private fun format(
        message: String,
        extras: Array<out Pair<String, Any?>>,
    ): String {
        if (extras.isEmpty()) return message
        val details =
            extras.joinToString(", ") { (key, value) ->
                "$key=$value"
            }
        return "$message | $details"
    }
}
