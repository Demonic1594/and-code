package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transcript reload must never discard what only this client has: a turn interrupted by a
 * replacement prompt is finalized asynchronously, and some runtimes never persist its partial
 * output at all. These tests pin the retention rules of [mergeReloadedMessages] directly.
 */
class ChatTranscriptReloadTest {
    private fun assistant(
        id: String,
        text: String,
        timestamp: Long,
    ) = ChatMessage(
        id = id,
        isUser = false,
        parts = listOf(ChatPart.Text(id = "$id-t", text = text)),
        timestamp = timestamp,
    )

    private fun user(
        id: String,
        text: String,
        timestamp: Long,
    ) = ChatMessage(
        id = id,
        isUser = true,
        parts = listOf(ChatPart.Text(id = "$id-t", text = text)),
        timestamp = timestamp,
    )

    @Test
    fun `a reloaded prompt keeps the model and agent it was sent with when the runtime does not report them`() {
        val model = com.yugahashimoto.andcode.core.api.OpenCodeModelReference("anthropic", "claude-a")
        val sent = user("local-1", "Fix the bug", timestamp = 100).copy(model = model, agent = "build")
        val reloadedWithout = user("server-1", "Fix the bug", timestamp = 100)

        val merged = mergeReloadedMessages(reloaded = listOf(reloadedWithout), existing = listOf(sent)).single()
        assertEquals(model, merged.model)
        assertEquals("build", merged.agent)

        val reported = com.yugahashimoto.andcode.core.api.OpenCodeModelReference("openai", "gpt-x")
        val reloadedWith = reloadedWithout.copy(model = reported, agent = "plan")
        val runtimeWins = mergeReloadedMessages(reloaded = listOf(reloadedWith), existing = listOf(sent)).single()
        assertEquals("what the runtime reports wins", reported, runtimeWins.model)
        assertEquals("plan", runtimeWins.agent)
    }

    @Test
    fun `keeps a streamed bubble the transcript does not carry yet, ahead of later messages`() {
        val interrupted =
            assistant("m-aborted", "partial answer", timestamp = 200)
                .let { it.copy(isStreaming = false) }
        val reloaded =
            listOf(
                user("u1", "first", timestamp = 100),
                user("u2", "second", timestamp = 300),
            )

        val merged =
            mergeReloadedMessages(
                reloaded = reloaded,
                existing = listOf(interrupted),
                retainIds = setOf("m-aborted"),
            )

        assertEquals(listOf("u1", "m-aborted", "u2"), merged.map { it.id })
    }

    @Test
    fun `a kept reply stays under the prompt it answered even when the reload stamps that prompt later`() {
        // A replayed transcript makes its times up: here the prompt reads as sent after the reply
        // began, which by time alone put the reply above it, under the previous turn.
        val live = assistant("m-live", "working on it", timestamp = 250)
        val existing = listOf(user("u1", "first", 100), assistant("a1", "done", 150), user("u2-local", "second", 200), live)
        val reloaded = listOf(user("u1", "first", 100), assistant("a1", "done", 150), user("u2", "second", 300))

        val merged = mergeReloadedMessages(reloaded = reloaded, existing = existing, retainIds = setOf("m-live"))

        assertEquals(listOf("u1", "a1", "u2", "m-live"), merged.map { it.id })
    }

    @Test
    fun `a kept reply stays under its own prompt when a later prompt has the same words`() {
        val live = assistant("m-live", "on it", timestamp = 150)
        val existing = listOf(user("u1", "continue", 100), live, assistant("a2", "next", 250))
        val reloaded = listOf(user("u1", "continue", 100), user("u2", "continue", 200), assistant("a2", "next", 250))

        val merged = mergeReloadedMessages(reloaded = reloaded, existing = existing, retainIds = setOf("m-live"))

        assertEquals(listOf("u1", "m-live", "u2", "a2"), merged.map { it.id })
    }

    @Test
    fun `appends a retained bubble when nothing in the transcript is newer`() {
        val interrupted = assistant("m-aborted", "partial answer", timestamp = 500)
        val reloaded = listOf(user("u1", "first", timestamp = 100))

        val merged =
            mergeReloadedMessages(
                reloaded = reloaded,
                existing = listOf(interrupted),
                retainIds = setOf("m-aborted"),
            )

        assertEquals(listOf("u1", "m-aborted"), merged.map { it.id })
    }

    @Test
    fun `a bubble the transcript now carries under its own id is not doubled up`() {
        val streamedEarlier = assistant("m-aborted", "partial answer", timestamp = 200)
        val persisted = assistant("m-aborted", "final answer", timestamp = 200)

        val merged =
            mergeReloadedMessages(
                reloaded = listOf(persisted),
                existing = listOf(streamedEarlier),
                retainIds = setOf("m-aborted"),
            )

        assertEquals(listOf("m-aborted"), merged.map { it.id })
        assertEquals("final answer", merged.single().text)
    }

    @Test
    fun `ids outside the retain set are still dropped as before`() {
        val stale = assistant("m-stale", "gone", timestamp = 150)

        val merged =
            mergeReloadedMessages(
                reloaded = listOf(user("u1", "first", timestamp = 100)),
                existing = listOf(stale),
                retainIds = setOf("m-kept"),
            )

        assertEquals(listOf("u1"), merged.map { it.id })
    }

    @Test
    fun `an empty transcript leaves the screen untouched instead of wiping it`() {
        val onScreen =
            listOf(
                user("u1", "first", timestamp = 100),
                assistant("m-aborted", "partial answer", timestamp = 200),
            )

        val merged =
            mergeReloadedMessages(
                reloaded = emptyList(),
                existing = onScreen,
                retainIds = setOf("m-aborted"),
            )

        assertEquals(onScreen, merged)
    }

    @Test
    fun `retention never keeps user bubbles`() {
        val optimistic = user("u-local", "second", timestamp = 300)

        val merged =
            mergeReloadedMessages(
                reloaded = listOf(user("u1", "first", timestamp = 100)),
                existing = listOf(optimistic),
                retainIds = setOf("u-local"),
            )

        assertEquals(listOf("u1"), merged.map { it.id })
    }

    @Test
    fun `a retained bubble keeps its streamed content`() {
        val interrupted = assistant("m-aborted", "partial answer", timestamp = 200)
        assertTrue(interrupted.parts.isNotEmpty())

        val merged =
            mergeReloadedMessages(
                reloaded = listOf(user("u2", "second", timestamp = 300)),
                existing = listOf(interrupted),
                retainIds = setOf("m-aborted"),
            )

        assertEquals("partial answer", (merged.first { it.id == "m-aborted" }).text)
    }

    @Test
    fun `retainMissingAssistant keeps an earlier assistant bubble a partial read left out`() {
        val partial =
            listOf(
                user("u1", "first", timestamp = 100),
                assistant("m2", "second", timestamp = 300),
            )
        val onScreen =
            listOf(
                user("u1", "first", timestamp = 100),
                assistant("m1", "first answer", timestamp = 200),
                assistant("m2", "second", timestamp = 300),
            )

        val merged =
            mergeReloadedMessages(
                reloaded = partial,
                existing = onScreen,
                retainMissingAssistant = true,
            )

        assertEquals(listOf("u1", "m1", "m2"), merged.map { it.id })
        assertEquals("first answer", (merged.first { it.id == "m1" }).text)
    }

    @Test
    fun `retainMissingAssistant never keeps user bubbles`() {
        val merged =
            mergeReloadedMessages(
                reloaded = listOf(user("u1", "first", timestamp = 100)),
                existing = listOf(user("u-local", "second", timestamp = 300)),
                retainMissingAssistant = true,
            )

        assertEquals(listOf("u1"), merged.map { it.id })
    }
}
