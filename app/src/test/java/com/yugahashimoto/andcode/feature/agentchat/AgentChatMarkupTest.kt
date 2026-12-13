package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageError
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatMarkupTest {
    @Test
    fun `a delivered message opens with its hop, which the next send out of that chat reads back`() {
        val text = agentMessage(2, 15, "A message from another agent.", "  Which file holds the parser?  ")

        assertTrue(text, text.startsWith("[agent-message hop=2/15]\n"))
        assertEquals("A message from another agent.\n\nWhich file holds the parser?", text.substringAfter("]\n"))
        assertEquals(2, agentMessageHop(text))
    }

    @Test
    fun `the mark names the chat and the agent the message came from, as far as the app knows them`() {
        val both = agentMessage(2, 15, "A message from another agent.", "Which file?", from = "ses_a", by = "9f3a")
        val chatOnly = agentMessage(2, 15, "A message from another agent.", "Which file?", from = "ses_a")
        val nobody = agentMessage(1, 30, "A message from another agent.", "Which file?")

        assertEquals("[agent-message hop=2/15 from=ses_a by=9f3a]", both.substringBefore('\n'))
        assertEquals("ses_a", agentMessageSender(both))
        assertEquals("9f3a", agentMessageCaller(both))
        assertEquals("[agent-message hop=2/15 from=ses_a]", chatOnly.substringBefore('\n'))
        assertNull(agentMessageCaller(chatOnly))
        // The limit is the user's setting, so the mark says the one in effect when the message arrived.
        assertEquals("[agent-message hop=1/30]", nobody.substringBefore('\n'))
        assertNull(agentMessageSender(nobody))
        assertEquals(2, agentMessageHop(both))
        assertEquals("ses_a", markableId("ses_a"))
        assertNull(markableId(null))
        assertNull(markableId("ses a]"))
        assertNull(markableId("a=b"))
    }

    @Test
    fun `a message the user typed has no hop, wherever the mark appears in it`() {
        assertNull(agentMessageHop("Fix the login page"))
        assertNull(agentMessageHop(""))
        assertNull(agentMessageHop("[agent-message hop=x/3] not a number"))
        // Quoted further down, it is not where a delivered message starts.
        assertNull(agentMessageHop("Look at this:\n[agent-message hop=2/3]"))
    }

    @Test
    fun `the transcript is the last things said, oldest first`() {
        val transcript =
            transcriptJson(
                listOf(
                    message("u1", "user", "first"),
                    message("a1", "assistant", "reply one"),
                    message("t1", "tool", "a tool's output"),
                    message("u2", "user", "   "),
                    message("a2", "assistant", "second reply"),
                ),
                limit = 2,
            )

        val items = transcript.getJSONArray("messages")
        // Only what the user and the agent said, blank parts left out.
        assertEquals(3, transcript.getInt("total"))
        assertEquals(2, transcript.getInt("returned"))
        assertEquals(1, transcript.getInt("olderLeft"))
        assertEquals(listOf("assistant", "assistant"), roles(items))
        assertEquals(listOf("reply one", "second reply"), texts(items))
    }

    @Test
    fun `a long message is cut, and the oldest go when the whole is too long`() {
        val transcript =
            transcriptJson(
                listOf(
                    message("u1", "user", "x".repeat(50)),
                    message("a1", "assistant", "y".repeat(30)),
                    message("a2", "assistant", "z".repeat(30)),
                ),
                limit = 10,
                maxMessageChars = 20,
                maxTotalChars = 45,
            )

        val items = transcript.getJSONArray("messages")
        assertEquals(2, transcript.getInt("returned"))
        assertEquals(1, transcript.getInt("olderLeft"))
        assertEquals("z".repeat(20) + "…", texts(items).last())
    }

    @Test
    fun `a message keeps when it finished and how it failed`() {
        val failed = message("a1", "assistant", "partial", error = OpenCodeMessageError("ApiError"))
        val finished = message("a2", "assistant", "done", completed = 9L)

        val items = transcriptJson(listOf(failed, finished), limit = 10).getJSONArray("messages")

        assertEquals("ApiError", items.getJSONObject(0).getString("error"))
        assertFalse(items.getJSONObject(0).getBoolean("completed"))
        assertTrue(items.getJSONObject(1).getBoolean("completed"))
        assertTrue(items.getJSONObject(1).isNull("error"))
    }

    @Test
    fun `the latest reply is the newest thing the agent said, cut to size`() {
        val messages =
            listOf(
                message("u1", "user", "go"),
                message("a1", "assistant", "working", created = 7L),
            )

        val reply = latestReplyJson(messages, maxMessageChars = 4)

        assertEquals("work…", reply?.getString("text"))
        assertEquals(7L, reply?.getLong("createdAt"))
        assertNull(latestReplyJson(listOf(message("u1", "user", "go"))))
    }

    private fun message(
        id: String,
        role: String,
        text: String,
        created: Long = 1L,
        completed: Long? = null,
        error: OpenCodeMessageError? = null,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = id,
                    sessionId = "s",
                    role = role,
                    time = OpenCodeTime(created = created, completed = completed),
                    error = error,
                ),
            parts = listOf(OpenCodePart(type = "text", text = text)),
        )

    private fun roles(items: JSONArray): List<String> = (0 until items.length()).map { items.getJSONObject(it).getString("role") }

    private fun texts(items: JSONArray): List<String> = (0 until items.length()).map { items.getJSONObject(it).getString("text") }
}
