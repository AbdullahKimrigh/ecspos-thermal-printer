package com.farminos.print

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrintAttributes.Margins
import android.print.PrintAttributes.Resolution
import android.print.PrintJobInfo
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.farminos.print.bluetooth.userFacingPrintError
import com.farminos.print.logging.PrintLogger
import com.farminos.print.queue.PrintJobState
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.service.PrintForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DecimalFormat

data class Printer(
    val address: String,
    val name: String,
)

class FarminOSPrinterDiscoverySession(
    private val context: FarminOSPrintService,
) : PrinterDiscoverySession() {
    private val scope = CoroutineScope(Dispatchers.Main)
    private var job: Job? = null

    private suspend fun settingsObserver() {
        context.settingsDataStore.data
            .map { settings: com.farminos.print.Settings ->
                val oldIds = printers.map { it.id }
                val newPrinters = listPrinters(settings)
                val newPrinterIds = newPrinters.map { it.info.id }
                oldIds.forEach {
                    if (!newPrinterIds.contains(it)) {
                        context.printersMap.remove(it)
                        removePrinters(listOf(it))
                    }
                }
                newPrinters.forEach {
                    context.printersMap[it.info.id] = it
                    addPrinters(listOf(it.info))
                }
            }.collect()
    }

    override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
        job =
            scope.launch {
                settingsObserver()
            }
    }

    private fun listBluetoothPrinters(settings: com.farminos.print.Settings): List<PrinterWithSettingsAndInfo> {
        if (ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return listOf()
        }
        val bluetoothAdapter = ContextCompat.getSystemService(context, BluetoothManager::class.java)?.adapter ?: return listOf()
        val printers =
            settings.printersMap
                .filterValues { it.enabled && it.`interface` == Interface.BLUETOOTH }
                .mapNotNull { (uuid, printerSettings) ->
                    val id = context.generatePrinterId(uuid)
                    val btPrinter = bluetoothAdapter.bondedDevices.find { it.address == uuid } ?: return@mapNotNull null
                    val address = btPrinter.address
                    val name = btPrinter.name
                    PrinterWithSettingsAndInfo(
                        printer = Printer(address = address, name = name),
                        settings = printerSettings,
                        info = buildPrinterInfo(id, name, printerSettings),
                        isDefault = uuid == settings.defaultPrinter,
                    )
                }.sortedBy { if (it.isDefault) 0 else 1 }
        return printers
    }

    private fun listNetworkPrinters(settings: com.farminos.print.Settings): List<PrinterWithSettingsAndInfo> {
        val printers =
            settings.printersMap
                .filterValues { it.enabled && it.`interface` == Interface.TCP_IP }
                .mapNotNull { (uuid, printerSettings) ->
                    val id = context.generatePrinterId(uuid)
                    val address = uuid
                    val name = printerSettings.name
                    PrinterWithSettingsAndInfo(
                        printer = Printer(address = address, name = name),
                        settings = printerSettings,
                        info = buildPrinterInfo(id, name, printerSettings),
                        isDefault = uuid == settings.defaultPrinter,
                    )
                }
        return printers
    }

    private fun listPrinters(settings: com.farminos.print.Settings): List<PrinterWithSettingsAndInfo> =
        (this.listBluetoothPrinters(settings) + this.listNetworkPrinters(settings)).sortedBy {
            if (it.isDefault) 0 else 1
        }

    override fun onStopPrinterDiscovery() {
        job?.cancel("Printer discovery stopped")
    }

    override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {}

    override fun onStartPrinterStateTracking(printerId: PrinterId) {}

    override fun onStopPrinterStateTracking(printerId: PrinterId) {}

    override fun onDestroy() {}
}

data class PrinterWithSettingsAndInfo(
    val printer: Printer,
    val settings: PrinterSettings,
    val info: PrinterInfo,
    val isDefault: Boolean,
)

fun buildPrinterInfo(
    id: PrinterId,
    name: String,
    settings: PrinterSettings,
): PrinterInfo {
    val dpi = settings.dpi.coerceAtLeast(1)
    val width = settings.width.coerceAtLeast(0.1f)
    val height = settings.height.coerceAtLeast(0.1f)
    val df = DecimalFormat("#.#")
    val mediaSizeLabel = "${df.format(width)}x${df.format(height)}cm"
    return PrinterInfo
        .Builder(id, if (name == "") "no name" else name, PrinterInfo.STATUS_IDLE)
        .setCapabilities(
            PrinterCapabilitiesInfo
                .Builder(id)
                .addMediaSize(
                    PrintAttributes.MediaSize(
                        mediaSizeLabel,
                        mediaSizeLabel,
                        cmToMils(width),
                        cmToMils(height),
                    ),
                    true,
                ).addResolution(
                    Resolution("${dpi}dpi", "${dpi}dpi", dpi, dpi),
                    true,
                ).setColorModes(
                    PrintAttributes.COLOR_MODE_MONOCHROME,
                    PrintAttributes.COLOR_MODE_MONOCHROME,
                ).setMinMargins(
                    Margins(
                        cmToMils(settings.marginLeft),
                        cmToMils(settings.marginTop),
                        cmToMils(settings.marginRight),
                        cmToMils(settings.marginBottom),
                    ),
                ).build(),
        ).build()
}

class FarminOSPrintService : PrintService() {
    val printersMap: MutableMap<PrinterId, PrinterWithSettingsAndInfo> = mutableMapOf()
    private lateinit var session: FarminOSPrinterDiscoverySession
    private val serviceScope = CoroutineScope(Dispatchers.IO)
    private val queueRepository by lazy { PrintQueueRepository(this) }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        session = FarminOSPrinterDiscoverySession(this)
        return session
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        serviceScope.launch {
            try {
                withContext(Dispatchers.Main) {
                    printJob.start()
                }
                val info =
                    withContext(Dispatchers.Main) {
                        printJob.info
                    }
                val document =
                    withContext(Dispatchers.Main) {
                        printJob.document.data
                    }
                val printerId = info.printerId?.localId ?: throw Exception("No printer id")
                val temp = copyToTmpFile(cacheDir, document!!.fileDescriptor)
                val pendingPath =
                    File(queueRepository.jobsDirectory(), "system_${System.currentTimeMillis()}.pdf")
                temp.file.copyTo(pendingPath, overwrite = true)
                deleteTmpFile(temp)
                val jobId =
                    queueRepository.enqueue(
                        sourcePath = pendingPath.absolutePath,
                        printerId = printerId,
                        copies = info.copies.coerceAtLeast(1),
                    )
                PrintLogger.info(PrintLogger.TAG_QUEUE, "System print job enqueued", "jobId" to jobId)
                PrintForegroundService.start(this@FarminOSPrintService)
                val result = queueRepository.waitForCompletion(jobId)
                withContext(Dispatchers.Main) {
                    when (result?.state) {
                        PrintJobState.COMPLETED.name -> printJob.complete()
                        else -> printJob.fail(result?.errorMessage ?: "Print failed")
                    }
                }
            } catch (exception: Exception) {
                PrintLogger.error(PrintLogger.TAG_QUEUE, "System print job failed", exception)
                withContext(Dispatchers.Main) {
                    printJob.fail(userFacingPrintError(exception))
                }
            }
        }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob?) {
        printJob?.cancel()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
