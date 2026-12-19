package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ChatStreamCache]: the open chat's live stream, kept between transcript reads. */
class ChatStreamCacheTest {
    private val uiState = MutableStateFlow(ChatUiState())
    private val discarded = mutableSetOf<String>()
    private val cache = ChatStreamCache(uiState, isDiscarded = { it in discarded })

    @Test
    fun `a streamed part shows as a streaming reply`() {
        cache.showPart("a1", "p1", ChatPart.Text("p1", "hello"))

        val reply = uiState.value.messages.single()
        assertEquals("a1", reply.id)
        assertEquals(listOf(ChatPart.Text("p1", "hello")), reply.parts)
        assertTrue(reply.isStreaming)
        assertTrue(uiState.value.isRunning)
        assertEquals(setOf("a1"), cache.streamedIds)
    }

    @Test
    fun `deltas extend their part, and a late blank snapshot keeps their text`() {
        cache.showDelta(delta("hel"))
        cache.showDelta(delta("lo"))
        cache.showPart("a1", "p1", ChatPart.Text("p1", ""))

        assertEquals(listOf(ChatPart.Text("p1", "hello")), uiState.value.messages.single().parts)
    }

    @Test
    fun `a delta for a part with no text changes nothing on screen`() {
        cache.showPart("a1", "p1", ChatPart.Tool("p1", "bash", ToolStatus.RUNNING))
        val before = uiState.value

        cache.showDelta(delta("x"))

        assertEquals(before, uiState.value)
    }

    @Test
    fun `adopted replies are extended by the next delta`() {
        val onScreen = ChatMessage(id = "a1", isUser = false, parts = listOf(ChatPart.Text("p1", "caught up")))
        uiState.value = ChatUiState(messages = listOf(onScreen))

        cache.adopt(listOf(onScreen))
        cache.showDelta(delta(" and more"))

        assertEquals(listOf(ChatPart.Text("p1", "caught up and more")), uiState.value.messages.single().parts)
    }

    @Test
    fun `adopting a reply replaces its streamed copy instead of merging into it`() {
        cache.showPart("a1", "p1", ChatPart.Text("p1", "streamed"))
        cache.showPart("a1", "p2", ChatPart.Text("p2", "only streamed"))
        val onScreen = ChatMessage(id = "a1", isUser = false, parts = listOf(ChatPart.Text("p1", "caught up")))
        uiState.value = ChatUiState(messages = listOf(onScreen))

        cache.adopt(listOf(onScreen))
        cache.showDelta(delta("!"))

        assertEquals(listOf(ChatPart.Text("p1", "caught up!")), uiState.value.messages.single().parts)
    }

    @Test
    fun `a part a delta starts while the opened chat's transcript is loading is known to hold only its end`() {
        cache.forgetChat()
        cache.showDelta(delta("end"))
        cache.showPart("a1", "p2", ChatPart.Text("p2", "whole text"))

        assertEquals(setOf("p1"), cache.partsBegunMidway("a1"))

        cache.adoptTranscript(uiState.value.messages, running = true)
        cache.showDelta(OpenCodeEvent.MessagePartDelta("s1", "a1", "p3", "text", "new part"))

        assertEquals(emptySet<String>(), cache.partsBegunMidway("a1"))
    }

    @Test
    fun `a new chat, or an opened one after its transcript failed to load, starts no part midway`() {
        cache.forgetChat(awaitTranscript = false)
        cache.showDelta(delta("whole"))

        assertEquals(emptySet<String>(), cache.partsBegunMidway("a1"))

        cache.forgetChat()
        cache.showDelta(delta("end"))
        cache.transcriptUnavailable()
        cache.showDelta(OpenCodeEvent.MessagePartDelta("s1", "a1", "p2", "text", "whole"))

        // The part begun before the failure still holds only its end; the one after it is whole.
        assertEquals(setOf("p1"), cache.partsBegunMidway("a1"))
    }

    @Test
    fun `a part event brings a part begun midway its whole text`() {
        cache.forgetChat()
        cache.showDelta(delta("end"))
        cache.showPart("a1", "p1", ChatPart.Text("p1", "the start and the end"))

        assertEquals(emptySet<String>(), cache.partsBegunMidway("a1"))
    }

    @Test
    fun `text holding a part's end continues the text holding its start`() {
        val start = "Found it"
        val whole = "$start, in parse()"
        assertEquals(whole, continuedText(start, "it, in parse()"))
        // Read before the end began: what came between is missing until the next read.
        assertEquals(whole, continuedText(start, ", in parse()"))
        assertEquals(start, continuedText(start, "Found"))
        assertEquals("$start now", continuedText(start, "Found it now"))
        assertEquals("abcabcabd", continuedText("abcabc", "abcabd"))
        // Read after the live text came: the snapshot already holds it, and more.
        assertEquals("$whole and then", continuedText("$whole and then", "it, in parse()"))
        // Repeated rows: the live text is found earlier on too, but it overlaps the end and goes on.
        val rows = "x\nrow a\nrow b\nrow a\nrow b\n"
        assertEquals(rows + "row a\n", continuedText(rows, "row a\nrow b\nrow a\n"))
    }

    @Test
    fun `a transcript message teaches its role, and a dropped one is left out`() {
        val prompt = cache.toUiMessage(message("u1", role = "user"))
        discarded += "u2"

        assertTrue(requireNotNull(prompt).isUser)
        assertTrue(cache.isUserMessage("u1"))
        assertNull(cache.toUiMessage(message("u2", role = "user")))
        assertFalse(cache.isUserMessage("u2"))
    }

    @Test
    fun `a role learned from an event marks the user's echo`() {
        cache.recordRole("u1", "user")
        cache.recordRole("a1", "assistant")

        assertTrue(cache.isUserMessage("u1"))
        assertFalse(cache.isUserMessage("a1"))
    }

    @Test
    fun `each transcript read gets a newer generation`() {
        val first = cache.nextTranscript()
        val second = cache.nextTranscript()

        assertTrue(second > first)
        assertEquals(second, cache.transcriptGeneration)
    }

    @Test
    fun `clearing the streamed parts keeps the roles and the generation`() {
        cache.showPart("a1", "p1", ChatPart.Text("p1", "hello"))
        cache.recordRole("u1", "user")
        val generation = cache.transcriptGeneration

        cache.clearStreamed()

        assertEquals(emptySet<String>(), cache.streamedIds)
        assertTrue(cache.isUserMessage("u1"))
        assertEquals(generation, cache.transcriptGeneration)
    }

    @Test
    fun `leaving a chat forgets it and makes its reads stale`() {
        cache.showPart("a1", "p1", ChatPart.Text("p1", "hello"))
        cache.recordRole("u1", "user")
        val generation = cache.transcriptGeneration

        cache.forgetChat()

        assertEquals(emptySet<String>(), cache.streamedIds)
        assertFalse(cache.isUserMessage("u1"))
        assertTrue(cache.transcriptGeneration > generation)
    }

    @Test
    fun `releasing lets go of the parts and roles`() {
        cache.showPart("a1", "p1", ChatPart.Text("p1", "hello"))
        cache.recordRole("u1", "user")
        val generation = cache.transcriptGeneration

        cache.release()

        assertEquals(emptySet<String>(), cache.streamedIds)
        assertFalse(cache.isUserMessage("u1"))
        assertEquals(generation, cache.transcriptGeneration)
    }

    @Test
    fun `the bubbles of a read drop what a rewind dropped, learn their roles and mark a steered prompt`() =
        runTest {
            val steered = mutableSetOf<String>()
            val cache = ChatStreamCache(uiState, isDiscarded = { it in discarded }, isSteered = { _, id -> id in steered })
            discarded += "gone"
            steered += STEERED_PROMPT
            val read =
                cache.converted(
                    listOf(
                        message(STEERED_PROMPT, "user"),
                        message("gone", ASSISTANT),
                        message(KEPT_REPLY, ASSISTANT),
                        message("bare", ASSISTANT).copy(parts = emptyList()),
                    ),
                )

            val shown = cache.shown(read)

            assertEquals(listOf(STEERED_PROMPT, KEPT_REPLY), shown.map { it.id })
            assertTrue(shown.first().steered)
            assertTrue(cache.isUserMessage(STEERED_PROMPT))
            assertFalse("a dropped message's role is not learned", cache.isUserMessage("gone"))
            assertFalse(cache.isUserMessage(KEPT_REPLY))
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a transcript is converted where the cache's dispatcher says, and only once that runs`() =
        runTest {
            val beside = HeldDispatcher()
            val cache = ChatStreamCache(uiState, isDiscarded = { false }, transcriptDispatcher = beside)
            var read: TranscriptRead? = null
            launch { read = cache.converted(listOf(message("a", ASSISTANT))) }

            runCurrent()
            assertNull("the conversion waits for its dispatcher", read)

            beside.runHeld()
            assertNull("and comes back to the caller on the caller's own dispatcher", read)

            advanceUntilIdle()
            assertEquals("hi", read?.bubbles?.single()?.text)
        }

    @Test
    fun `leaving a chat forgets what its transcript had been converted to`() =
        runTest {
            val transcript = listOf(message("a", ASSISTANT))
            val first = cache.converted(transcript)

            val again = cache.converted(transcript)
            cache.forgetChat()
            val afterLeaving = cache.converted(transcript)

            assertSame(first.bubbles.single(), again.bubbles.single())
            assertNotSame(first.bubbles.single(), afterLeaving.bubbles.single())
        }

    private companion object {
        const val ASSISTANT = "assistant"
        const val STEERED_PROMPT = "asked"
        const val KEPT_REPLY = "answer"
    }

    private fun delta(text: String) =
        OpenCodeEvent.MessagePartDelta(
            sessionId = "s1",
            messageId = "a1",
            partId = "p1",
            field = "text",
            delta = text,
        )

    private fun message(
        id: String,
        role: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role),
        parts = listOf(OpenCodePart(id = "$id-p", type = "text", text = "hi")),
    )
}
