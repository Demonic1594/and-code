package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMessagesTest {
    private val input = JsonObject(mapOf("message" to JsonPrimitive("  Opened PR #42.  ")))

    @Test
    fun `the tool is recognised however each runtime names it`() {
        listOf(
            // Codex
            "andcode_message_user",
            // OpenCode
            "and-code-chat_andcode_message_user",
            // Claude Code
            "mcp__and-code-chat__andcode_message_user",
            // Antigravity, should it prefix the server
            "mcp_and-code-chat_andcode_message_user",
        ).forEach { name -> assertTrue(name, AgentMessages.isMessageTool(name)) }
    }

    @Test
    fun `other tools are not`() {
        listOf(null, "", "bash", "message_user", "andcode_message_user_later", "xandcode_message_user").forEach { name ->
            assertFalse("$name", AgentMessages.isMessageTool(name))
        }
    }

    @Test
    fun `the message is read from the call's arguments`() {
        assertEquals("Opened PR #42.", AgentMessages.messageText("andcode_message_user", input))
        // Arguments a runtime passed on as JSON text.
        assertEquals("Opened PR #42.", AgentMessages.messageText("andcode_message_user", JsonPrimitive(input.toString())))
    }

    @Test
    fun `no message means none to show`() {
        assertNull(AgentMessages.messageText("bash", input))
        assertNull(AgentMessages.messageText("andcode_message_user", null))
        assertNull(AgentMessages.messageText("andcode_message_user", JsonObject(emptyMap())))
        assertNull(AgentMessages.messageText("andcode_message_user", JsonObject(mapOf("message" to JsonPrimitive("  ")))))
        assertNull(AgentMessages.messageText("andcode_message_user", JsonPrimitive("not json")))
    }

    @Test
    fun `the calls an execute part made are read from its metadata`() {
        // With Code Mode OpenCode's model writes the call inside `execute`; the part keeps each call it
        // made under `metadata.toolCalls`, the input as JSON text or as an object.
        fun call(
            tool: String,
            status: String,
            input: JsonElement? = null,
        ): JsonObject =
            JsonObject(
                listOfNotNull(
                    "tool" to JsonPrimitive(tool),
                    "status" to JsonPrimitive(status),
                    input?.let {
                        "input" to it
                    },
                ).toMap(),
            )

        val state =
            mapOf(
                "metadata" to
                    JsonObject(
                        mapOf(
                            "toolCalls" to
                                JsonArray(
                                    listOf(
                                        call("and-code-chat.andcode_message_user", "completed", JsonPrimitive(input.toString())),
                                        call("read", "error"),
                                        call("edit", "interrupted"),
                                    ),
                                ),
                        ),
                    ),
            )

        val calls = AgentMessages.nestedCalls(state)

        assertEquals(listOf("and-code-chat.andcode_message_user", "read", "edit"), calls.map { it.tool })
        // A call that errored, and one the stopped turn never ran, failed; each keeps the place it was made in.
        assertEquals(listOf(false, true, true), calls.map { it.failed })
        assertEquals(listOf(0, 1, 2), calls.map { it.at })
        // The call's input, a JSON text here, reads as the call's own does.
        assertEquals(
            AgentMessages.messageText("andcode_message_user", input),
            calls.firstOrNull()?.let { AgentMessages.messageText(it.tool, it.input) },
        )
        assertNull(calls.last().let { AgentMessages.messageText(it.tool, it.input) })
        assertTrue(AgentMessages.nestedCalls(emptyMap()).isEmpty())
        assertTrue(AgentMessages.nestedCalls(mapOf("metadata" to JsonPrimitive("not an object"))).isEmpty())
    }

    @Test
    fun `Claude pre-approves the tool in every permission mode`() {
        assertEquals("mcp__and-code-chat__andcode_message_user", AgentMessages.CLAUDE_TOOL_NAME)
        ClaudePermissionMode.entries.forEach { mode ->
            assertEquals(mode.allowedTools + AgentMessages.CLAUDE_TOOL_NAME, mode.sessionAllowedTools - AgentChatTools.CLAUDE_TOOL_NAMES)
        }
    }

    @Test
    fun `every agent gets the server`() {
        assertTrue(LocalRuntimeInstaller.CHAT_MCP_NAME in AgentMcpConfig.BUILT_IN)
        assertTrue(LocalRuntimeInstaller.CHAT_MCP_NAME in CodexMcp.BUILT_IN)
        // And Claude never prompts for the message tool itself in a mode that pre-approves it.
        assertTrue(AgentMessages.CLAUDE_TOOL_NAME in ClaudePermissionMode.PLAN.sessionAllowedTools)
    }
}
