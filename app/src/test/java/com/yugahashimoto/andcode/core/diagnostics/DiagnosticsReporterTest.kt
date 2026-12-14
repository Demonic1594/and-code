package com.yugahashimoto.andcode.core.diagnostics

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsReporterTest {
    private val server = MockWebServer().apply { start() }
    private val reporter = DiagnosticsReporter(endpoint = server.url("/rest/v1/diagnostic_reports").toString(), apiKey = "key")
    private val report = DiagnosticsReport("1.2.3", "release", "Pixel 8", "15 (API 35)", "# AndCode Diagnostics")

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `a report goes to the table with the key in apikey only`() {
        server.enqueue(MockResponse().setResponseCode(201))

        assertTrue(runBlocking { reporter.send(report, installId = { ID }) })

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/rest/v1/diagnostic_reports", request.path)
        assertEquals("key", request.getHeader("apikey"))
        // A publishable key is not a JWT, so it is not sent as one.
        assertNull(request.getHeader("Authorization"))
        assertEquals("return=minimal", request.getHeader("Prefer"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("manual", body["kind"]?.jsonPrimitive?.content)
        assertEquals(ID, body["install_id"]?.jsonPrimitive?.content)
        assertEquals("1.2.3", body["app_version"]?.jsonPrimitive?.content)
        assertEquals("release", body["build_type"]?.jsonPrimitive?.content)
        assertEquals("Pixel 8", body["device_model"]?.jsonPrimitive?.content)
        assertEquals("15 (API 35)", body["android_version"]?.jsonPrimitive?.content)
        assertEquals("# AndCode Diagnostics", body["body"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a refused report is not reported as sent`() {
        server.enqueue(MockResponse().setResponseCode(401))

        assertFalse(runBlocking { reporter.send(report, installId = { ID }) })
    }

    @Test
    fun `an unreachable server is not reported as sent`() {
        server.shutdown()

        assertFalse(runBlocking { reporter.send(report, installId = { ID }) })
    }

    @Test
    fun `a body over the table's limit is cut down to fit`() {
        val long = "x".repeat(DiagnosticsReporter.MAX_BODY_CHARS + 10)
        val cut = DiagnosticsReporter.truncate(long)
        assertTrue(cut.length < 64 * 1024)
        assertTrue(cut.endsWith("(truncated)"))
        assertEquals("short", DiagnosticsReporter.truncate("short"))
    }

    private companion object {
        const val ID = "00000000-0000-4000-8000-000000000000"
    }
}
