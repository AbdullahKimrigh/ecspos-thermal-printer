package com.farminos.print.debug

import android.content.Context
import android.content.pm.ApplicationInfo
import com.farminos.print.DEFAULT_PRINTER_SETTINGS
import com.farminos.print.Driver
import com.farminos.print.Interface
import com.farminos.print.render.PaperPresets
import com.farminos.print.settingsDataStore
import com.farminos.print.service.PrintForegroundService
import kotlinx.coroutines.flow.first

object DebugPrinterSetup {
    const val DEBUG_PRINTER_ID = "debug-dummy-printer"

    suspend fun ensureIfDebug(context: Context) {
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            ensure(context)
        }
    }

    suspend fun ensure(context: Context) {
        context.settingsDataStore.updateData { current ->
            if (current.printersMap.containsKey(DEBUG_PRINTER_ID)) {
                val builder = current.toBuilder()
                if (builder.defaultPrinter.isBlank()) {
                    builder.defaultPrinter = DEBUG_PRINTER_ID
                }
                if (!builder.autoPrintEnabled) {
                    builder.autoPrintEnabled = true
                }
                return@updateData builder.build()
            }
            val printer =
                PaperPresets
                    .applyPreset(
                        PaperPresets.epsonTmP20Defaults(DEFAULT_PRINTER_SETTINGS.toBuilder()),
                        PaperPresets.MM58,
                    ).setDriver(Driver.DUMMY)
                    .setInterface(Interface.BLUETOOTH)
                    .setAddress(DEBUG_PRINTER_ID)
                    .setName("Debug Dummy Printer (emulator)")
                    .setEnabled(true)
                    .build()
            current
                .toBuilder()
                .putPrinters(DEBUG_PRINTER_ID, printer)
                .setDefaultPrinter(DEBUG_PRINTER_ID)
                .setAutoPrintEnabled(true)
                .build()
        }
        val settings = context.settingsDataStore.data.first()
        if (settings.defaultPrinter == DEBUG_PRINTER_ID) {
            PrintForegroundService.start(context)
        }
    }
}
