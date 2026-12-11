package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The guest's `and-code-chat` MCP server (`andcode-chat-mcp.py`), run under the host's python3 over
 * its stdio loop. It only acknowledges the call; the app shows the message. Skipped where python3
 * is missing.
 */
class ChatMcpScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        // Only whether python3 starts: a broken script must fail the tests, not skip them.
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
    }

    @Test
    fun `it lists one read-only tool that takes a message`() {
        val replies = serve(INITIALIZE, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")

        val server = replies[0].getJSONObject("result").getJSONObject("serverInfo")
        assertEquals(LocalRuntimeInstaller.CHAT_MCP_NAME, server.getString("name"))
        val tool = replies[1].getJSONObject("result").getJSONArray("tools").getJSONObject(0)
        assertEquals(AgentMessages.TOOL_NAME, tool.getString("name"))
        assertEquals("message", tool.getJSONObject("inputSchema").getJSONArray("required").getString(0))
        // Codex asks before any MCP call that is not marked read-only.
        assertTrue(tool.getJSONObject("annotations").getBoolean("readOnlyHint"))
    }

    @Test
    fun `a message is acknowledged at once so the turn goes on`() {
        val reply = call("""{"message":"Opened PR #42; now fixing the failing test."}""")

        assertFalse(reply.toString(), reply.optBoolean("isError"))
        assertTrue(text(reply), text(reply).startsWith("Sent."))
    }

    @Test
    fun `an empty or missing message is refused`() {
        listOf("""{"message":"   "}""", "{}", """{"message":7}""").forEach { arguments ->
            val reply = call(arguments)
            assertTrue(arguments, reply.optBoolean("isError"))
            assertTrue(text(reply), text(reply).contains("non-empty"))
        }
    }

    @Test
    fun `a message too long for a notification is refused with the limit`() {
        val reply = call(JSONObject().put("message", "x".repeat(4_001)).toString())

        assertTrue(reply.optBoolean("isError"))
        assertTrue(text(reply), text(reply).contains("4000"))
    }

    @Test
    fun `notifications get no reply and unknown methods an error`() {
        val replies =
            serve(
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":9,"method":"resources/list"}""",
            )

        assertEquals(1, replies.size)
        assertEquals(-32601, replies[0].getJSONObject("error").getInt("code"))
    }

    private fun call(arguments: String): JSONObject {
        val request =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 2)
                .put("method", "tools/call")
                .put("params", JSONObject().put("name", AgentMessages.TOOL_NAME).put("arguments", JSONObject(arguments)))
        return serve(INITIALIZE, request.toString())[1].getJSONObject("result")
    }

    private fun text(result: JSONObject): String = result.getJSONArray("content").getJSONObject(0).getString("text")

    /** Feeds [requests] to the server's stdio loop and returns its replies. */
    private fun serve(vararg requests: String): List<JSONObject> {
        val input = folder.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        // -B: running the script must not leave a __pycache__ beside it in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", script.absolutePath).redirectInput(input).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.lines().filter(String::isNotBlank).map(::JSONObject)
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        const val INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""

        val script: File =
            listOf("src/main/assets/scripts/andcode-chat-mcp.py", "app/src/main/assets/scripts/andcode-chat-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
