package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodePart
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The agent's mid-turn message to the user reads as its own text, where it was sent. */
class ChatAgentMessagePartTest {
    @Test
    fun `a sent message shows as the agent's text`() {
        listOf("running", "completed").forEach { status ->
            val part = messagePart(status).toChatPart("m1")

            assertEquals(ChatPart.Text("call-1", "Opened PR #42; fixing the test next."), part)
        }
    }

    @Test
    fun `it keeps its place between the agent's tool calls`() {
        val bash =
            OpenCodePart(
                id = "bash-1",
                type = "tool",
                tool = "bash",
                state = mapOf("status" to JsonPrimitive("completed"), "input" to JsonObject(mapOf("command" to JsonPrimitive("ls")))),
            )
        val message =
            ChatMessage(
                id = "m1",
                isUser = false,
                parts = listOf(bash, messagePart("completed"), bash.copy(id = "bash-2")).mapNotNull { it.toChatPart("m1") },
            )

        val entries = groupConversationTimeline(listOf(message))

        assertTrue(entries[0] is TimelineEntry.Activity)
        assertEquals("Opened PR #42; fixing the test next.", (entries[1] as TimelineEntry.Body).part.text)
        assertTrue(entries[2] is TimelineEntry.Activity)
    }

    @Test
    fun `a failed call stays a tool card so its error shows`() {
        val part = messagePart("error", "error" to JsonPrimitive("server not running")).toChatPart("m1")

        assertTrue(part is ChatPart.Tool)
        assertEquals(ToolStatus.ERROR, (part as ChatPart.Tool).status)
    }

    @Test
    fun `a call whose message has not arrived yet stays a tool card`() {
        val part =
            OpenCodePart(
                id = "call-1",
                type = "tool",
                tool = "and-code-chat_andcode_message_user",
                state = mapOf("status" to JsonPrimitive("pending"), "input" to JsonObject(emptyMap())),
            ).toChatPart("m1")

        assertTrue(part is ChatPart.Tool)
    }

    private fun messagePart(
        status: String,
        vararg extra: Pair<String, JsonElement>,
    ) = OpenCodePart(
        id = "call-1",
        type = "tool",
        tool = "mcp__and-code-chat__andcode_message_user",
        state =
            mapOf(
                "status" to JsonPrimitive(status),
                "input" to JsonObject(mapOf("message" to JsonPrimitive("Opened PR #42; fixing the test next."))),
            ) + extra,
    )
}
