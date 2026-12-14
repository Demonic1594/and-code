package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Every built-in MCP server keeps serving after a line it can't use. The lazy launcher passes a line it
 * can't read on to the server unread, so a batch, a bare value or positional params reach the server
 * itself; before, those ended the process and every later tool call in the chat failed.
 */
class McpProtocolScriptTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `each server answers after a batch, a bare value, positional params and arguments that are not an object`() {
        assumeTrue("needs python3", runs("python3", "--version"))
        val servers = scripts.listFiles { file -> file.name.matches(Regex("andcode-.+-mcp\\.py")) }!!.sortedBy(File::getName)
        assertTrue("found ${servers.size} servers", servers.size >= 11)
        for (server in servers) {
            val replies = serve(server, listOf(INITIALIZE, "not json", BATCH, "42", "null", POSITIONAL, LIST_ARGUMENTS, PING)).map(::JSONObject)
            val byId = replies.associateBy { it.opt("id")?.toString() }
            assertTrue("${server.name} stopped serving: $replies", byId.containsKey("99"))
            for (id in listOf("7", "8")) {
                val error = byId[id]?.optJSONObject("error")
                assertEquals("${server.name} answered request $id with $replies", -32602, error?.optInt("code"))
            }
        }
    }

    private fun serve(
        server: File,
        requests: List<String>,
    ): List<String> {
        val input = temp.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val home = temp.newFolder()
        val process =
            ProcessBuilder("python3", "-I", server.absolutePath)
                .redirectInput(input)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    environment()["HOME"] = home.absolutePath
                    environment()["ANDCODE_WORKSPACE"] = home.absolutePath
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "${server.name} did not stop: $output" }
        return output.lines().filter(String::isNotBlank)
    }

    private fun runs(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val scripts: File =
            listOf("src/main/assets/scripts", "app/src/main/assets/scripts").map(::File).first(File::isDirectory)

        const val INITIALIZE =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}"""
        const val BATCH = """[{"jsonrpc":"2.0","id":5,"method":"ping"}]"""
        const val POSITIONAL = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":[1,2]}"""
        const val LIST_ARGUMENTS = """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"x","arguments":[1]}}"""
        const val PING = """{"jsonrpc":"2.0","id":99,"method":"ping"}"""
    }
}
