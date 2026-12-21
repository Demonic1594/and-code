package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodePart
import kotlinx.serialization.json.JsonArray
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
        val part = messagePart(FAILED, FAILED to JsonPrimitive("server not running")).toChatPart("m1")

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

    @Test
    fun `a message sent through Code Mode's execute shows as the agent's text`() {
        // With Code Mode OpenCode's model calls few tools of its own: it writes the call inside `execute`,
        // whose part keeps it under `metadata.toolCalls`. Here that is all the part did.
        assertEquals(listOf(ChatPart.Text(CALL, MESSAGE)), executePart().toChatParts("m1"))
    }

    @Test
    fun `an execute that called other tools too shows the message before its card`() {
        val parts =
            executePart(listOf(nestedCall("read", "completed", """{"path": "a.kt"}"""), nestedCall(MESSAGE_TOOL, "completed")))
                .toChatParts("m1")

        assertEquals(ChatPart.Text("$CALL-1", MESSAGE), parts[0])
        assertEquals("execute", (parts[1] as ChatPart.Tool).name)
        assertEquals(CALL, parts[1].id)
    }

    @Test
    fun `a second message gets an id of its own`() {
        val again = nestedCall(MESSAGE_TOOL, "completed", """{"message": "PR #43 is open too."}""")
        val parts = executePart(listOf(nestedCall(MESSAGE_TOOL, "completed"), again)).toChatParts("m1")

        assertEquals(listOf(CALL, "$CALL-2"), parts.map { it.id })
        assertEquals("PR #43 is open too.", (parts[1] as ChatPart.Text).text)
    }

    @Test
    fun `an execute that failed after the message went shows the message, then its error`() {
        val parts = executePart(status = FAILED).toChatParts("m1")

        assertEquals(ChatPart.Text("$CALL-1", MESSAGE), parts[0])
        assertEquals(ToolStatus.ERROR, (parts[1] as ChatPart.Tool).status)
        assertEquals("ids stay apart in one message", 2, parts.map { it.id }.toSet().size)
    }

    @Test
    fun `a message call that failed is left to the card`() {
        val parts = executePart(listOf(nestedCall(MESSAGE_TOOL, FAILED))).toChatParts("m1")

        assertEquals(1, parts.size)
        assertTrue(parts.single() is ChatPart.Tool)
    }

    /** The part of Code Mode's `execute` that sent [MESSAGE], as OpenCode keeps it. */
    private fun executePart(
        calls: List<JsonObject> = listOf(nestedCall(MESSAGE_TOOL, "completed")),
        status: String = "completed",
    ) = OpenCodePart(
        id = CALL,
        type = "tool",
        tool = "execute",
        callID = CALL,
        state =
            mapOf(
                "status" to JsonPrimitive(status),
                "input" to JsonObject(mapOf("code" to JsonPrimitive(CODE))),
                "output" to JsonPrimitive(OUTPUT),
                "metadata" to JsonObject(mapOf("toolCalls" to JsonArray(calls), "truncated" to JsonPrimitive(false))),
            ),
    )

    /** A call the `execute` made, as OpenCode keeps it under the part's `metadata.toolCalls`. */
    private fun nestedCall(
        tool: String,
        status: String,
        input: String = MESSAGE_INPUT,
    ) = JsonObject(mapOf("tool" to JsonPrimitive(tool), "status" to JsonPrimitive(status), "input" to JsonPrimitive(input)))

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

    private companion object {
        const val CALL = "call-1"

        /** What OpenCode writes for a call's status that failed. */
        const val FAILED = "error"
        const val MESSAGE = "Opened PR #42; fixing the test next."
        const val MESSAGE_TOOL = "and-code-chat.andcode_message_user"
        const val MESSAGE_INPUT = """{"message": "Opened PR #42; fixing the test next."}"""
        const val CODE = """const r = await tools["and-code-chat"].andcode_message_user({ message: "$MESSAGE" }); return r;"""
        const val OUTPUT = "Sent. The user sees it in the chat (and as a notification if AndCode is in the background). Carry on the task."
    }
}
