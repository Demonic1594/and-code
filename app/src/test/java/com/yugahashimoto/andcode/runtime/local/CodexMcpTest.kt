package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `listJson` is verbatim `codex mcp list --json` output (codex-cli 0.142.5) for one stdio and one HTTP server. */
class CodexMcpTest {
    private val listJson =
        """
        [
          {"name":"fs","enabled":true,"disabled_reason":null,
           "transport":{"type":"stdio","command":"npx","args":["-y","@modelcontextprotocol/server-filesystem","/workspace"],
                        "env":null,"env_vars":[],"cwd":null},
           "startup_timeout_sec":null,"tool_timeout_sec":null,"auth_status":"unsupported"},
          {"name":"web","enabled":true,"disabled_reason":null,
           "transport":{"type":"streamable_http","url":"https://example.com/mcp","bearer_token_env_var":null,
                        "http_headers":null,"env_http_headers":null},
           "startup_timeout_sec":null,"tool_timeout_sec":null,"auth_status":"unsupported"}
        ]
        """.trimIndent()

    @Test
    fun `parses a stdio server with its full command line`() {
        val fs = CodexMcp.parseList(listJson).first { it.name == "fs" }

        assertEquals("local", fs.type)
        assertEquals("npx -y @modelcontextprotocol/server-filesystem /workspace", fs.command)
        assertNull(fs.url)
        assertEquals("enabled", fs.status)
    }

    @Test
    fun `parses a streamable HTTP server as remote`() {
        val web = CodexMcp.parseList(listJson).first { it.name == "web" }

        assertEquals("remote", web.type)
        assertEquals("https://example.com/mcp", web.url)
        assertNull(web.command)
    }

    @Test
    fun `an empty list reads as no servers`() {
        assertTrue(CodexMcp.parseList("[]").isEmpty())
    }

    @Test
    fun `output that is not a JSON array reads as no servers`() {
        assertTrue(CodexMcp.parseList("No MCP servers configured yet.").isEmpty())
        assertTrue(CodexMcp.parseList("").isEmpty())
    }

    @Test
    fun `a disabled server reports its reason`() {
        val servers =
            CodexMcp.parseList(
                """[{"name":"x","enabled":false,"disabled_reason":"requirements",
                    "transport":{"type":"stdio","command":"x","args":[]}}]""",
            )

        assertEquals("disabled", servers.single().status)
        assertEquals("requirements", servers.single().error)
    }

    @Test
    fun `add uses --url for a remote server and quotes the name`() {
        assertEquals(
            "/usr/local/bin/codex mcp add 'my server' --url 'https://example.com/mcp' 2>&1",
            CodexMcp.addScript("my server", "https://example.com/mcp", null),
        )
    }

    @Test
    fun `add passes a local command line through after --`() {
        assertEquals(
            "/usr/local/bin/codex mcp add 'fs' -- npx -y server /workspace 2>&1",
            CodexMcp.addScript("fs", null, "npx -y server /workspace"),
        )
    }

    @Test
    fun `add needs a URL or a command`() {
        assertNull(CodexMcp.addScript("fs", null, " "))
    }

    @Test
    fun `remove quotes a name containing a single quote`() {
        assertEquals("/usr/local/bin/codex mcp remove 'it'\\''s' 2>&1", CodexMcp.removeScript("it's"))
    }

    @Test
    fun `every built-in server is registered as command-line overrides`() {
        assertEquals(EXPECTED_OVERRIDES, CodexMcp.BUILT_IN_OVERRIDES)
        assertEquals(BUILT_IN_SERVERS.map { it.first }.toSet(), CodexMcp.BUILT_IN)
        // The same servers, scripts and timeouts every other agent gets from the installer.
        assertEquals(AgentMcpConfig.BUILT_IN, CodexMcp.BUILT_IN)
    }

    @Test
    fun `every override is a -c pair`() {
        val arguments = CodexMcp.builtInConfigArguments()

        assertEquals(CodexMcp.BUILT_IN_OVERRIDES.size * 2, arguments.size)
        arguments.chunked(2).forEach { (flag, value) ->
            assertEquals("-c", flag)
            assertTrue(value, CodexMcp.BUILT_IN.any { value.startsWith("mcp_servers.$it.") })
        }
    }

    @Test
    fun `listing passes the built-in overrides so the screen shows the built-in tools`() {
        assertEquals(
            "/usr/local/bin/codex " +
                EXPECTED_OVERRIDES.joinToString("") { "'-c' '$it' " } +
                "mcp list --json 2>/dev/null",
            CodexMcp.LIST_SCRIPT,
        )
        assertTrue(CodexMcp.LIST_SCRIPT.contains("'-c' 'mcp_servers.and-code-files.tool_timeout_sec=120' "))
    }

    @Test
    fun `the built-in server parses like any stdio server`() {
        val server =
            CodexMcp.parseList(
                """[{"name":"and-code-files","enabled":true,"disabled_reason":null,
                    "transport":{"type":"stdio","command":"/usr/local/bin/andcode-files-mcp.py","args":[],
                                 "env":null,"env_vars":[],"cwd":null},
                    "startup_timeout_sec":30.0,"tool_timeout_sec":120.0,"auth_status":"unsupported"}]""",
            ).single()

        assertEquals("and-code-files", server.name)
        assertEquals("local", server.type)
        assertEquals("/usr/local/bin/andcode-files-mcp.py", server.command)
        assertEquals("enabled", server.status)
    }

    @Test
    fun `a built-in server cannot be removed or replaced`() {
        val removal = assertThrows(IllegalArgumentException::class.java) { CodexMcp.removeScript("and-code-files") }
        assertEquals("and-code-files is a built-in AndCode server and cannot be removed", removal.message)
        assertThrows(IllegalArgumentException::class.java) { CodexMcp.addScript(" and-code-files ", null, "npx x") }
        assertThrows(IllegalArgumentException::class.java) { CodexMcp.addScript("and-code-files", "https://example.com/mcp", null) }
    }

    private companion object {
        /** Every built-in server with its script and tool timeout in seconds, as the installer registers them. */
        val BUILT_IN_SERVERS =
            listOf(
                Triple("and-code-browser", "andcode-browser-mcp.py", 120),
                Triple("and-code-schedule", "andcode-schedule-mcp.py", 120),
                Triple("and-code-settings", "andcode-settings-mcp.py", 120),
                Triple("and-code-android", "andcode-android-mcp.py", 1020),
                Triple("and-code-files", "andcode-files-mcp.py", 120),
                Triple("and-code-chat", "andcode-chat-mcp.py", 30),
                Triple("and-code-sessions", "andcode-sessions-mcp.py", 120),
                Triple("and-code-checkpoints", "andcode-checkpoint-mcp.py", 360),
                Triple("and-code-deps", "andcode-deps-mcp.py", 120),
                Triple("and-code-run", "andcode-run-mcp.py", 120),
                Triple("and-code-watch", "andcode-watch-mcp.py", 120),
            )

        val EXPECTED_OVERRIDES =
            BUILT_IN_SERVERS.flatMap { (name, script, timeoutSeconds) ->
                listOf(
                    "mcp_servers.$name.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                    "mcp_servers.$name.args=[\"/usr/local/bin/$script\"]",
                    "mcp_servers.$name.startup_timeout_sec=30",
                    "mcp_servers.$name.tool_timeout_sec=$timeoutSeconds",
                )
            }
    }
}
