package com.yugahashimoto.andcode.core.api

import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Which sessions each OpenCode protocol reports as running, read when the event stream reopens. */
class OpenCodeBusySessionsTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `busy sessions are the ones session status lists as not idle`() =
        runBlocking {
            server.enqueue(
                json(
                    """
                    {
                      "ses_a": {"type": "busy"},
                      "ses_b": {"type": "retry", "attempt": 1, "message": "rate limited", "next": 5},
                      "ses_c": {"type": "idle"}
                    }
                    """.trimIndent(),
                ),
            )

            val busy = OpenCodeApiClient(profile(), OkHttpClient()).busySessionIds("/repo")

            assertEquals(setOf("ses_a", "ses_b"), busy)
            val url = server.takeRequest().requestUrl!!
            assertEquals("/session/status", url.encodedPath)
            assertEquals("/repo", url.queryParameter("directory"))
        }

    @Test
    fun `busy sessions are the ones the v2 server lists as active`() =
        runBlocking {
            server.enqueue(json("""{"data":{"ses_a":{"type":"running"},"ses_b":{"type":"running"}}}"""))

            val busy = OpenCodeV2ApiClient(profile(), OkHttpClient()).busySessionIds("/repo")

            assertEquals(setOf("ses_a", "ses_b"), busy)
            val url = server.takeRequest().requestUrl!!
            assertEquals("/api/session/active", url.encodedPath)
            assertEquals("/repo", url.queryParameter("directory"))
        }

    private fun profile() =
        ConnectionProfile(
            id = "test",
            name = "Test",
            baseUrl = server.url("/").toString(),
            username = "opencode",
            password = "secret",
            allowInsecureLan = true,
        )

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
