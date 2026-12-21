package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpEventTranslator
import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.data.repository.agentMessages
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Each runtime's call of the agent's message tool ([AgentMessages]), as its own protocol reports it,
 * is read as the message the chat shows as the agent's text and posts as a notification: Codex names
 * the tool as it is, Claude Code as `mcp__<server>__<tool>`, an ACP agent sends the call's name and
 * raw input. OpenCode with Code Mode, which makes the call inside its `execute` tool, is in
 * ChatAgentMessagePartTest.
 */
class MessageToolCallPartsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `Codex reports an MCP tool call item with the tool's name and its arguments as JSON text`() {
        // Built from the protocol's schema: `mcpToolCall` carries `server`, `tool`, `arguments` (JSON text), `result`.
        val notification =
            "{\"item\":{\"type\":\"mcpToolCall\",\"id\":\"c1\",\"server\":\"and-code-chat\",\"tool\":\"$TOOL\"," +
                "\"arguments\":\"{\\\"message\\\": \\\"$MESSAGE\\\"}\",\"result\":\"Sent.\",\"status\":\"completed\"}," +
                "\"threadId\":\"t1\",\"turnId\":\"turn-1\"}"
        val params = json.parseToJsonElement(notification).jsonObject

        val parsed = CodexItemParser().handleNotification("t1", "item/completed", params)
        val part = parsed.events.filterIsInstance<OpenCodeEvent.MessagePartUpdated>().single().part

        assertEquals("andcode_message_user", part.tool)
        assertEquals(listOf(MESSAGE), agentMessages(part))
    }

    @Test
    fun `Claude Code keeps the name and input of a tool_use block, and its result settles the same part`() {
        val parser = ClaudeStreamJsonParser("session-1", json)
        val call =
            parser.parse(
                "{\"type\":\"assistant\",\"message\":{\"id\":\"m-tool\",\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\"," +
                    "\"name\":\"mcp__and-code-chat__andcode_message_user\",\"input\":{\"message\":\"$MESSAGE\"}}]}}",
            )
        val part = call.events.filterIsInstance<OpenCodeEvent.MessagePartUpdated>().single().part
        assertEquals("mcp__and-code-chat__andcode_message_user", part.tool)
        assertEquals(listOf(MESSAGE), agentMessages(part))

        // The result arrives on a user message: routed back, it settles the same part, which keeps the message.
        val result =
            parser.parse(
                """{"type":"user","message":{"id":"m-result","content":[{"type":"tool_result","tool_use_id":"t1","content":"Sent."}]}}""",
            )
        val settled = result.events.filterIsInstance<OpenCodeEvent.MessagePartUpdated>().single().part

        assertEquals(part.id, settled.id)
        assertEquals(listOf(MESSAGE), agentMessages(settled))
    }

    @Test
    fun `ACP reports a tool call update with the call's name and raw input`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")

        val started =
            translator.translateUpdate(
                AcpSessionUpdate.ToolCall(
                    sessionId = "s1",
                    toolCallId = "t1",
                    title = TOOL,
                    status = "in_progress",
                    name = TOOL,
                    rawInput = JsonObject(mapOf("message" to JsonPrimitive(MESSAGE))),
                ),
            ).single() as OpenCodeEvent.MessagePartUpdated

        assertEquals(listOf(MESSAGE), agentMessages(started.part))
    }

    private companion object {
        const val MESSAGE = "Opened PR #42."

        /** The tool's own name; Claude Code writes it `mcp__<server>__<tool>`. */
        const val TOOL = "andcode_message_user"
    }
}
