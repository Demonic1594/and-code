package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.local.StagedSystemPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What opening a chat or starting a new one resets ([openingChat], [startingNewChat]), and loading its transcript ([ChatHistory]). */
class ChatSessionOpeningTest {
    private val usage = SessionUsage(inputTokens = 10, outputTokens = 5, reasoningTokens = 0, cacheReadTokens = 0, costUsd = null)
    private val restore = FileRestore(sessionId = "s1", directory = "/work", token = "t1")

    /** A chat holding everything a switch has to drop. */
    private val busyChat =
        ChatUiState(
            sessionId = "s1",
            sessionTitle = "First",
            sessionUsage = usage,
            messages = listOf(ChatMessage(id = "u1", isUser = true, parts = listOf(ChatPart.Text("u1-p", "fix it")))),
            rewoundFrom = "u1",
            isRewinding = true,
            fileRestore = restore,
            isRestoringFiles = true,
            isRunning = true,
            isThinking = true,
            contextTokensUsed = 900L,
            contextWindow = 1_000L,
            contextBreakdown = ContextBreakdownState.Loading,
            dismissedTodoBarId = "todo-1",
            error = "boom",
        )

    private val uiState =
        MutableStateFlow(ChatUiState(sessionId = "s1", isLoadingHistory = true, selectedProviderId = "old", selectedModelId = "m0"))
    private val streamCache = ChatStreamCache(uiState, isDiscarded = { false })

    /** The sessions [ChatHistory] reported loaded, in order. */
    private val loaded = mutableListOf<String>()

    private fun history(scope: CoroutineScope) = ChatHistory(scope, uiState, streamCache, onLoaded = { loaded += it })

    @Test
    fun `opening another chat drops what belonged to the one left`() {
        val opened =
            busyChat.openingChat(
                sessionId = "s2",
                title = "Second",
                parent = null,
                directory = "/work",
                readOnly = false,
                switchingSession = true,
                alreadyRunning = false,
            )

        assertEquals("s2", opened.sessionId)
        assertEquals("Second", opened.sessionTitle)
        assertEquals("/work", opened.sessionDirectory)
        assertNull(opened.sessionUsage)
        assertTrue(opened.isLoadingHistory)
        assertEquals(emptyList<ChatMessage>(), opened.messages)
        assertNull(opened.rewoundFrom)
        assertFalse(opened.isRewinding)
        assertNull(opened.fileRestore)
        assertFalse(opened.isRestoringFiles)
        assertFalse(opened.isRunning)
        assertFalse(opened.isThinking)
        assertEquals(0L, opened.contextTokensUsed)
        assertEquals(0L, opened.contextWindow)
        assertEquals(ContextBreakdownState.Hidden, opened.contextBreakdown)
        assertNull(opened.dismissedTodoBarId)
        assertNull(opened.error)
    }

    @Test
    fun `opening the chat on screen again keeps its usage, rewind, restore, run and sheet`() {
        val opened =
            busyChat.openingChat(
                sessionId = "s1",
                title = "First",
                parent = null,
                directory = null,
                readOnly = false,
                switchingSession = false,
                alreadyRunning = false,
            )

        assertEquals(usage, opened.sessionUsage)
        assertEquals("u1", opened.rewoundFrom)
        assertTrue(opened.isRewinding)
        assertEquals(restore, opened.fileRestore)
        assertTrue(opened.isRestoringFiles)
        assertTrue(opened.isRunning)
        assertTrue(opened.isThinking)
        assertEquals(ContextBreakdownState.Loading, opened.contextBreakdown)
        // Still re-read: the meter waits for the reopened chat's own refresh.
        assertEquals(0L, opened.contextTokensUsed)
        assertTrue(opened.isLoadingHistory)
    }

    @Test
    fun `a chat opened while its run is in flight shows as running`() {
        val parent = ParentSessionRef(id = "s1", title = "First")

        val opened =
            ChatUiState(sessionId = "s1").openingChat(
                sessionId = "s2",
                title = "",
                parent = parent,
                directory = " ",
                readOnly = true,
                switchingSession = true,
                alreadyRunning = true,
            )

        assertTrue(opened.isRunning)
        assertTrue(opened.isThinking)
        assertEquals(parent, opened.parentSession)
        assertTrue(opened.isReadOnly)
        assertNull(opened.sessionDirectory)
    }

    @Test
    fun `a new chat moves to the next generation and keeps nothing of the last one`() {
        val started =
            busyChat
                .copy(
                    chatGeneration = 4,
                    draftSystemPrompt = StagedSystemPrompt("preset"),
                    isLoadingHistory = true,
                    isListening = true,
                    partialText = "half a sentence",
                ).startingNewChat()

        assertEquals(5L, started.chatGeneration)
        assertNull(started.draftSystemPrompt)
        assertNull(started.sessionId)
        assertEquals("", started.sessionTitle)
        assertNull(started.sessionUsage)
        assertFalse(started.isLoadingHistory)
        assertEquals(emptyList<ChatMessage>(), started.messages)
        assertFalse(started.isRunning)
        assertFalse(started.isListening)
        assertEquals("", started.partialText)
        assertNull(started.rewoundFrom)
        assertNull(started.fileRestore)
        assertEquals(ContextBreakdownState.Hidden, started.contextBreakdown)
        assertNull(started.error)
    }

    @Test
    fun `a transcript lands with its last reply's model, then the chat is told it loaded`() =
        runTest {
            val backend =
                TranscriptBackend(
                    listOf(
                        message("u1", "user", "fix it"),
                        message("a1", "assistant", "done", model = OpenCodeModelReference("anthropic", "claude")),
                    ),
                )

            history(this).load(backend, "s1", generation = 0)
            runCurrent()

            val state = uiState.value
            assertFalse(state.isLoadingHistory)
            assertEquals(listOf("u1", "a1"), state.messages.map { it.id })
            assertEquals("anthropic", state.selectedProviderId)
            assertEquals("claude", state.selectedModelId)
            assertEquals(listOf("s1"), loaded)
        }

    @Test
    fun `a transcript that comes back after the user moved on is dropped`() =
        runTest {
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it")))

            history(this).load(backend, "s1", generation = 0)
            uiState.update { it.copy(chatGeneration = it.chatGeneration + 1) }
            runCurrent()

            assertEquals(emptyList<ChatMessage>(), uiState.value.messages)
            assertTrue(uiState.value.isLoadingHistory)
            assertEquals(emptyList<String>(), loaded)
        }

    @Test
    fun `a transcript for a chat no longer on screen is dropped`() =
        runTest {
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it")))

            history(this).load(backend, "s1", generation = 0)
            uiState.update { it.copy(sessionId = "s2") }
            runCurrent()

            assertEquals(emptyList<ChatMessage>(), uiState.value.messages)
            assertEquals(emptyList<String>(), loaded)
        }

    @Test
    fun `a failed load stops the spinner and says why`() =
        runTest {
            val backend = TranscriptBackend(emptyList(), failure = IllegalStateException("runtime gone"))

            history(this).load(backend, "s1", generation = 0)
            runCurrent()

            assertFalse(uiState.value.isLoadingHistory)
            assertEquals("runtime gone", uiState.value.error)
            assertEquals(emptyList<String>(), loaded)
        }

    @Test
    fun `a failed load that comes back after the user moved on leaves the new chat alone`() =
        runTest {
            val backend = TranscriptBackend(emptyList(), failure = IllegalStateException("runtime gone"))

            history(this).load(backend, "s1", generation = 0)
            uiState.update { it.copy(chatGeneration = it.chatGeneration + 1) }
            runCurrent()

            assertNull(uiState.value.error)
            assertTrue(uiState.value.isLoadingHistory)
            assertEquals(emptyList<String>(), loaded)
        }

    /** A reply the transcript has so far: some text, a finished tool, and text still being written. */
    private val replyInProgress =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = "a1", sessionId = "s1", role = "assistant"),
            parts =
                listOf(
                    OpenCodePart(id = INTRO, type = "text", text = "Looking at the parser."),
                    OpenCodePart(
                        id = TOOL,
                        type = "tool",
                        tool = "bash",
                        callID = "c1",
                        state = mapOf("status" to JsonPrimitive("completed")),
                    ),
                    OpenCodePart(id = ANSWER, type = "text", text = "Found it"),
                ),
        )

    private fun answerDelta(text: String) = OpenCodeEvent.MessagePartDelta("s1", "a1", ANSWER, "text", text)

    @Test
    fun `a running chat opened again keeps its reply on screen as the turn streams on`() =
        runTest {
            uiState.update { it.copy(isRunning = true) }
            streamCache.forgetChat()
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it"), replyInProgress))

            history(this).load(backend, "s1", generation = 0)
            runCurrent()
            streamCache.showDelta(answerDelta(", in parse()"))

            val reply = uiState.value.messages.single { it.id == "a1" }
            assertEquals(listOf(INTRO, TOOL, ANSWER), reply.parts.map { it.id })
            assertEquals(ANSWER_IN_FULL, (reply.parts.last() as ChatPart.Text).text)
        }

    @Test
    fun `a running chat reopened with a follow-up still unrecorded keeps the reply it streams on`() =
        runTest {
            val followUp = ChatMessage(id = "u2", isUser = true, parts = listOf(ChatPart.Text("u2-p", "and the tests")))
            val prompts = ChatUndeliveredPrompts(uiState, isOfflinePlaceholder = { false })
            // Sent into the running turn, after the first prompt was recorded.
            uiState.update { it.copy(messages = listOf(ChatMessage(id = "u1", isUser = true), followUp)) }
            prompts.track("s1", "u2")
            // Reopened: the runtime records the follow-up only once the turn ends, so its bubble is put
            // back and drawn last, after the reply.
            uiState.update { it.copy(messages = listOf(followUp), isRunning = true) }
            streamCache.forgetChat()
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it"), replyInProgress))

            ChatHistory(this, uiState, streamCache, onLoaded = { loaded += it }, undelivered = prompts).load(backend, "s1", generation = 0)
            runCurrent()
            streamCache.showDelta(answerDelta(", in parse()"))

            assertEquals(listOf("u1", "a1", "u2"), uiState.value.messages.map { it.id })
            val reply = uiState.value.messages.single { it.id == "a1" }
            assertEquals(listOf(INTRO, TOOL, ANSWER), reply.parts.map { it.id })
            assertEquals(ANSWER_IN_FULL, (reply.parts.last() as ChatPart.Text).text)
        }

    @Test
    fun `text that streamed in while the transcript was loading continues the part's start`() =
        runTest {
            uiState.update { it.copy(isRunning = true) }
            streamCache.forgetChat()
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it"), replyInProgress))

            history(this).load(backend, "s1", generation = 0)
            // The end of the part, streamed before the read came back; the read already has "it".
            streamCache.showDelta(answerDelta("it, in"))
            runCurrent()
            streamCache.showDelta(answerDelta(" parse()"))

            val reply = uiState.value.messages.single { it.id == "a1" }
            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
            assertEquals(listOf(INTRO, TOOL, ANSWER), reply.parts.map { it.id })
            assertEquals(ANSWER_IN_FULL, (reply.parts.last() as ChatPart.Text).text)
        }

    @Test
    fun `a chat opened after its turn ended takes its transcript as it is`() =
        runTest {
            streamCache.forgetChat()
            val backend = TranscriptBackend(listOf(message("u1", "user", "fix it"), replyInProgress))

            history(this).load(backend, "s1", generation = 0)
            runCurrent()

            assertEquals(emptySet<String>(), streamCache.streamedIds)
            assertEquals("Found it", (uiState.value.messages.last().parts.last() as ChatPart.Text).text)
        }

    private fun message(
        id: String,
        role: String,
        text: String,
        model: OpenCodeModelReference? = null,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role, model = model),
        parts = listOf(OpenCodePart(id = "$id-p", type = "text", text = text)),
    )

    /** A backend whose transcript is [transcript], or whose read fails with [failure]; nothing else is used. */
    private class TranscriptBackend(
        private val transcript: List<OpenCodeMessage>,
        private val failure: Throwable? = null,
    ) : OpenCodeBackend {
        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL

        override suspend fun health() = OpenCodeHealth(true, "1.18.5")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            failure?.let { throw it }
            return transcript
        }

        override suspend fun listProviders() = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String) = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }

    private companion object {
        const val INTRO = "a1-intro"
        const val TOOL = "a1-tool"
        const val ANSWER = "a1-answer"
        const val ANSWER_IN_FULL = "Found it, in parse()"
    }
}
