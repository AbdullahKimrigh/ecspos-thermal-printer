package com.farminos.print

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.farminos.print.api.AndroidPrintBackend
import com.farminos.print.api.LocalPrintServer

/** Settings for the local HTTP API that Odoo / any ERP posts PDFs to. */
@Composable
fun ApiSettingsSection(
    context: PrintActivity,
    settings: Settings,
) {
    val port = AndroidPrintBackend.effectivePort(settings.apiPort)
    val endpoint = "http://127.0.0.1:$port/print"

    Text(
        "Direct Print API",
        style = MaterialTheme.typography.headlineMedium,
        modifier = Modifier.fillMaxWidth().padding(10.dp),
    )
    Text(
        "Lets Odoo or any ERP open on this phone send a PDF straight to the printer — no download. " +
            "The ERP sends the PDF to the address below with the token in the X-Print-Token header.",
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
    )
    LabelledSwitch(
        label = "Enable Direct Print API",
        checked = settings.apiEnabled,
        onCheckedChange = { enabled -> context.setDirectPrintApiEnabled(enabled) },
    )
    if (!settings.apiEnabled) return

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        Text("Print URL", style = MaterialTheme.typography.labelLarge)
        Text(endpoint, fontFamily = FontFamily.Monospace)
        Text("Token", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
        Text(settings.apiToken.ifBlank { "(creating…)" }, fontFamily = FontFamily.Monospace)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = { context.copyToClipboard("Print URL", endpoint) }, modifier = Modifier.weight(1f)) {
            Text("Copy URL")
        }
        Button(onClick = { context.copyToClipboard("Token", settings.apiToken) }, modifier = Modifier.weight(1f)) {
            Text("Copy token")
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(onClick = { context.testDirectPrintApi() }, modifier = Modifier.weight(1f)) {
            Text("Test")
        }
        OutlinedButton(onClick = { context.regenerateDirectPrintToken() }, modifier = Modifier.weight(1f)) {
            Text("New token")
        }
    }
    LabelledTextField(
        label = "Port",
        value = port.toString(),
        transform = { value -> value.toIntOrNull()?.takeIf { it in 1024..65535 } },
        onValueChange = { value: Int -> context.updateGlobalSetting { it.setApiPort(value) } },
    )
    LabelledTextField(
        label = "Allowed sites (comma separated, empty = any)",
        value = settings.apiAllowedOriginsList.joinToString(", "),
        transform = { value -> value },
        onValueChange = { value: String ->
            val origins = value.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
            context.updateGlobalSetting { it.clearApiAllowedOrigins().addAllApiAllowedOrigins(origins) }
        },
        keyboardType = KeyboardType.Uri,
    )
    LabelledSwitch(
        label = "Allow other devices on Wi-Fi",
        checked = settings.apiAllowLan,
        onCheckedChange = { allow -> context.updateGlobalSetting { it.setApiAllowLan(allow) } },
    )
    if (settings.apiAllowLan) {
        val addresses = remember(settings.apiAllowLan) { LocalPrintServer.lanAddresses() }
        Text(
            if (addresses.isEmpty()) {
                "Not connected to Wi-Fi."
            } else {
                "From other devices use: " + addresses.joinToString(", ") { "http://$it:$port/print" } +
                    "\nAnyone on this network who has the token can print."
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        )
    }
    if (settings.defaultPrinter.isBlank()) {
        Text(
            "Select a default printer below — requests without a printerId print there.",
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        )
    }
}
