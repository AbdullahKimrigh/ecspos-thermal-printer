package com.farminos.print.api

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder

class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower-case. */
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

class HttpResponse(
    val status: Int,
    val body: ByteArray = ByteArray(0),
    val contentType: String? = null,
    val headers: Map<String, String> = emptyMap(),
) {
    fun withHeaders(extra: Map<String, String>): HttpResponse = HttpResponse(status, body, contentType, headers + extra)

    companion object {
        fun json(
            status: Int,
            json: String,
        ) = HttpResponse(status, json.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
    }
}

class HttpException(
    val status: Int,
    message: String,
) : IOException(message)

/**
 * Minimal HTTP/1.1 server for the local print API: one request per connection
 * (`Connection: close`), Content-Length or chunked request bodies, `Expect: 100-continue`.
 * No dependencies, so it runs on every API level the app supports and in JVM unit tests.
 */
class MiniHttpServer(
    private val bindAddress: InetAddress,
    private val port: Int,
    private val maxBodyBytes: Int,
    private val scope: CoroutineScope,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val handler: suspend (HttpRequest) -> HttpResponse,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    val localPort: Int get() = serverSocket?.localPort ?: -1

    /** Binds synchronously so a port conflict is reported to the caller. */
    fun start() {
        val socket =
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, port), BACKLOG)
            }
        serverSocket = socket
        acceptJob =
            scope.launch(Dispatchers.IO) {
                while (isActive && !socket.isClosed) {
                    val client =
                        try {
                            socket.accept()
                        } catch (exception: SocketException) {
                            break // closed by stop()
                        } catch (exception: IOException) {
                            log("accept failed", exception)
                            continue
                        }
                    launch(Dispatchers.IO) { serve(client) }
                }
            }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
    }

    private suspend fun serve(client: Socket) {
        client.use { socket ->
            socket.soTimeout = READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val response =
                try {
                    val request = readRequest(input, output)
                    try {
                        handler(request)
                    } catch (exception: HttpException) {
                        errorResponse(exception.status, exception.message ?: "Error")
                    } catch (exception: Exception) {
                        log("handler failed", exception)
                        errorResponse(500, "Internal error")
                    }
                } catch (exception: HttpException) {
                    errorResponse(exception.status, exception.message ?: "Bad request")
                } catch (exception: IOException) {
                    log("read failed", exception)
                    return
                }
            try {
                writeResponse(output, response)
            } catch (exception: IOException) {
                log("write failed", exception)
            }
        }
    }

    private fun readRequest(
        input: InputStream,
        output: OutputStream,
    ): HttpRequest {
        val head = readHead(input)
        val lines = head.split("\r\n")
        val requestLine = lines.first().split(" ")
        if (requestLine.size < 3) throw HttpException(400, "Malformed request line")
        val method = requestLine[0].uppercase()
        val target = requestLine[1]
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) throw HttpException(400, "Malformed header")
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val questionMark = target.indexOf('?')
        val path = if (questionMark >= 0) target.substring(0, questionMark) else target
        val query = if (questionMark >= 0) parseQuery(target.substring(questionMark + 1)) else emptyMap()

        val chunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength != null && contentLength > maxBodyBytes) {
            throw HttpException(413, "Body larger than $maxBodyBytes bytes")
        }
        val hasBody = chunked || (contentLength != null && contentLength > 0)
        if (hasBody && headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        val body =
            when {
                chunked -> readChunked(input)
                contentLength != null && contentLength > 0 -> readExactly(input, contentLength.toInt())
                else -> ByteArray(0)
            }
        return HttpRequest(method, URLDecoder.decode(path, "UTF-8"), query, headers, body)
    }

    private fun readHead(input: InputStream): String {
        val buffer = ByteArrayOutputStream(1024)
        var matched = 0
        val terminator = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw IOException("Connection closed before headers ended")
            buffer.write(b)
            matched =
                if (b.toByte() == terminator[matched]) {
                    matched + 1
                } else if (b == '\r'.code) {
                    1
                } else {
                    0
                }
            if (buffer.size() > MAX_HEADER_BYTES) throw HttpException(431, "Headers too large")
        }
        val bytes = buffer.toByteArray()
        return String(bytes, 0, bytes.size - 4, Charsets.ISO_8859_1)
    }

    private fun readExactly(
        input: InputStream,
        length: Int,
    ): ByteArray {
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw HttpException(400, "Body shorter than Content-Length")
            read += n
        }
        return body
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input)
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: throw HttpException(400, "Bad chunk size")
            if (size == 0) {
                // trailers until empty line
                while (readLine(input).isNotEmpty()) Unit
                return out.toByteArray()
            }
            if (out.size() + size > maxBodyBytes) throw HttpException(413, "Body larger than $maxBodyBytes bytes")
            out.write(readExactly(input, size))
            readLine(input) // CRLF after chunk data
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw HttpException(400, "Unexpected end of body")
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 1024) throw HttpException(400, "Line too long")
        }
    }

    private fun writeResponse(
        output: OutputStream,
        response: HttpResponse,
    ) {
        val sb = StringBuilder()
        sb
            .append("HTTP/1.1 ")
            .append(response.status)
            .append(' ')
            .append(reason(response.status))
            .append("\r\n")
        response.contentType?.let { sb.append("Content-Type: ").append(it).append("\r\n") }
        sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Cache-Control: no-store\r\n")
        response.headers.forEach { (name, value) ->
            sb
                .append(name)
                .append(": ")
                .append(value)
                .append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(response.body)
        output.flush()
    }

    companion object {
        private const val BACKLOG = 16
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_HEADER_BYTES = 16 * 1024

        fun parseQuery(query: String): Map<String, String> =
            query
                .split('&')
                .filter { it.isNotEmpty() }
                .associate { pair ->
                    val eq = pair.indexOf('=')
                    val key = if (eq >= 0) pair.substring(0, eq) else pair
                    val value = if (eq >= 0) pair.substring(eq + 1) else ""
                    URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
                }

        fun errorResponse(
            status: Int,
            message: String,
        ): HttpResponse = HttpResponse.json(status, "{\"error\":${jsonString(message)}}")

        fun reason(status: Int): String =
            when (status) {
                200 -> "OK"
                202 -> "Accepted"
                204 -> "No Content"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                409 -> "Conflict"
                413 -> "Payload Too Large"
                415 -> "Unsupported Media Type"
                431 -> "Request Header Fields Too Large"
                503 -> "Service Unavailable"
                else -> if (status >= 500) "Server Error" else "Status"
            }

        /** JSON string literal with escaping (kept here so error bodies need no JSON library). */
        fun jsonString(value: String): String {
            val sb = StringBuilder(value.length + 2).append('"')
            for (c in value) {
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
                }
            }
            return sb.append('"').toString()
        }

        /** Test helper: runs [block] against a server on an ephemeral loopback port. */
        internal fun <T> withTestServer(
            maxBodyBytes: Int = 1024 * 1024,
            handler: suspend (HttpRequest) -> HttpResponse,
            block: (port: Int) -> T,
        ): T =
            runBlocking {
                val server =
                    MiniHttpServer(InetAddress.getLoopbackAddress(), 0, maxBodyBytes, this, handler = handler)
                server.start()
                try {
                    kotlinx.coroutines.withContext(Dispatchers.IO) { block(server.localPort) }
                } finally {
                    server.stop()
                }
            }
    }
}
