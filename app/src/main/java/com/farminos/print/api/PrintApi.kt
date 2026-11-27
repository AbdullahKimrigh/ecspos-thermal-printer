package com.farminos.print.api

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

data class ApiAccess(
    val token: String,
    /** Empty = any origin is accepted (the token still has to match). */
    val allowedOrigins: List<String>,
)

data class ApiPrinter(
    val id: String,
    val name: String,
    val driver: String,
    val connection: String,
    val paperWidthMm: Int,
    val enabled: Boolean,
    val isDefault: Boolean,
)

data class PrintOptions(
    val printerId: String?,
    val copies: Int,
    val paperWidthMm: Int,
    val preview: Boolean,
)

sealed class EnqueueResult {
    data class Queued(
        val jobId: Long,
        val state: String,
        val printerId: String,
    ) : EnqueueResult()

    object NoDefaultPrinter : EnqueueResult()

    data class UnknownPrinter(
        val printerId: String,
    ) : EnqueueResult()

    data class PrinterDisabled(
        val printerId: String,
    ) : EnqueueResult()
}

data class ApiJob(
    val id: Long,
    val state: String,
    val printerId: String,
    val copies: Int,
    val retryCount: Int,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

sealed class CancelResult {
    object Cancelled : CancelResult()

    object NotFound : CancelResult()

    data class NotCancellable(
        val state: String,
    ) : CancelResult()
}

/** What the API needs from the app; implemented by [AndroidPrintBackend], faked in tests. */
interface PrintBackend {
    suspend fun access(): ApiAccess

    suspend fun status(): JSONObject

    suspend fun printers(): List<ApiPrinter>

    suspend fun enqueuePdf(
        pdf: ByteArray,
        options: PrintOptions,
    ): EnqueueResult

    suspend fun job(id: Long): ApiJob?

    suspend fun cancel(id: Long): CancelResult
}

/**
 * Routes, authentication and CORS for the Direct Print API. Input is PDF only:
 *  - raw body with `Content-Type: application/pdf` (recommended: `fetch(url, {body: blob})`),
 *  - `multipart/form-data` with a `file` part,
 *  - JSON `{"pdf": "<base64>", ...options}`.
 */
class PrintApi(
    private val backend: PrintBackend,
    private val base64Decode: (String) -> ByteArray,
    private val maxPdfBytes: Int = MAX_PDF_BYTES,
) {
    suspend fun handle(request: HttpRequest): HttpResponse {
        val origin = request.header("origin")
        val access = backend.access()
        val originAllowed =
            origin == null ||
                access.allowedOrigins.isEmpty() ||
                access.allowedOrigins.any { it.trimEnd('/').equals(origin, ignoreCase = true) }
        if (!originAllowed) {
            return MiniHttpServer.errorResponse(403, "Origin $origin is not allowed")
        }
        val cors = corsHeaders(origin, request)
        if (request.method == "OPTIONS") {
            return HttpResponse(204, headers = cors + preflightHeaders(request))
        }
        val response =
            try {
                route(request, access)
            } catch (exception: HttpException) {
                MiniHttpServer.errorResponse(exception.status, exception.message ?: "Error")
            }
        return response.withHeaders(cors)
    }

    private suspend fun route(
        request: HttpRequest,
        access: ApiAccess,
    ): HttpResponse {
        val path = request.path.trimEnd('/').ifEmpty { "/" }
        if (path == "/status" || path == "/") {
            requireMethod(request, "GET")
            return HttpResponse.json(200, backend.status().toString())
        }
        authorize(request, access)
        return when {
            path == "/printers" -> {
                requireMethod(request, "GET")
                HttpResponse.json(200, printersJson(backend.printers()).toString())
            }
            path == "/print" -> {
                requireMethod(request, "POST")
                print(request)
            }
            path.startsWith("/jobs/") -> {
                val id = path.removePrefix("/jobs/").toLongOrNull() ?: throw HttpException(404, "Unknown job")
                when (request.method) {
                    "GET" -> {
                        val job = backend.job(id) ?: throw HttpException(404, "Job $id not found")
                        HttpResponse.json(200, jobJson(job).toString())
                    }
                    "DELETE" ->
                        when (val result = backend.cancel(id)) {
                            CancelResult.Cancelled ->
                                HttpResponse.json(
                                    200,
                                    JSONObject().put("id", id).put("state", "CANCELLED").toString(),
                                )
                            CancelResult.NotFound -> throw HttpException(404, "Job $id not found")
                            is CancelResult.NotCancellable -> throw HttpException(409, "Job $id is ${result.state} and cannot be cancelled")
                        }
                    else -> throw HttpException(405, "Use GET or DELETE")
                }
            }
            else -> throw HttpException(404, "Unknown endpoint ${request.path}")
        }
    }

    private suspend fun print(request: HttpRequest): HttpResponse {
        val rawContentType = request.header("content-type").orEmpty()
        val contentType = rawContentType.lowercase()
        val fields = mutableMapOf<String, String>()
        fields.putAll(request.query)
        val pdf: ByteArray =
            when {
                contentType.startsWith("application/json") -> {
                    val json =
                        try {
                            JSONObject(String(request.body, Charsets.UTF_8))
                        } catch (exception: JSONException) {
                            throw HttpException(400, "Invalid JSON body")
                        }
                    json.keys().forEach { key -> if (key != "pdf") fields[key] = json.get(key).toString() }
                    val encoded = json.optString("pdf").substringAfter("base64,")
                    if (encoded.isBlank()) throw HttpException(400, "JSON body needs a \"pdf\" field (base64)")
                    try {
                        base64Decode(encoded)
                    } catch (exception: IllegalArgumentException) {
                        throw HttpException(400, "\"pdf\" is not valid base64")
                    }
                }
                contentType.startsWith("multipart/form-data") -> {
                    val parts = Multipart.parse(request.body, rawContentType) // boundary is case-sensitive
                    parts.filter { it.filename == null && it.name != "file" }.forEach { fields[it.name] = String(it.data, Charsets.UTF_8) }
                    (parts.firstOrNull { it.name == "file" } ?: parts.firstOrNull { it.filename != null })?.data
                        ?: throw HttpException(400, "Multipart body needs a \"file\" part")
                }
                else -> request.body
            }
        if (pdf.isEmpty()) throw HttpException(400, "Empty body: send the PDF file")
        if (pdf.size > maxPdfBytes) throw HttpException(413, "PDF larger than ${maxPdfBytes / (1024 * 1024)} MB")
        if (!isPdf(pdf)) throw HttpException(415, "Only PDF documents are accepted")

        val options = parseOptions(fields)
        return when (val result = backend.enqueuePdf(pdf, options)) {
            is EnqueueResult.Queued ->
                HttpResponse.json(
                    202,
                    JSONObject()
                        .put("jobId", result.jobId)
                        .put("state", result.state)
                        .put("printerId", result.printerId)
                        .toString(),
                )
            EnqueueResult.NoDefaultPrinter -> throw HttpException(503, "No default printer is configured in the app")
            is EnqueueResult.UnknownPrinter -> throw HttpException(400, "Unknown printerId ${result.printerId}")
            is EnqueueResult.PrinterDisabled -> throw HttpException(400, "Printer ${result.printerId} is disabled")
        }
    }

    private fun parseOptions(fields: Map<String, String>): PrintOptions {
        val copies =
            fields["copies"]?.let { it.toIntOrNull() ?: throw HttpException(400, "copies must be a number") } ?: 1
        if (copies !in 1..MAX_COPIES) throw HttpException(400, "copies must be between 1 and $MAX_COPIES")
        val paperWidth =
            (fields["paperWidth"] ?: fields["paperWidthMm"])?.let {
                it.toIntOrNull() ?: throw HttpException(400, "paperWidth must be 58 or 80")
            } ?: 0
        if (paperWidth != 0 && paperWidth != 58 && paperWidth != 80) throw HttpException(400, "paperWidth must be 58 or 80")
        val preview = fields["preview"]?.lowercase() in setOf("1", "true", "yes")
        return PrintOptions(
            printerId = fields["printerId"]?.trim()?.takeIf { it.isNotEmpty() },
            copies = copies,
            paperWidthMm = paperWidth,
            preview = preview,
        )
    }

    private fun authorize(
        request: HttpRequest,
        access: ApiAccess,
    ) {
        val supplied =
            request.header("x-print-token")
                ?: request
                    .header("authorization")
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(7)
                    ?.trim()
                ?: request.query["token"]
        if (access.token.isEmpty() || supplied.isNullOrEmpty() ||
            !MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), access.token.toByteArray(Charsets.UTF_8))
        ) {
            throw HttpException(401, "Missing or wrong token (X-Print-Token header)")
        }
    }

    private fun requireMethod(
        request: HttpRequest,
        method: String,
    ) {
        if (request.method != method) throw HttpException(405, "Use $method")
    }

    private fun corsHeaders(
        origin: String?,
        request: HttpRequest,
    ): Map<String, String> {
        if (origin == null) return emptyMap()
        return mapOf(
            "Access-Control-Allow-Origin" to origin,
            "Vary" to "Origin",
        )
    }

    private fun preflightHeaders(request: HttpRequest): Map<String, String> {
        val headers =
            mutableMapOf(
                "Access-Control-Allow-Methods" to "GET, POST, DELETE, OPTIONS",
                "Access-Control-Allow-Headers" to
                    (request.header("access-control-request-headers") ?: "Content-Type, X-Print-Token, Authorization"),
                "Access-Control-Max-Age" to "600",
            )
        // Chrome Private Network Access: public HTTPS site → loopback address.
        if (request.header("access-control-request-private-network")?.equals("true", ignoreCase = true) == true) {
            headers["Access-Control-Allow-Private-Network"] = "true"
        }
        return headers
    }

    private fun printersJson(printers: List<ApiPrinter>): JSONArray {
        val array = JSONArray()
        printers.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("driver", it.driver)
                    .put("connection", it.connection)
                    .put("paperWidthMm", it.paperWidthMm)
                    .put("enabled", it.enabled)
                    .put("isDefault", it.isDefault),
            )
        }
        return array
    }

    private fun jobJson(job: ApiJob): JSONObject =
        JSONObject()
            .put("id", job.id)
            .put("state", job.state)
            .put("printerId", job.printerId)
            .put("copies", job.copies)
            .put("retryCount", job.retryCount)
            .put("error", job.error ?: JSONObject.NULL)
            .put("createdAt", job.createdAt)
            .put("updatedAt", job.updatedAt)

    companion object {
        const val MAX_PDF_BYTES = 20 * 1024 * 1024

        /** Raw request cap: room for a 20 MB PDF sent as base64 JSON. */
        const val MAX_REQUEST_BYTES = 28 * 1024 * 1024
        const val MAX_COPIES = 20

        /** `%PDF-` may be preceded by a little junk (some generators emit a BOM or whitespace). */
        fun isPdf(bytes: ByteArray): Boolean {
            val limit = minOf(bytes.size - 5, 1024)
            for (i in 0..limit) {
                if (bytes[i] == '%'.code.toByte() && bytes[i + 1] == 'P'.code.toByte() &&
                    bytes[i + 2] == 'D'.code.toByte() && bytes[i + 3] == 'F'.code.toByte() &&
                    bytes[i + 4] == '-'.code.toByte()
                ) {
                    return true
                }
            }
            return false
        }
    }
}

/** Just enough multipart/form-data parsing for one file plus a few text fields. */
object Multipart {
    class Part(
        val name: String,
        val filename: String?,
        val data: ByteArray,
    )

    fun parse(
        body: ByteArray,
        contentType: String,
    ): List<Part> {
        val boundary =
            contentType
                .split(';')
                .map { it.trim() }
                .firstOrNull { it.startsWith("boundary=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim('"')
                ?: throw HttpException(400, "Multipart boundary missing")
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val parts = mutableListOf<Part>()
        var position = indexOf(body, delimiter, 0)
        if (position < 0) throw HttpException(400, "Multipart boundary not found in body")
        while (true) {
            var start = position + delimiter.size
            if (start + 1 < body.size && body[start] == '-'.code.toByte() && body[start + 1] == '-'.code.toByte()) break
            start = skipCrlf(body, start)
            val headerEnd = indexOf(body, "\r\n\r\n".toByteArray(Charsets.ISO_8859_1), start)
            if (headerEnd < 0) throw HttpException(400, "Malformed multipart part")
            val headers = String(body, start, headerEnd - start, Charsets.UTF_8)
            val dataStart = headerEnd + 4
            val next = indexOf(body, "\r\n".toByteArray(Charsets.ISO_8859_1) + delimiter, dataStart)
            if (next < 0) throw HttpException(400, "Unterminated multipart part")
            val disposition =
                headers.lines().firstOrNull { it.startsWith("content-disposition", ignoreCase = true) }.orEmpty()
            val name = attribute(disposition, "name") ?: ""
            val filename = attribute(disposition, "filename")
            parts.add(Part(name, filename, body.copyOfRange(dataStart, next)))
            position = next + 2
        }
        return parts
    }

    private fun attribute(
        disposition: String,
        key: String,
    ): String? = Regex("""(?:^|;)\s*$key="([^"]*)"""", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.get(1)

    private fun skipCrlf(
        body: ByteArray,
        index: Int,
    ): Int {
        var i = index
        if (i < body.size && body[i] == '\r'.code.toByte()) i++
        if (i < body.size && body[i] == '\n'.code.toByte()) i++
        return i
    }

    private fun indexOf(
        haystack: ByteArray,
        needle: ByteArray,
        from: Int,
    ): Int {
        if (needle.isEmpty()) return from
        val first = needle[0]
        val last = haystack.size - needle.size
        var i = from
        outer@ while (i <= last) {
            if (haystack[i] != first) {
                i++
                continue
            }
            for (j in 1 until needle.size) {
                if (haystack[i + j] != needle[j]) {
                    i++
                    continue@outer
                }
            }
            return i
        }
        return -1
    }
}
