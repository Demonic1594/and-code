package com.yugahashimoto.andcode.core.api

import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The 1.x server's worktree API, which a remote OpenCode chat's own worktree is made through. */
class OpenCodeApiClientWorktreeTest {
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
    fun `worktrees are made and removed through the experimental worktree api`() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"name":"fix-ab12","branch":"opencode/fix-ab12","directory":"/data/wt/fix-ab12"}"""))
            server.enqueue(MockResponse().setBody("true"))
            server.enqueue(MockResponse().setBody("false"))
            val client = client()

            val worktree = client.createWorktree("/repo", "fix-ab12")
            client.removeWorktree("/repo", "/data/wt/fix-ab12")
            val refused = runCatching { client.removeWorktree("/repo", "/data/wt/fix-ab12") }

            assertEquals(OpenCodeWorktree("/data/wt/fix-ab12", "fix-ab12", "opencode/fix-ab12"), worktree)
            val create = server.takeRequest()
            assertEquals("POST", create.method)
            assertEquals("/experimental/worktree?directory=%2Frepo", create.path)
            assertEquals("fix-ab12", Json.parseToJsonElement(create.body.readUtf8()).jsonObject["name"]!!.jsonPrimitive.content)
            val remove = server.takeRequest()
            assertEquals("DELETE", remove.method)
            assertEquals("/experimental/worktree?directory=%2Frepo", remove.path)
            assertEquals(
                "/data/wt/fix-ab12",
                Json.parseToJsonElement(remove.body.readUtf8()).jsonObject["directory"]!!.jsonPrimitive.content,
            )
            assertTrue(refused.isFailure)
        }

    @Test
    fun `a project's worktrees are its sandboxes`() =
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"id":"p1","worktree":"/repo","sandboxes":["/data/wt/a"]}"""))
            val client = client()

            val project = client.currentProject("/repo")

            assertEquals(listOf("/data/wt/a"), client.worktrees(project))
        }

    private fun client(): OpenCodeApiClient =
        OpenCodeApiClient(
            ConnectionProfile(
                id = "test",
                name = "Test",
                baseUrl = server.url("/").toString(),
                username = "opencode",
                password = null,
                allowInsecureLan = true,
            ),
            OkHttpClient(),
        )
}
