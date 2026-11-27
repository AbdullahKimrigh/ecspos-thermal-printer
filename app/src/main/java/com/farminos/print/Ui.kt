package com.farminos.print

import android.content.Intent
import android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat.startActivity
import com.farminos.print.render.PaperPresets
import com.farminos.print.ui.theme.OpenESCPOSPrintServiceTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpandableCard(
    header: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val rotation by animateFloatAsState(
        targetValue = if (open) 180f else 0f,
    )

    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(10.dp)
                .animateContentSize(
                    animationSpec =
                        tween(
                            durationMillis = 300,
                            easing = LinearOutSlowInEasing,
                        ),
                ),
        onClick = {
            open = !open
        },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                header()
                IconButton(
                    modifier = Modifier.rotate(rotation),
                    onClick = {
                        open = !open
                    },
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.arrow_drop_down_24px),
                        contentDescription = "drop down arrow",
                    )
                }
            }
            if (open) {
                content()
            }
        }
    }
}

data class Option(
    val value: Int,
    val label: String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuSelect(
    label: String = "Driver",
    options: Array<Option>,
    selectedValue: Int,
    onSelect: (value: Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedOption = options.find { it.value == selectedValue }

    return Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label)
        Box {
            TextField(
                value = selectedOption?.label ?: "",
                onValueChange = {
                    // noop
                },
                readOnly = true,
                trailingIcon = {
                    Icon(
                        painter = painterResource(id = R.drawable.arrow_drop_down_24px),
                        contentDescription = "expand driver select menu",
                    )
                },
            )
            // This box is rendered on top of the TextField above and catches the clicks as we
            // cannot have clickable TextFields that are not disabled
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .clickable(
                            onClick = {
                                expanded = true
                            },
                        ),
            )
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = {
                    expanded = false
                },
            ) {
                options.forEach {
                    DropdownMenuItem(
                        text = {
                            Text(it.label)
                        },
                        onClick = {
                            onSelect(it.value)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun LabelledSwitch(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> LabelledTextField(
    label: String,
    value: String,
    onValueChange: (T) -> Unit,
    transform: (String) -> T?,
    keyboardType: KeyboardType = KeyboardType.Number,
) {
    var valueState by remember { mutableStateOf(value) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label)
        TextField(
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            value = valueState,
            onValueChange = {
                valueState = it
                val transformed = transform(it)
                if (transformed != null) {
                    onValueChange(transformed)
                }
            },
            isError = transform(valueState) == null,
        )
    }
}

@Composable
fun PrinterCard(
    context: PrintActivity,
    uuid: String,
    settings: PrinterSettings,
    defaultPrinterAddress: String,
) {
    ExpandableCard(
        header = {
            Column {
                Text(
                    text = settings.name,
                )
                Text(
                    text = settings.address,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        },
        content = {
            Column {
                LabelledSwitch(
                    label = "Enabled",
                    checked = settings.enabled,
                    onCheckedChange = { enabled ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setEnabled(enabled)
                        }
                        if (!enabled && uuid === defaultPrinterAddress) {
                            // disabled printer can't be set as default
                            context.updateDefaultPrinter("")
                        }
                    },
                )
                LabelledSwitch(
                    label = "Default printer",
                    checked = uuid == defaultPrinterAddress,
                    onCheckedChange = { isDefault ->
                        if (isDefault) {
                            // disabled printer can't be set as default
                            context.updatePrinterSetting(uuid = uuid) {
                                it.setEnabled(true)
                            }
                        }
                        context.updateDefaultPrinter(address = if (isDefault) uuid else "")
                    },
                )
                LabelledSwitch(
                    label = "Keep connection alive",
                    checked = settings.keepAlive,
                    onCheckedChange = { keepAlive ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setKeepAlive(keepAlive)
                        }
                    },
                )
                if (settings.`interface` == Interface.TCP_IP) {
                    LabelledTextField(
                        label = "Name",
                        value = settings.name,
                        transform = { name ->
                            name
                        },
                        onValueChange = { name ->
                            context.updatePrinterSetting(uuid = uuid) {
                                it.setName(name)
                            }
                        },
                        keyboardType = KeyboardType.Text,
                    )
                    LabelledTextField(
                        label = "Address and port",
                        value = settings.address,
                        transform = { address ->
                            address
                        },
                        onValueChange = { address ->
                            context.updatePrinterSetting(uuid = uuid) {
                                it.setAddress(address)
                            }
                        },
                        keyboardType = KeyboardType.Text,
                    )
                }
                Button(
                    onClick = {
                        context.deletePrinterSetting(uuid)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.elevatedButtonColors(),
                ) {
                    Text(text = "Delete this printer")
                }
                MenuSelect(
                    options =
                        arrayOf(
                            Option(value = Driver.ESC_POS_VALUE, label = "ESC / POS"),
                            Option(value = Driver.CPCL_VALUE, label = "Citizen CPCL"),
                            Option(value = Driver.ZPL_VALUE, label = "ZPL (Zebra)"),
                            Option(value = Driver.TSPL_VALUE, label = "TSPL (TSC / Xprinter)"),
                            Option(value = Driver.EPL_VALUE, label = "EPL2 (Eltron / Zebra)"),
                            Option(value = Driver.STAR_VALUE, label = "Star (StarPRNT)"),
                        ),
                    selectedValue = settings.driverValue,
                    onSelect = { value ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setDriverValue(value)
                        }
                    },
                )
                if (settings.driver == Driver.ZPL || settings.driver == Driver.TSPL || settings.driver == Driver.EPL) {
                    LabelledTextField(
                        label = "Label gap (mm, 0 = continuous)",
                        value = settings.labelGapMm.toString(),
                        transform = { value -> value.toFloatOrNull()?.takeIf { it >= 0f } },
                        onValueChange = { gap ->
                            context.updatePrinterSetting(uuid = uuid) {
                                it.setLabelGapMm(gap)
                            }
                        },
                    )
                    LabelledTextField(
                        label =
                            if (settings.driver ==
                                Driver.ZPL
                            ) {
                                "Darkness (1-30, 0 = printer default)"
                            } else {
                                "Darkness (1-15, 0 = printer default)"
                            },
                        value = settings.printDensity.toString(),
                        transform = { value -> value.toIntOrNull()?.takeIf { it in 0..30 } },
                        onValueChange = { density ->
                            context.updatePrinterSetting(uuid = uuid) {
                                it.setPrintDensity(density)
                            }
                        },
                    )
                }
                LabelledTextField(
                    label = "DPI",
                    value = settings.dpi.toString(),
                    transform = { dpi ->
                        dpi.toIntOrNull()
                    },
                    onValueChange = { dpi ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setDpi(dpi)
                        }
                    },
                )
                LabelledTextField(
                    label = "Paper width (cm)",
                    value = settings.width.toString(),
                    transform = { value ->
                        value.toFloatOrNull()
                    },
                    onValueChange = { width ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setWidth(width)
                        }
                    },
                )
                LabelledTextField(
                    label = "Paper height (cm)",
                    value = settings.height.toString(),
                    transform = { value ->
                        value.toFloatOrNull()
                    },
                    onValueChange = { height ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setHeight(height)
                        }
                    },
                )
                LabelledTextField(
                    label = "Left margin (cm)",
                    value = settings.marginLeft.toString(),
                    transform = { cm ->
                        cm.toFloatOrNull()
                    },
                    onValueChange = { cm ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setMarginLeft(cm)
                        }
                    },
                )
                LabelledTextField(
                    label = "Top margin (cm)",
                    value = settings.marginTop.toString(),
                    transform = { cm ->
                        cm.toFloatOrNull()
                    },
                    onValueChange = { cm ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setMarginTop(cm)
                        }
                    },
                )
                LabelledTextField(
                    label = "Right margin (cm)",
                    value = settings.marginRight.toString(),
                    transform = { cm ->
                        cm.toFloatOrNull()
                    },
                    onValueChange = { cm ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setMarginRight(cm)
                        }
                    },
                )
                LabelledTextField(
                    label = "Bottom margin (cm)",
                    value = settings.marginBottom.toString(),
                    transform = { cm ->
                        cm.toFloatOrNull()
                    },
                    onValueChange = { cm ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setMarginBottom(cm)
                        }
                    },
                )
                LabelledTextField(
                    label = "Speed limit (cm/s)",
                    value = settings.speedLimit.toString(),
                    transform = { speedLimit ->
                        speedLimit.toFloatOrNull()
                    },
                    onValueChange = { speedLimit ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setSpeedLimit(speedLimit)
                        }
                    },
                )
                LabelledTextField(
                    label = "Cut delay (s)",
                    value = settings.cutDelay.toString(),
                    transform = { cutDelay ->
                        cutDelay.toFloatOrNull()
                    },
                    onValueChange = { cutDelay ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setCutDelay(cutDelay)
                        }
                    },
                )
                LabelledSwitch(
                    label = "Cut after each page",
                    checked = settings.cut,
                    onCheckedChange = { cut ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setCut(cut)
                        }
                    },
                )
                LabelledSwitch(
                    label = "Skip white space at page end",
                    checked = settings.skipWhiteLinesAtPageEnd,
                    onCheckedChange = { skipWhiteLinesAtPageEnd ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setSkipWhiteLinesAtPageEnd(skipWhiteLinesAtPageEnd)
                        }
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            context.updatePrinterSetting(uuid) {
                                PaperPresets.applyPreset(it, PaperPresets.MM58)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("58mm") }
                    Button(
                        onClick = {
                            context.updatePrinterSetting(uuid) {
                                PaperPresets.applyPreset(it, PaperPresets.MM80)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("80mm") }
                }
                MenuSelect(
                    label = "Image mode",
                    options =
                        arrayOf(
                            Option(value = DitherMode.THRESHOLD_VALUE, label = "Sharp text (invoices, receipts, labels)"),
                            Option(value = DitherMode.DITHER_VALUE, label = "Photos / logos (dither)"),
                        ),
                    selectedValue = settings.ditherModeValue,
                    onSelect = { value ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setDitherModeValue(value)
                        }
                    },
                )
                LabelledTextField(
                    label = "Chunk size (px)",
                    value = settings.chunkSize.toString(),
                    transform = { value -> value.toIntOrNull() },
                    onValueChange = { chunk ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setChunkSize(chunk)
                        }
                    },
                )
                LabelledTextField(
                    label = "Connect timeout (ms)",
                    value = settings.connectTimeoutMs.toString(),
                    transform = { value -> value.toIntOrNull() },
                    onValueChange = { timeout ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setConnectTimeoutMs(timeout)
                        }
                    },
                )
                LabelledTextField(
                    label = "Retry count",
                    value = settings.retryCount.toString(),
                    transform = { value -> value.toIntOrNull() },
                    onValueChange = { retries ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setRetryCount(retries)
                        }
                    },
                )
                LabelledSwitch(
                    label = "Auto reconnect",
                    checked = settings.autoReconnect,
                    onCheckedChange = { enabled ->
                        context.updatePrinterSetting(uuid = uuid) {
                            it.setAutoReconnect(enabled)
                        }
                    },
                )
                Button(
                    onClick = {
                        context.printTestPage(uuid)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.elevatedButtonColors(),
                ) {
                    Text(text = "Print test page")
                }
            }
        },
    )
}

@Composable
fun SettingsScreen(context: PrintActivity) {
    val settings: Settings by context.settingsDataStore.data.collectAsState(Settings.getDefaultInstance())
    val bluetoothAllowed by context.bluetoothAllowed.collectAsState()
    val bluetoothEnabled by context.bluetoothEnabled.collectAsState()
    var showPrivacyPolicy by remember { mutableStateOf(false) }

    OpenESCPOSPrintServiceTheme {
        Surface(
            modifier =
                Modifier
                    .fillMaxSize(),
        ) {
            Column(
                verticalArrangement = Arrangement.Top,
                modifier =
                    Modifier.verticalScroll(
                        rememberScrollState(),
                    ),
            ) {
                Text(
                    "Background printing",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                )
                LabelledSwitch(
                    label = "Detect Odoo / Downloads PDFs and open preview",
                    checked = settings.autoPrintEnabled,
                    onCheckedChange = { enabled ->
                        context.updateGlobalSetting { it.setAutoPrintEnabled(enabled) }
                        if (enabled) {
                            context.requestStorageAccess()
                        }
                    },
                )
                LabelledTextField(
                    label = "Watch filename pattern (regex, empty = all PDFs)",
                    value = settings.watchFilenamePattern,
                    transform = { value -> value },
                    onValueChange = { pattern ->
                        context.updateGlobalSetting { it.setWatchFilenamePattern(pattern) }
                    },
                    keyboardType = KeyboardType.Text,
                )
                Button(
                    onClick = { context.requestDownloadsFolderAccess() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (settings.downloadsTreeUri.isBlank()) {
                            "Allow access to Downloads (Odoo PDFs)"
                        } else {
                            "Downloads folder access granted"
                        },
                    )
                }
                Button(
                    onClick = { context.requestBatteryOptimizationExemption() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Disable battery optimization")
                }
                ApiSettingsSection(context = context, settings = settings)
                Text(
                    "Bluetooth printers",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                )
                if (!bluetoothAllowed) {
                    Button(
                        onClick = {
                            context.requestBluetoothPermissions()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = "Request bluetooth permissions")
                    }
                } else if (!bluetoothEnabled) {
                    Button(
                        onClick = {
                            context.enableBluetooth()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = "Enable bluetooth")
                    }
                } else if (settings.printersMap.isEmpty()) {
                    Text(
                        "There are no paired Bluetooth printers, you need to pair a printer in the Bluetooth setting first.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                    )
                    Button(
                        onClick = {
                            val intent = Intent(ACTION_BLUETOOTH_SETTINGS)
                            startActivity(context, intent, null)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = "Bluetooth settings")
                    }
                } else {
                    settings.printersMap
                        .filter { it.value.`interface` == Interface.BLUETOOTH }
                        .forEach { (uuid, printerSettings) ->
                            PrinterCard(
                                context = context,
                                uuid = uuid,
                                settings = printerSettings,
                                defaultPrinterAddress = settings.defaultPrinter,
                            )
                        }
                }
                Text(
                    "Network printers",
                    style = MaterialTheme.typography.headlineMedium,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                )
                settings.printersMap
                    .filter { it.value.`interface` == Interface.TCP_IP }
                    .forEach { (uuid, printerSettings) ->
                        PrinterCard(
                            context = context,
                            uuid = uuid,
                            settings = printerSettings,
                            defaultPrinterAddress = settings.defaultPrinter,
                        )
                    }
                Button(
                    onClick = {
                        context.addPrinterSetting()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "Add a network printer")
                }
                JobHistorySection(
                    context = context,
                    onOpenJob = { jobId -> context.previewJobId.value = jobId },
                )
                TextButton(
                    onClick = { showPrivacyPolicy = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.privacy_policy))
                }
            }
        }
        if (showPrivacyPolicy) {
            AlertDialog(
                onDismissRequest = { showPrivacyPolicy = false },
                title = { Text(stringResource(R.string.privacy_policy)) },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.privacy_policy_text))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showPrivacyPolicy = false }) {
                        Text(stringResource(R.string.privacy_policy_close))
                    }
                },
            )
        }
    }
}

val DEFAULT_PRINTER_SETTINGS: PrinterSettings =
    PrinterSettings
        .newBuilder()
        .setEnabled(true)
        .setDriver(Driver.ESC_POS)
        .setDpi(203)
        .setWidth(5.8F)
        .setHeight(30.0F)
        .setMarginLeft(0.0F)
        .setMarginTop(0.0F)
        .setMarginRight(0.0F)
        .setMarginBottom(0.0F)
        .setCut(false)
        .setSkipWhiteLinesAtPageEnd(true)
        .setSpeedLimit(0.0F)
        .setCutDelay(0.0F)
        .setDitherMode(DitherMode.THRESHOLD)
        .setChunkSize(192)
        .setConnectTimeoutMs(10000)
        .setRetryCount(3)
        .setAutoReconnect(true)
        .setKeepAlive(true)
        .setPrintDensity(0)
        .setPaperWidthMm(58)
        .setScalingMode(ScalingMode.FIT_WIDTH)
        .build()
