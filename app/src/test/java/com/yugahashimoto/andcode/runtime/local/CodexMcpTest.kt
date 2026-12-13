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
    fun `the shared file, chat, run and watch tools are registered as command-line overrides`() {
        assertEquals(
            listOf(
                "mcp_servers.and-code-files.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                "mcp_servers.and-code-files.args=[\"/usr/local/bin/andcode-files-mcp.py\"]",
                "mcp_servers.and-code-files.startup_timeout_sec=30",
                "mcp_servers.and-code-files.tool_timeout_sec=120",
                "mcp_servers.and-code-chat.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                "mcp_servers.and-code-chat.args=[\"/usr/local/bin/andcode-chat-mcp.py\"]",
                "mcp_servers.and-code-chat.startup_timeout_sec=30",
                "mcp_servers.and-code-chat.tool_timeout_sec=30",
                "mcp_servers.and-code-run.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                "mcp_servers.and-code-run.args=[\"/usr/local/bin/andcode-run-mcp.py\"]",
                "mcp_servers.and-code-run.startup_timeout_sec=30",
                "mcp_servers.and-code-run.tool_timeout_sec=120",
                "mcp_servers.and-code-sessions.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                "mcp_servers.and-code-sessions.args=[\"/usr/local/bin/andcode-sessions-mcp.py\"]",
                "mcp_servers.and-code-sessions.startup_timeout_sec=30",
                "mcp_servers.and-code-sessions.tool_timeout_sec=120",
                "mcp_servers.and-code-watch.command=\"/usr/local/bin/andcode-mcp-lazy\"",
                "mcp_servers.and-code-watch.args=[\"/usr/local/bin/andcode-watch-mcp.py\"]",
                "mcp_servers.and-code-watch.startup_timeout_sec=30",
                "mcp_servers.and-code-watch.tool_timeout_sec=120",
            ),
            CodexMcp.BUILT_IN_OVERRIDES,
        )
        assertEquals(
            setOf("and-code-files", "and-code-chat", "and-code-run", "and-code-sessions", "and-code-watch"),
            CodexMcp.BUILT_IN,
        )
        // The same servers, scripts and timeouts every other agent gets from the installer.
        assertTrue(AgentMcpConfig.BUILT_IN.containsAll(CodexMcp.BUILT_IN))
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
                "'-c' 'mcp_servers.and-code-files.command=\"/usr/local/bin/andcode-mcp-lazy\"' " +
                "'-c' 'mcp_servers.and-code-files.args=[\"/usr/local/bin/andcode-files-mcp.py\"]' " +
                "'-c' 'mcp_servers.and-code-files.startup_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-files.tool_timeout_sec=120' " +
                "'-c' 'mcp_servers.and-code-chat.command=\"/usr/local/bin/andcode-mcp-lazy\"' " +
                "'-c' 'mcp_servers.and-code-chat.args=[\"/usr/local/bin/andcode-chat-mcp.py\"]' " +
                "'-c' 'mcp_servers.and-code-chat.startup_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-chat.tool_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-run.command=\"/usr/local/bin/andcode-mcp-lazy\"' " +
                "'-c' 'mcp_servers.and-code-run.args=[\"/usr/local/bin/andcode-run-mcp.py\"]' " +
                "'-c' 'mcp_servers.and-code-run.startup_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-run.tool_timeout_sec=120' " +
                "'-c' 'mcp_servers.and-code-sessions.command=\"/usr/local/bin/andcode-mcp-lazy\"' " +
                "'-c' 'mcp_servers.and-code-sessions.args=[\"/usr/local/bin/andcode-sessions-mcp.py\"]' " +
                "'-c' 'mcp_servers.and-code-sessions.startup_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-sessions.tool_timeout_sec=120' " +
                "'-c' 'mcp_servers.and-code-watch.command=\"/usr/local/bin/andcode-mcp-lazy\"' " +
                "'-c' 'mcp_servers.and-code-watch.args=[\"/usr/local/bin/andcode-watch-mcp.py\"]' " +
                "'-c' 'mcp_servers.and-code-watch.startup_timeout_sec=30' " +
                "'-c' 'mcp_servers.and-code-watch.tool_timeout_sec=120' " +
                "mcp list --json 2>/dev/null",
            CodexMcp.LIST_SCRIPT,
        )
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
}
