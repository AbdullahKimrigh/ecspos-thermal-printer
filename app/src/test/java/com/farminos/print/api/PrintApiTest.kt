package com.farminos.print.api

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64

class PrintApiTest {
    private val pdf = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF".toByteArray()

    private class FakeBackend(
        var origins: List<String> = emptyList(),
    ) : PrintBackend {
        val received = mutableListOf<Pair<ByteArray, PrintOptions>>()
        var defaultPrinter: String? = "AA:BB"

        override suspend fun access() = ApiAccess("secret-token", origins)

        override suspend fun status(): JSONObject = JSONObject().put("ready", true)

        override suspend fun printers() = listOf(ApiPrinter("AA:BB", "Printer", "escpos", "bluetooth", 80, true, true))

        override suspend fun enqueuePdf(
            pdf: ByteArray,
            options: PrintOptions,
        ): EnqueueResult {
            received += pdf to options
            val id = options.printerId ?: defaultPrinter ?: return EnqueueResult.NoDefaultPrinter
            if (id != "AA:BB") return EnqueueResult.UnknownPrinter(id)
            return EnqueueResult.Queued(42, "PENDING", id)
        }

        override suspend fun job(id: Long) = if (id == 42L) ApiJob(42, "COMPLETED", "AA:BB", 1, 0, null, 1, 2) else null

        override suspend fun cancel(id: Long) = if (id == 42L) CancelResult.NotCancellable("PRINTING") else CancelResult.NotFound
    }

    private val backend = FakeBackend()
    private val api = PrintApi(backend, base64Decode = { Base64.getDecoder().decode(it) })

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        query: Map<String, String> = emptyMap(),
    ) = runBlocking {
        api.handle(HttpRequest(method, path, query, headers.mapKeys { it.key.lowercase() }, body))
    }

    private val auth = mapOf("X-Print-Token" to "secret-token")

    @Test
    fun statusNeedsNoToken() {
        val response = request("GET", "/status")
        assertEquals(200, response.status)
        assertEquals(true, JSONObject(String(response.body)).getBoolean("ready"))
    }

    @Test
    fun printRequiresToken() {
        assertEquals(401, request("POST", "/print", body = pdf).status)
        assertEquals(401, request("POST", "/print", mapOf("X-Print-Token" to "wrong"), pdf).status)
    }

    @Test
    fun tokenAcceptedFromBearerOrQuery() {
        assertEquals(200, request("GET", "/printers", mapOf("Authorization" to "Bearer secret-token")).status)
        assertEquals(200, request("GET", "/printers", query = mapOf("token" to "secret-token")).status)
    }

    @Test
    fun rawPdfIsQueuedWithOptions() {
        val response =
            request(
                "POST",
                "/print",
                auth + ("Content-Type" to "application/pdf"),
                pdf,
                query = mapOf("copies" to "2", "paperWidth" to "80"),
            )
        assertEquals(202, response.status)
        val json = JSONObject(String(response.body))
        assertEquals(42, json.getLong("jobId"))
        assertEquals("PENDING", json.getString("state"))
        val (body, options) = backend.received.single()
        assertArrayEquals(pdf, body)
        assertEquals(PrintOptions(null, 2, 80, false), options)
    }

    @Test
    fun nonPdfIsRejected() {
        val response = request("POST", "/print", auth + ("Content-Type" to "application/pdf"), "<html></html>".toByteArray())
        assertEquals(415, response.status)
        assertEquals(0, backend.received.size)
    }

    @Test
    fun invalidOptionsAreRejected() {
        assertEquals(400, request("POST", "/print", auth, pdf, mapOf("copies" to "0")).status)
        assertEquals(400, request("POST", "/print", auth, pdf, mapOf("paperWidth" to "72")).status)
        assertEquals(400, request("POST", "/print", auth, pdf, mapOf("printerId" to "nope")).status)
    }

    @Test
    fun missingDefaultPrinterIs503() {
        backend.defaultPrinter = null
        assertEquals(503, request("POST", "/print", auth, pdf).status)
    }

    @Test
    fun jsonBase64Body() {
        val json =
            JSONObject()
                .put("pdf", "data:application/pdf;base64," + Base64.getEncoder().encodeToString(pdf))
                .put("printerId", "AA:BB")
                .put("copies", 3)
        val response = request("POST", "/print", auth + ("Content-Type" to "application/json"), json.toString().toByteArray())
        assertEquals(202, response.status)
        val (body, options) = backend.received.single()
        assertArrayEquals(pdf, body)
        assertEquals(PrintOptions("AA:BB", 3, 0, false), options)
    }

    @Test
    fun multipartBody() {
        val boundary = "----odooBoundary"
        val out = ByteArrayOutputStream()
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"copies\"\r\n\r\n2\r\n".toByteArray())
        out.write(
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"INV-001.pdf\"\r\nContent-Type: application/pdf\r\n\r\n"
                .toByteArray(),
        )
        out.write(pdf)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val response =
            request("POST", "/print", auth + ("Content-Type" to "multipart/form-data; boundary=$boundary"), out.toByteArray())
        assertEquals(202, response.status)
        val (body, options) = backend.received.single()
        assertArrayEquals(pdf, body)
        assertEquals(2, options.copies)
    }

    @Test
    fun preflightAllowsPrivateNetworkAccess() {
        val response =
            request(
                "OPTIONS",
                "/print",
                mapOf(
                    "Origin" to "https://mycompany.odoo.com",
                    "Access-Control-Request-Method" to "POST",
                    "Access-Control-Request-Headers" to "content-type,x-print-token",
                    "Access-Control-Request-Private-Network" to "true",
                ),
            )
        assertEquals(204, response.status)
        assertEquals("https://mycompany.odoo.com", response.headers["Access-Control-Allow-Origin"])
        assertEquals("true", response.headers["Access-Control-Allow-Private-Network"])
        assertEquals("content-type,x-print-token", response.headers["Access-Control-Allow-Headers"])
    }

    @Test
    fun originAllowList() {
        backend.origins = listOf("https://mycompany.odoo.com/")
        val ok = request("GET", "/printers", auth + ("Origin" to "https://mycompany.odoo.com"))
        assertEquals(200, ok.status)
        assertEquals("https://mycompany.odoo.com", ok.headers["Access-Control-Allow-Origin"])
        val blocked = request("GET", "/printers", auth + ("Origin" to "https://evil.example"))
        assertEquals(403, blocked.status)
        assertNull(blocked.headers["Access-Control-Allow-Origin"])
    }

    @Test
    fun jobsEndpoints() {
        val job = request("GET", "/jobs/42", auth)
        assertEquals(200, job.status)
        assertEquals("COMPLETED", JSONObject(String(job.body)).getString("state"))
        assertEquals(JSONObject.NULL, JSONObject(String(job.body)).get("error"))
        assertEquals(404, request("GET", "/jobs/7", auth).status)
        assertEquals(409, request("DELETE", "/jobs/42", auth).status)
        assertEquals(404, request("GET", "/nope", auth).status)
    }

    @Test
    fun printersList() {
        val response = request("GET", "/printers", auth)
        val array = JSONArray(String(response.body))
        assertEquals("AA:BB", array.getJSONObject(0).getString("id"))
    }

    @Test
    fun isPdfDetection() {
        assertEquals(true, PrintApi.isPdf(pdf))
        assertEquals(true, PrintApi.isPdf("﻿%PDF-1.7".toByteArray()))
        assertEquals(false, PrintApi.isPdf("%PD".toByteArray()))
    }

    // ---- real socket round trips through MiniHttpServer ----

    @Test
    fun serverRoundTripWithContentLengthAndExpectContinue() {
        MiniHttpServer.withTestServer(handler = api::handle) { port ->
            val connection = URL("http://127.0.0.1:$port/print?copies=1").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/pdf")
            connection.setRequestProperty("X-Print-Token", "secret-token")
            connection.setRequestProperty("Expect", "100-continue")
            connection.setFixedLengthStreamingMode(pdf.size)
            connection.outputStream.use { it.write(pdf) }
            assertEquals(202, connection.responseCode)
            assertEquals(42, JSONObject(connection.inputStream.readBytes().decodeToString()).getLong("jobId"))
        }
        assertArrayEquals(pdf, backend.received.single().first)
    }

    @Test
    fun serverHandlesChunkedBodies() {
        MiniHttpServer.withTestServer(handler = api::handle) { port ->
            val connection = URL("http://127.0.0.1:$port/print").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("X-Print-Token", "secret-token")
            connection.setChunkedStreamingMode(7)
            connection.outputStream.use { it.write(pdf) }
            assertEquals(202, connection.responseCode)
        }
        assertArrayEquals(pdf, backend.received.single().first)
    }

    @Test
    fun serverRejectsOversizedBodiesBeforeReading() {
        MiniHttpServer.withTestServer(maxBodyBytes = 10, handler = api::handle) { port ->
            Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().write(
                    "POST /print HTTP/1.1\r\nHost: x\r\nContent-Length: 1000\r\n\r\n".toByteArray(),
                )
                val reply = socket.getInputStream().readBytes().decodeToString()
                assertEquals("HTTP/1.1 413 Payload Too Large", reply.lineSequence().first())
            }
        }
    }
}
