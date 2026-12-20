package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * A long chat must not freeze the app: its transcript is read whole, at the open and at every later
 * read, and it is converted beside the main thread (see [TranscriptBubbles]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatLongTranscriptTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Runs what it is given at once, where it is given it, and counts how often it was asked. */
    private class RecordingDispatcher : CoroutineDispatcher() {
        var asked = 0

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            asked++
            block.run()
        }
    }

    private class Backend : OpenCodeBackend {
        var transcript: List<OpenCodeMessage> = emptyList()
        var reads = 0

        /** When set, every read waits for it: a transcript that is still on its way. */
        var readGate: CompletableDeferred<Unit>? = null
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)

        override val id = "fake"

        override val displayName = "Fake"

        override val kind = BackendKind.REMOTE

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("a chat that exists is not created here")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            reads++
            readGate?.await()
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

        override fun events(): Flow<OpenCodeEvent> = events
    }

    @Test
    fun `a chat's transcript is converted on the dispatcher the app gave, each time it is read`() =
        runTest(dispatcher) {
            val backend = Backend().apply { transcript = transcriptOf(turns = 40) }
            val beside = RecordingDispatcher()
            val viewModel = ChatViewModel(backend, eventFlow = backend.events, transcriptDispatcher = beside)
            advanceUntilIdle()

            viewModel.openSession("s1")
            advanceUntilIdle()
            assertEquals(80, viewModel.uiState.value.messages.size)
            assertEquals("the open converted the transcript beside the main thread", 1, beside.asked)

            // The stream reconnected: the transcript is read again, whole.
            backend.events.emit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            assertEquals(2, beside.asked)
            assertEquals(80, viewModel.uiState.value.messages.size)
        }

    @Test
    fun `a chat waits for its transcript to be converted, then shows it whole`() =
        runTest(dispatcher) {
            val backend = Backend().apply { transcript = transcriptOf(turns = 40) }
            val beside = HeldDispatcher()
            val viewModel = ChatViewModel(backend, eventFlow = backend.events, transcriptDispatcher = beside)
            advanceUntilIdle()

            viewModel.openSession("s1")
            runCurrent()

            assertTrue("still converting", viewModel.uiState.value.isLoadingHistory)
            assertEquals(0, viewModel.uiState.value.messages.size)

            beside.runHeld()
            advanceUntilIdle()

            val messages = viewModel.uiState.value.messages
            assertFalse(viewModel.uiState.value.isLoadingHistory)
            assertEquals(80, messages.size)
            assertEquals("prompt 1", messages.first().text)
            assertEquals("answer 40", messages.last().text)
        }

    @Test
    fun `a chat let go while its transcript is still loading is not left on its spinner`() =
        runTest(dispatcher) {
            val backend = Backend().apply { transcript = transcriptOf(turns = 2) }
            backend.readGate = CompletableDeferred()
            val viewModel = ChatViewModel(backend, eventFlow = backend.events)
            advanceUntilIdle()
            viewModel.openSession("s1")
            // Not advanceUntilIdle: the clock would run through the history load's time limit.
            runCurrent()
            assertTrue("the transcript is still on its way", viewModel.uiState.value.isLoadingHistory)

            // Another runtime is selected: the view model is let go with the read still out, and
            // nothing is left to clear the spinner. (A conversion the release drops is the same.)
            viewModel.release()

            val state = viewModel.uiState.value
            assertFalse("not left loading", state.isLoadingHistory)
            assertFalse("and not left as a failed load", state.historyLoadFailed)
            assertEquals(0, state.messages.size)

            // The read comes back all the same and fills the chat, without a spinner.
            backend.readGate?.complete(Unit)
            advanceUntilIdle()
            assertFalse(viewModel.uiState.value.isLoadingHistory)
            assertEquals(4, viewModel.uiState.value.messages.size)
        }

    @Test
    fun `a transcript read again leaves every bubble the instance it was, so nothing regroups`() =
        runTest(dispatcher) {
            val backend = Backend().apply { transcript = transcriptOf(turns = 40) }
            val viewModel = ChatViewModel(backend, eventFlow = backend.events)
            advanceUntilIdle()
            viewModel.openSession("s1")
            advanceUntilIdle()
            val first = viewModel.uiState.value.messages

            backend.events.emit(OpenCodeEvent.ServerConnected)
            advanceUntilIdle()

            val again = viewModel.uiState.value.messages
            assertEquals(first.size, again.size)
            assertTrue(again.indices.all { again[it] === first[it] })
        }

    /** A transcript of [turns] turns, a prompt and an answer each. */
    private fun transcriptOf(turns: Int): List<OpenCodeMessage> =
        (1..turns).flatMap { turn ->
            listOf(
                message("u$turn", "user", "prompt $turn", turn * 2L),
                message("a$turn", "assistant", "answer $turn", turn * 2L + 1),
            )
        }

    private fun message(
        id: String,
        role: String,
        text: String,
        created: Long,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role, time = OpenCodeTime(created = created)),
            parts = listOf(OpenCodePart(id = "$id-p", sessionId = "s1", messageId = id, type = "text", text = text)),
        )
}
