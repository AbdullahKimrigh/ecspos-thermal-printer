package com.farminos.print.api

import android.content.Context
import android.util.Base64
import com.farminos.print.logging.PrintLogger
import com.farminos.print.settingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Owns the Direct Print HTTP server inside the foreground service: starts, restarts and stops
 * it as the API settings change.
 */
class LocalPrintServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val backend: PrintBackend,
    private val onStatus: (String) -> Unit = {},
) {
    private data class Binding(
        val enabled: Boolean,
        val port: Int,
        val allowLan: Boolean,
    )

    private var server: MiniHttpServer? = null
    private val api = PrintApi(backend, base64Decode = { Base64.decode(it, Base64.DEFAULT) })

    fun start() {
        scope.launch {
            context.settingsDataStore.data
                .map { Binding(it.apiEnabled, AndroidPrintBackend.effectivePort(it.apiPort), it.apiAllowLan) }
                .distinctUntilChanged()
                .collect { apply(it) }
        }
    }

    private suspend fun apply(binding: Binding) {
        stopServer()
        if (!binding.enabled) return
        ensureToken(context)
        val address = if (binding.allowLan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
        val candidate =
            MiniHttpServer(
                bindAddress = address,
                port = binding.port,
                maxBodyBytes = PrintApi.MAX_REQUEST_BYTES,
                scope = scope,
                log = { message, error -> PrintLogger.warn(TAG, message, error) },
                handler = { request ->
                    val response = api.handle(request)
                    PrintLogger.info(TAG, "Request", "method" to request.method, "path" to request.path, "status" to response.status)
                    response
                },
            )
        try {
            candidate.start()
            server = candidate
            PrintLogger.info(TAG, "Direct Print API listening", "address" to address.hostAddress, "port" to binding.port)
        } catch (exception: Exception) {
            PrintLogger.error(TAG, "Direct Print API could not start", exception, "port" to binding.port)
            onStatus("Direct Print API: port ${binding.port} unavailable")
        }
    }

    fun stop() = stopServer()

    private fun stopServer() {
        server?.stop()
        server = null
    }

    companion object {
        private const val TAG = "API"

        /** Creates the API token the first time the API is used. */
        suspend fun ensureToken(context: Context): String {
            val updated =
                context.settingsDataStore.updateData { current ->
                    if (current.apiToken.isNotBlank()) {
                        current
                    } else {
                        current.toBuilder().setApiToken(AndroidPrintBackend.generateToken()).build()
                    }
                }
            return updated.apiToken
        }

        /** IPv4 addresses of this device on Wi-Fi / Ethernet, for the "Allow LAN" hint. */
        fun lanAddresses(): List<String> =
            runCatching {
                NetworkInterface
                    .getNetworkInterfaces()
                    .toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .filter { it.isSiteLocalAddress }
                    .mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())
    }
}
