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
 * itself; before, those ended the process and every later tool call in the chat failed. And only the
 * core tools are marked to load upfront in Claude Code.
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
            val lines = listOf(INITIALIZE, "not json", BATCH, "42", "null", POSITIONAL, LIST_ARGUMENTS, PING)
            val replies = serve(server, lines).map(::JSONObject)
            val byId = replies.associateBy { it.opt("id")?.toString() }
            assertTrue("${server.name} stopped serving: $replies", byId.containsKey("99"))
            for (id in listOf("7", "8")) {
                val error = byId[id]?.optJSONObject("error")
                assertEquals("${server.name} answered request $id with $replies", -32602, error?.optInt("code"))
            }
        }
    }

    @Test
    fun `only the core tools load upfront in Claude Code, and they stay small`() {
        assumeTrue("needs python3", runs("python3", "--version"))
        val upfront = mutableMapOf<String, Int>()
        for (server in scripts.listFiles { file -> file.name.matches(Regex("andcode-.+-mcp\\.py")) }!!) {
            val reply = serve(server, listOf(INITIALIZE, TOOLS_LIST)).map(::JSONObject).first { it.optInt("id") == 2 }
            val tools = reply.getJSONObject("result").getJSONArray("tools")
            for (index in 0 until tools.length()) {
                val tool = tools.getJSONObject(index)
                if (tool.optJSONObject("_meta")?.optBoolean("anthropic/alwaysLoad") == true) {
                    upfront[tool.getString("name")] = tool.toString().length
                }
            }
        }
        assertEquals(
            setOf(
                "andcode_message_user",
                "files_check",
                "files_edit",
                "files_find_references",
                "files_find_symbol",
                "files_impact",
                "files_project_map",
                "files_read_slices",
                "files_read_symbol",
                "files_repo_profile",
                "files_search",
                "run_shell",
            ),
            upfront.keys,
        )
        // Claude Code sends these with every request instead of finding them through its tool search,
        // so they are kept to about 4k tokens; the other tools stay deferred.
        assertTrue("${upfront.values.sum()} characters load upfront", upfront.values.sum() < UPFRONT_BUDGET_CHARS)
    }

    private fun serve(
        server: File,
        requests: List<String>,
    ): List<String> {
        val input = temp.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val home = temp.newFolder()
        val process =
            ProcessBuilder("python3", "-I", "-B", server.absolutePath)
                .redirectInput(input)
                .redirectError(File("/dev/null"))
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
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{}}}"""
        const val BATCH = """[{"jsonrpc":"2.0","id":5,"method":"ping"}]"""
        const val POSITIONAL = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":[1,2]}"""
        const val LIST_ARGUMENTS = """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"x","arguments":[1]}}"""
        const val PING = """{"jsonrpc":"2.0","id":99,"method":"ping"}"""
        const val TOOLS_LIST = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
        const val UPFRONT_BUDGET_CHARS = 18_000
    }
}
