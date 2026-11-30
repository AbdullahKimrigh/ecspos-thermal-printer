package com.farminos.print

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Base64
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.dataStore
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.lifecycleScope
import com.farminos.print.OpenESCPOSPrintService
import com.farminos.print.debug.DebugPrinterSetup
import com.farminos.print.queue.PrintQueueRepository
import com.farminos.print.receiver.PrintPdfReceiver
import com.farminos.print.render.PaperPresets
import com.farminos.print.service.PrintForegroundService
import com.google.protobuf.InvalidProtocolBufferException
import com.izettle.html2bitmap.Html2Bitmap
import com.izettle.html2bitmap.Html2BitmapConfigurator
import com.izettle.html2bitmap.content.WebViewContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import android.provider.Settings as AndroidSettings

object SettingsSerializer : Serializer<Settings> {
    override val defaultValue: Settings = Settings.getDefaultInstance()

    override suspend fun readFrom(input: InputStream): Settings {
        try {
            return Settings.parseFrom(input)
        } catch (exception: InvalidProtocolBufferException) {
            throw CorruptionException("Cannot read proto.", exception)
        }
    }

    override suspend fun writeTo(
        t: Settings,
        output: OutputStream,
    ) = t.writeTo(output)
}

val Context.settingsDataStore: DataStore<Settings> by dataStore(
    fileName = "settings.pb",
    serializer = SettingsSerializer,
)

class PrintActivity : ComponentActivity() {
    private var pendingPdfUri: Uri? = null
    private val bluetoothBroadcastReceiver = BluetoothBroadcastReceiver(this)
    private val appCoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    val previewJobId: MutableStateFlow<Long?> = MutableStateFlow(null)

    fun confirmPreviewJob(
        job: com.farminos.print.queue.PrintJobEntity,
        printerId: String,
        onDone: () -> Unit,
    ) {
        appCoroutineScope.launch {
            val repository = PrintQueueRepository(this@PrintActivity)
            repository.confirmPreview(job, printerId)
            PrintForegroundService.start(this@PrintActivity)
            runOnUiThread { onDone() }
        }
    }

    fun deletePreviewJob(
        job: com.farminos.print.queue.PrintJobEntity,
        onDone: () -> Unit,
    ) {
        appCoroutineScope.launch {
            PrintQueueRepository(this@PrintActivity).deleteJob(job)
            runOnUiThread { onDone() }
        }
    }

    private val activityResultLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) {
            updatePrintersList()
        }
    private val requestPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions(),
        ) {
            updatePrintersList()
            maybeStartBackgroundService()
        }
    private val downloadsTreeLauncher =
        registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                updateGlobalSetting { it.setDownloadsTreeUri(uri.toString()) }
                maybeStartBackgroundService()
            }
        }
    var bluetoothAllowed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    var bluetoothEnabled: MutableStateFlow<Boolean> = MutableStateFlow(false)

    fun updateDefaultPrinter(address: String) {
        appCoroutineScope.launch {
            this@PrintActivity.settingsDataStore.updateData { currentSettings ->
                currentSettings
                    .toBuilder()
                    .setDefaultPrinter(address)
                    .build()
            }
            maybeStartBackgroundService()
            retryPendingPdfPrint()
        }
    }

    fun updatePrinterSetting(
        uuid: String,
        updater: (ps: PrinterSettings.Builder) -> PrinterSettings.Builder,
    ) {
        appCoroutineScope.launch {
            this@PrintActivity.settingsDataStore.updateData { currentSettings ->
                val builder = currentSettings.toBuilder()
                val printerBuilder = (builder.printersMap[uuid] ?: PrinterSettings.getDefaultInstance()).toBuilder()
                builder.putPrinters(uuid, updater(printerBuilder).build())
                return@updateData builder.build()
            }
            retryPendingPdfPrint()
        }
    }

    fun addPrinterSetting() {
        appCoroutineScope.launch {
            this@PrintActivity.settingsDataStore.updateData { currentSettings ->
                val uuid = UUID.randomUUID().toString()
                val builder = currentSettings.toBuilder()
                builder.putPrinters(
                    uuid,
                    DEFAULT_PRINTER_SETTINGS.toBuilder().setInterface(Interface.TCP_IP).build(),
                )
                return@updateData builder.build()
            }
        }
    }

    fun deletePrinterSetting(uuid: String) {
        appCoroutineScope.launch {
            this@PrintActivity.settingsDataStore.updateData { currentSettings ->
                val builder = currentSettings.toBuilder()
                builder.removePrinters(uuid)
                if (uuid == builder.defaultPrinter) {
                    builder.defaultPrinter = ""
                }
                return@updateData builder.build()
            }
        }
    }

    fun updateGlobalSetting(updater: (Settings.Builder) -> Settings.Builder) {
        appCoroutineScope.launch {
            settingsDataStore.updateData { current ->
                updater(current.toBuilder()).build()
            }
            maybeStartBackgroundService()
        }
    }

    private fun maybeStartBackgroundService() {
        appCoroutineScope.launch {
            val settings: com.farminos.print.Settings = settingsDataStore.data.first()
            if ((settings.autoPrintEnabled && settings.defaultPrinter.isNotBlank()) || settings.apiEnabled) {
                PrintForegroundService.start(this@PrintActivity)
            }
        }
    }

    fun requestBatteryOptimizationExemption() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            val intent =
                Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = "package:$packageName".toUri()
                }
            startActivity(intent)
        }
    }

    fun printTestPage(uuid: String) {
        val pages = JSONArray()
        pages.put("<html><body><div style=\"font-size: 70vw; margin: 0 auto\">\uD83D\uDDA8️</div></body></html>")
        lifecycleScope.launch(Dispatchers.IO) {
            runOrToast {
                printHtml(pages, uuid)
            }
        }
    }

    private fun updatePrintersList() {
        val allowed =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ActivityCompat.checkSelfPermission(
                    this,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        bluetoothAllowed.update { allowed }
        if (!allowed) {
            return
        }
        val bluetoothManager =
            ContextCompat.getSystemService(this, BluetoothManager::class.java)
                ?: return
        val bluetoothAdapter = bluetoothManager.adapter ?: return
        bluetoothEnabled.update {
            bluetoothAdapter.isEnabled
        }
        lifecycleScope.launch {
            // List every paired Bluetooth device, not just ones the OS reports as class 1664
            // (major 0x600 IMAGING + minor 0x80 PRINTER) — many thermal printers misreport
            // their class, so filtering on it hides real printers from the picker.
            bluetoothAdapter.bondedDevices
                .forEach {
                    // Devices the OS or a name heuristic recognizes as a printer are enabled and
                    // may become the default automatically; other paired devices (headsets,
                    // phones, etc.) still show up in the list so the user can pick one manually
                    // if it turns out to be a printer that misreports its Bluetooth class.
                    val looksLikePrinter =
                        it.bluetoothClass.deviceClass == 1664 || PaperPresets.isEpsonMobile(it.name) || it.name.startsWith("CMP_")
                    this@PrintActivity.settingsDataStore.updateData { currentSettings ->
                        val settingsBuilder = currentSettings.toBuilder()
                        if (!currentSettings.printersMap.contains(it.address)) {
                            val printerBuilder =
                                if (PaperPresets.isEpsonMobile(it.name)) {
                                    PaperPresets.epsonTmP20Defaults(DEFAULT_PRINTER_SETTINGS.toBuilder())
                                } else if (it.name.startsWith("CMP_")) {
                                    DEFAULT_PRINTER_SETTINGS
                                        .toBuilder()
                                        .setDriver(Driver.CPCL)
                                        .setKeepAlive(true)
                                } else {
                                    DEFAULT_PRINTER_SETTINGS.toBuilder()
                                }
                            val newPrinter =
                                printerBuilder
                                    .setInterface(Interface.BLUETOOTH)
                                    .setAddress(it.address)
                                    .setName(it.name)
                                    .setEnabled(looksLikePrinter)
                                    .build()
                            settingsBuilder.putPrinters(it.address, newPrinter)
                            if (looksLikePrinter && settingsBuilder.defaultPrinter.isBlank()) {
                                settingsBuilder.defaultPrinter = it.address
                            }
                        }
                        return@updateData settingsBuilder.build()
                    }
                }
        }
    }

    fun setDirectPrintApiEnabled(enabled: Boolean) {
        appCoroutineScope.launch {
            if (enabled) {
                com.farminos.print.api.LocalPrintServer
                    .ensureToken(this@PrintActivity)
            }
            settingsDataStore.updateData { it.toBuilder().setApiEnabled(enabled).build() }
            maybeStartBackgroundService()
        }
    }

    fun regenerateDirectPrintToken() {
        appCoroutineScope.launch {
            settingsDataStore.updateData {
                it
                    .toBuilder()
                    .setApiToken(
                        com.farminos.print.api.AndroidPrintBackend
                            .generateToken(),
                    ).build()
            }
            showToast("New token created — update it in Odoo / your ERP")
        }
    }

    fun copyToClipboard(
        label: String,
        text: String,
    ) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        showToast("$label copied")
    }

    /** Calls this app's own /status endpoint, the same way the ERP would. */
    fun testDirectPrintApi() {
        appCoroutineScope.launch {
            val settings = settingsDataStore.data.first()
            val port =
                com.farminos.print.api.AndroidPrintBackend
                    .effectivePort(settings.apiPort)
            val message =
                try {
                    val connection =
                        java.net.URL("http://127.0.0.1:$port/printers").openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 3000
                    connection.readTimeout = 3000
                    connection.setRequestProperty("X-Print-Token", settings.apiToken)
                    val code = connection.responseCode
                    connection.disconnect()
                    when (code) {
                        200 ->
                            if (settings.defaultPrinter.isBlank()) {
                                "API is running, but no default printer is selected"
                            } else {
                                "API is running on port $port"
                            }
                        else -> "API answered HTTP $code"
                    }
                } catch (exception: Exception) {
                    "API not reachable on port $port: ${exception.message}"
                }
            showToast(message)
        }
    }

    private fun showToast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    private suspend fun runOrToast(block: suspend () -> Unit) {
        try {
            block()
        } catch (exception: Exception) {
            exception.printStackTrace()
            val message = exception.message ?: exception.toString()
            this@PrintActivity.runOnUiThread {
                Toast.makeText(this@PrintActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePrintersList()
        maybeStartBackgroundService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updatePrintersList()

        registerReceiver(
            bluetoothBroadcastReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
        )

        when {
            intent.action == ACTION_VIEW_JOB -> {
                val jobId = intent.getLongExtra(EXTRA_JOB_ID, -1L)
                if (jobId >= 0) previewJobId.value = jobId
                showMainUi()
            }
            isOdooTemplateIntent(intent) -> {
                handleOdooTemplate(intent)
            }
            isIncomingPdfIntent(intent) -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    val jobId =
                        runCatching { handleViewPdf(intent) }.getOrElse { exception ->
                            runOnUiThread {
                                Toast.makeText(this@PrintActivity, exception.message ?: "Print failed", Toast.LENGTH_LONG).show()
                            }
                            null
                        }
                    if (jobId != null) {
                        previewJobId.value = jobId
                        runOnUiThread { showMainUi() }
                    } else {
                        runOnUiThread { showSetupForPendingPdf(intent) }
                    }
                }
            }
            intent.action.equals(Intent.ACTION_SEND) && intent.type == "application/pdf" -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    val jobId = runCatching { handleSendPdf(intent) }.getOrNull()
                    if (jobId != null) {
                        previewJobId.value = jobId
                        runOnUiThread { showMainUi() }
                    } else {
                        runOnUiThread { showSetupForPendingPdf(intent) }
                    }
                }
            }
            intent.action.equals(Intent.ACTION_SEND) && intent.type?.startsWith("image/") == true -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    handleSendImage(intent)
                    finish()
                }
            }
            intent.action.equals(Intent.ACTION_SEND_MULTIPLE) && intent.type?.startsWith("image/") == true -> {
                lifecycleScope.launch(Dispatchers.IO) {
                    handleSendMultipleImages(intent)
                    finish()
                }
            }
            else -> {
                showMainUi()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_VIEW_JOB) {
            val jobId = intent.getLongExtra(EXTRA_JOB_ID, -1L)
            if (jobId >= 0) previewJobId.value = jobId
        }
    }

    private fun showMainUi() {
        setContent {
            val jobId by previewJobId.collectAsState()
            Box(Modifier.safeDrawingPadding()) {
                if (jobId != null) {
                    PreviewScreen(
                        context = this@PrintActivity,
                        jobId = jobId!!,
                        onClose = { previewJobId.value = null },
                    )
                } else {
                    SettingsScreen(context = this@PrintActivity)
                }
            }
        }
        appCoroutineScope.launch {
            PreviewSignal.newJob.collect { jobId ->
                runOnUiThread { previewJobId.value = jobId }
            }
        }
    }

    private suspend fun handleSendPdf(intent: Intent): Long? {
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        return if (uri != null) enqueuePdfUri(uri) else null
    }

    private suspend fun handleViewPdf(intent: Intent): Long? {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val uri =
            intent.data
                ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: IntentCompat.getParcelableExtra(intent, PrintPdfReceiver.EXTRA_PDF_URI, Uri::class.java)
        if (uri == null) {
            throw Exception("No PDF file received.")
        }
        return enqueuePdfUri(uri)
    }

    private fun showSetupForPendingPdf(intent: Intent) {
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        pendingPdfUri = intent.data ?: IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        setContent {
            Box(Modifier.safeDrawingPadding()) {
                SettingsScreen(context = this@PrintActivity)
            }
        }
        Toast
            .makeText(
                this,
                "Pair your printer in Bluetooth settings, then enable it and set as default below. The PDF will print automatically.",
                Toast.LENGTH_LONG,
            ).show()
    }

    private suspend fun retryPendingPdfPrint() {
        val uri = pendingPdfUri ?: return
        val jobId = enqueuePdfUri(uri)
        if (jobId != null) {
            pendingPdfUri = null
            previewJobId.value = jobId
            runOnUiThread { showMainUi() }
        }
    }

    private suspend fun resolveDefaultPrinterId(): String? {
        DebugPrinterSetup.ensureIfDebug(this)
        val settings = settingsDataStore.data.first()
        val currentDefault = settings.defaultPrinter
        if (currentDefault.isNotBlank()) {
            val printer = settings.printersMap[currentDefault]
            if (printer != null && printer.enabled) return currentDefault
        }
        val firstEnabled =
            settings.printersMap.entries
                .firstOrNull { it.value.enabled }
                ?.key
        if (firstEnabled != null) {
            settingsDataStore.updateData { it.toBuilder().setDefaultPrinter(firstEnabled).build() }
            return firstEnabled
        }
        val firstAny =
            settings.printersMap.entries
                .firstOrNull()
                ?.key ?: return null
        settingsDataStore.updateData { current ->
            val builder = current.toBuilder()
            builder.setDefaultPrinter(firstAny)
            builder.putPrinters(
                firstAny,
                current.printersMap[firstAny]!!
                    .toBuilder()
                    .setEnabled(true)
                    .build(),
            )
            builder.build()
        }
        return firstAny
    }

    private fun isPrintIntentHtml(intent: Intent): Boolean {
        if (isOdooTemplateIntent(intent)) return true
        if (!Intent.ACTION_VIEW.equals(intent.action)) return false
        if (intent.scheme == "print-intent") return true
        return intent.getStringExtra("content") != null
    }

    private fun isOdooTemplateIntent(intent: Intent): Boolean {
        if (intent.action == PrintPdfReceiver.ACTION_PRINT_HTML) return true
        if (intent.action == PrintPdfReceiver.ACTION_PRINT &&
            (
                !intent.getStringExtra(PrintPdfReceiver.EXTRA_HTML).isNullOrBlank() ||
                    !intent.getStringExtra("html").isNullOrBlank() ||
                    !intent.getStringExtra("content").isNullOrBlank()
            )
        ) {
            return true
        }
        if (intent.action == Intent.ACTION_SEND && intent.type == "text/html") return true
        if (!intent.getStringExtra(PrintPdfReceiver.EXTRA_HTML).isNullOrBlank()) return true
        if (intent.scheme == "print-intent") return true
        return intent.getStringExtra("content") != null && Intent.ACTION_VIEW.equals(intent.action)
    }

    private fun handleOdooTemplate(intent: Intent) {
        val rawHtml =
            intent.getStringExtra(PrintPdfReceiver.EXTRA_HTML)
                ?: intent.getStringExtra("html")
                ?: intent.getStringExtra(Intent.EXTRA_TEXT)
        val content = intent.getStringExtra("content")
        val pages =
            when {
                !rawHtml.isNullOrBlank() -> JSONArray().put(rawHtml)
                !content.isNullOrBlank() ->
                    try {
                        JSONArray(decompress(Base64.decode(content, Base64.DEFAULT)))
                    } catch (_: Exception) {
                        JSONArray().put(content)
                    }
                else -> null
            }
        if (pages == null) {
            Toast.makeText(this, "No HTML template provided for printing", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runOrToast {
                printHtml(pages)
            }
            finish()
        }
    }

    private fun isIncomingPdfIntent(intent: Intent): Boolean {
        if (isOdooTemplateIntent(intent) && intent.action != PrintPdfReceiver.ACTION_PRINT_PDF) return false
        if (intent.action == PrintPdfReceiver.ACTION_PRINT_PDF ||
            intent.action == PrintPdfReceiver.ACTION_PRINT
        ) {
            return intent.data != null ||
                intent.hasExtra(PrintPdfReceiver.EXTRA_PDF_URI) ||
                intent.hasExtra(Intent.EXTRA_STREAM)
        }
        if (!Intent.ACTION_VIEW.equals(intent.action)) return false
        if (isPrintIntentHtml(intent)) return false
        val uri = intent.data ?: return intent.type == "application/pdf"
        if (intent.type == "application/pdf") return true
        val resolvedType = contentResolver.getType(uri)
        if (resolvedType == "application/pdf") return true
        val path = uri.lastPathSegment?.lowercase().orEmpty()
        return path.endsWith(".pdf")
    }

    private suspend fun enqueuePdfUri(uri: Uri): Long? {
        val printerId = resolveDefaultPrinterId() ?: return null
        val repository = PrintQueueRepository(this)
        val local = File(repository.jobsDirectory(), "intent_${System.currentTimeMillis()}.pdf")
        openPdfInputStream(this, uri)?.use { input ->
            local.outputStream().use { output -> input.copyTo(output) }
        } ?: throw Exception("Cannot read PDF")
        return repository.enqueue(
            sourcePath = local.absolutePath,
            printerId = printerId,
            sourceUri = uri.toString(),
            contentHash = repository.hashFile(local.absolutePath),
            startState = com.farminos.print.queue.PrintJobState.PENDING_PREVIEW,
        )
    }

    private suspend fun handleSendImage(intent: Intent) {
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
            runOrToast {
                printBitmaps(arrayListOf(it))
            }
        }
    }

    private suspend fun handleSendMultipleImages(intent: Intent) {
        IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let {
            runOrToast {
                printBitmaps(it)
            }
        }
    }

    private suspend fun printBitmaps(uris: ArrayList<Uri>) {
        val settings: com.farminos.print.Settings = settingsDataStore.data.first()
        val uuid = settings.defaultPrinter
        if (uuid == "" || uuid == null) {
            throw Exception("Please configure a default printer.")
        }
        val printerSettings = settings.printersMap[uuid]
        if (printerSettings == null) {
            throw Exception("Could not find printer settings.")
        }
        val connectionManager = (application as OpenESCPOSPrintService).connectionManager
        val instance = createDriver(this, printerSettings, connectionManager)
        try {
            uris.forEach {
                val orientation =
                    contentResolver.openInputStream(it)?.use { inputStream ->
                        ExifInterface(inputStream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
                    } ?: ExifInterface.ORIENTATION_UNDEFINED
                contentResolver.openInputStream(it)?.use { inputStream ->
                    val bitmap = BitmapFactory.decodeStream(inputStream)
                    val scaledBitmap = scaleBitmap(rotateBitmap(bitmap, orientation), printerSettings)
                    instance.printBitmap(scaledBitmap)
                }
            }
        } finally {
            instance.disconnect()
        }
    }

    private suspend fun printHtml(
        pages: JSONArray,
        printerUuid: String? = null,
    ) {
        val settings: com.farminos.print.Settings = settingsDataStore.data.first()
        val uuid = printerUuid ?: settings.defaultPrinter
        if (uuid == "" || uuid == null) {
            throw Exception("Please configure a default printer.")
        }
        val printerSettings = settings.printersMap[uuid]
        if (printerSettings == null) {
            throw Exception("Could not find printer settings.")
        }
        val width = printerSettings.width
        val marginLeft = printerSettings.marginLeft
        val marginTop = printerSettings.marginTop
        val marginRight = printerSettings.marginRight
        val marginBottom = printerSettings.marginBottom
        val dpi = printerSettings.dpi
        val connectionManager = (application as OpenESCPOSPrintService).connectionManager
        val instance = createDriver(this, printerSettings, connectionManager)
        try {
            renderPages(
                this,
                width,
                dpi,
                pages,
                marginLeft,
                marginTop,
                marginRight,
                marginBottom,
            ).forEach {
                instance.printBitmap(it)
            }
        } finally {
            instance.disconnect()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(bluetoothBroadcastReceiver)
    }

    fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissionLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }
    }

    fun requestDownloadsFolderAccess() {
        requestStorageAccess()
        downloadsTreeLauncher.launch(null)
    }

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val permissions =
                mutableListOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            requestPermissionLauncher.launch(permissions.toTypedArray())
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    fun enableBluetooth() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        activityResultLauncher.launch(intent)
    }

    companion object {
        const val ACTION_VIEW_JOB = "com.farminos.print.action.VIEW_JOB"
        const val EXTRA_JOB_ID = "jobId"
    }

    private class BluetoothBroadcastReceiver(
        _context: PrintActivity,
    ) : BroadcastReceiver() {
        val activity = _context

        override fun onReceive(
            context: Context,
            intent: Intent,
        ) {
            val action = intent.action

            if (action.equals(BluetoothAdapter.ACTION_STATE_CHANGED)) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)

                if (state == BluetoothAdapter.STATE_ON) {
                    activity.bluetoothEnabled.update {
                        true
                    }
                    Toast.makeText(context, "bluetooth is on.", Toast.LENGTH_SHORT).show()
                }
                if (state == BluetoothAdapter.STATE_OFF) {
                    activity.bluetoothEnabled.update {
                        false
                    }
                    Toast.makeText(context, "bluetooth is off.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

private class Configurator : Html2BitmapConfigurator() {
    override fun configureWebView(webview: WebView?) {
        super.configureWebView(webview)
        webview?.settings?.defaultTextEncodingName = "utf-8"
    }
}

private fun renderHtml(
    context: Context,
    widthPixels: Int,
    content: String,
): Bitmap? =
    Html2Bitmap
        .Builder()
        .setContext(context)
        .setConfigurator(Configurator())
        .setBitmapWidth(widthPixels)
        .setContent(WebViewContent.html(content))
        .setScreenshotDelay(120)
        .setMeasureDelay(80)
        .build()
        .bitmap

private fun renderPages(
    context: Context,
    width: Float,
    dpi: Int,
    pages: JSONArray,
    marginLeft: Float,
    marginTop: Float,
    marginRight: Float,
    marginBottom: Float,
) = sequence {
    val widthPx = cmToPixels(width, dpi)
    val marginLeftPx = cmToPixels(marginLeft, dpi)
    val marginTopPx = cmToPixels(marginTop, dpi)
    val marginRightPx = cmToPixels(marginRight, dpi)
    val marginBottomPx = cmToPixels(marginBottom, dpi)
    val renderWidthPx = widthPx - marginLeftPx - marginRightPx
    for (i in 0 until pages.length()) {
        val page = pages.getString(i)
        val bitmap = renderHtml(context, renderWidthPx, page)
        if (bitmap != null) {
            if (marginLeftPx == 0 && marginTopPx == 0 && marginRightPx == 0 && marginBottomPx == 0) {
                yield(bitmap)
            } else {
                yield(addMargins(bitmap, marginLeftPx, marginTopPx, marginRightPx, marginBottomPx))
            }
        }
    }
}
