package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatToolsTest {
    @Test
    fun `Claude Code is handed every tool of the server by name, in every permission mode`() {
        assertEquals(
            listOf(
                "mcp__and-code-sessions__sessions_list",
                "mcp__and-code-sessions__session_read",
                "mcp__and-code-sessions__session_send",
                "mcp__and-code-sessions__session_wait",
                "mcp__and-code-sessions__session_create",
            ),
            AgentChatTools.CLAUDE_TOOL_NAMES,
        )
        // Not because they are harmless: the app asks for each chat itself, with more on the card
        // than Claude Code's own prompt would show.
        ClaudePermissionMode.entries.forEach { mode ->
            assertTrue(mode.name, mode.sessionAllowedTools.containsAll(AgentChatTools.CLAUDE_TOOL_NAMES))
        }
    }

    @Test
    fun `every agent gets the server, and none of them can remove it`() {
        assertTrue(LocalRuntimeInstaller.SESSIONS_MCP_NAME in AgentMcpConfig.BUILT_IN)
        assertTrue(LocalRuntimeInstaller.SESSIONS_MCP_NAME in CodexMcp.BUILT_IN)
    }
}
