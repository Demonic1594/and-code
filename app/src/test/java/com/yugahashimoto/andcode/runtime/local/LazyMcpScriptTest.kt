package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `andcode-mcp-lazy` (assets/scripts/andcode-mcp-lazy.sh), the stand-in every agent starts in place of
 * a built-in MCP server: it must answer the opening requests exactly as the server would, start the
 * server only for a request it can't answer, and then pass that request and everything after it on.
 * Runs the chat server under the host's bash and python3, with python3 behind a wrapper that counts
 * how often it starts.
 */
class LazyMcpScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var starts: File
    private lateinit var python: File

    @Before
    fun setUp() {
        assumeTrue("needs bash and python3", runs("bash", "-c", "command -v python3"))
        starts = temp.newFile("starts.log")
        python =
            temp.newFile("python").apply {
                writeText("#!/bin/bash\necho started >> '${starts.absolutePath}'\nexec python3 \"\$@\"\n")
                setExecutable(true)
            }
    }

    @Test
    fun `the opening requests get the server's own answers without keeping a server running`() {
        // OpenCode's probe comes first, as it does on every connection.
        val opening = listOf(SERVER_DISCOVER, INITIALIZE, INITIALIZED, TOOLS_LIST, PING, RESOURCES_LIST)
        val direct = serve(listOf("python3", "-I", chatServer.absolutePath), opening)
        // Once to learn the answers; afterwards from the cache, with no server at all.
        listOf(1, 1).forEach { expectedStarts ->
            val lazy = serve(lazyCommand(), opening)
            assertEquals(direct.size, lazy.size)
            direct.zip(lazy).forEach { (server, stub) -> assertEquals(plain(JSONObject(server)), plain(JSONObject(stub))) }
            assertEquals(expectedStarts, starts.readLines().size)
        }
    }

    @Test
    fun `the server discover probe is answered without starting the server`() {
        // OpenCode 2.6 sends it as the first request of each connection, before initialize, to learn what the
        // server supports. No built-in server has the method: each answers "method not found". Handed over, it
        // started the server for every built-in server on every connection.
        val direct = serve(listOf("python3", "-I", chatServer.absolutePath), listOf(SERVER_DISCOVER))
        val lazy = serve(lazyCommand(), listOf(SERVER_DISCOVER))

        assertEquals(direct.size, lazy.size)
        direct.zip(lazy).forEach { (server, stub) -> assertEquals(plain(JSONObject(server)), plain(JSONObject(stub))) }
        assertEquals(0, starts.readLines().size)
    }

    @Test
    fun `a change to a module beside the server asks the server again`() {
        val folder = temp.newFolder("bin")
        val server = chatServer.copyTo(File(folder, chatServer.name))
        val module = File(folder, "andcode-chat-extra.py").apply { writeText("# one\n") }
        val command = listOf("bash", lazyScript.absolutePath, server.absolutePath)
        serve(command, listOf(INITIALIZE, TOOLS_LIST))
        serve(command, listOf(INITIALIZE, TOOLS_LIST))
        assertEquals(1, starts.readLines().size)
        module.writeText("# two\n")
        serve(command, listOf(INITIALIZE, TOOLS_LIST))
        assertEquals(2, starts.readLines().size)
    }

    @Test
    fun `a tool call starts the server, which answers it and everything after it`() {
        val replies =
            serve(lazyCommand(), listOf(INITIALIZE, INITIALIZED, TOOLS_LIST, call(""""abc-1""""), call("7"), PING))
                .map(::JSONObject)
        assertEquals(listOf("1", "2", "abc-1", "7", "9"), replies.map { it.get("id").toString() })
        replies.filter { it.has("result") && it.getJSONObject("result").has("content") }.let { calls ->
            assertEquals(2, calls.size)
            calls.forEach { assertTrue(it.toString(), !it.getJSONObject("result").optBoolean("isError")) }
        }
        // The cache warm-up, then the server itself for the tool calls.
        assertEquals(2, starts.readLines().size)
    }

    @Test
    fun `an id or message it can't read for certain goes to the server unread`() {
        val odd = """{"jsonrpc":"2.0","id":{"weird":1},"method":"tools/list","params":{}}"""
        val replies = serve(lazyCommand(), listOf(odd)).map(::JSONObject)
        assertEquals(1, replies.size)
        assertEquals(JSONObject("""{"weird":1}""").toString(), replies[0].get("id").toString())
        assertTrue(replies[0].toString(), replies[0].has("result"))
    }

    /** The value as maps and lists, so two encodings of the same JSON compare equal. */
    private fun plain(value: Any?): Any? =
        when (value) {
            is JSONObject -> value.keys().asSequence().sorted().associateWith { plain(value.get(it)) }
            is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
            else -> value
        }

    private fun lazyCommand(): List<String> = listOf("bash", lazyScript.absolutePath, chatServer.absolutePath)

    private fun serve(
        command: List<String>,
        requests: List<String>,
    ): List<String> {
        val input = temp.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val process =
            ProcessBuilder(command)
                .redirectInput(input)
                .apply {
                    environment()["ANDCODE_MCP_PYTHON"] = python.absolutePath
                    environment()["ANDCODE_MCP_LAZY_CACHE"] = File(temp.root, "cache").absolutePath
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        val errors = process.errorStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output + errors }
        return output.lines().filter(String::isNotBlank)
    }

    private fun runs(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        // Claude Code puts params before the id; the answers must not depend on the order.
        const val INITIALIZE =
            """{"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},""" +
                """"clientInfo":{"name":"test","version":"1"}},"jsonrpc":"2.0","id":1}"""
        const val INITIALIZED = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        const val TOOLS_LIST = """{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""
        const val PING = """{"jsonrpc":"2.0","id":9,"method":"ping"}"""
        const val RESOURCES_LIST = """{"jsonrpc":"2.0","id":3,"method":"resources/list"}"""

        // OpenCode 2.6's probe, with the string id it uses, shortened.
        const val SERVER_DISCOVER =
            """{"jsonrpc":"2.0","id":"server-discover-probe-1","method":"server/discover",""" +
                """"params":{"_meta":{"io.modelcontextprotocol/clientInfo":{"name":"opencode","version":"2.6.1"}}}}"""

        fun call(id: String): String =
            """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"andcode_message_user",""" +
                """"arguments":{"message":"hello"}}}"""

        fun asset(name: String): File =
            listOf("src/main/assets/scripts/$name", "app/src/main/assets/scripts/$name").map(::File).first(File::isFile)

        val lazyScript: File = asset("andcode-mcp-lazy.sh")
        val chatServer: File = asset("andcode-chat-mcp.py")
    }
}
