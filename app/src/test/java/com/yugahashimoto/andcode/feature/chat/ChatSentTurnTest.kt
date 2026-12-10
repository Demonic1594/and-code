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
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ChatSentTurn]: following a turn just sent to its end, stopping the one it replaces, and a failed send. */
class ChatSentTurnTest {
    private val prompt = ChatMessage(id = "u1", isUser = true, parts = listOf(ChatPart.Text("u1-p", "fix it")))
    private val uiState = MutableStateFlow(ChatUiState(sessionId = "s1", messages = listOf(prompt), isRunning = true, isThinking = true))
    private val streamCache = ChatStreamCache(uiState, isDiscarded = { false })
    private val backend = FakeTarget()

    /** What the turn called back, in order. */
    private val callbacks = mutableListOf<String>()
    private val errors = mutableListOf<Throwable>()
    private var settles = 0
    private lateinit var turnEnd: ChatTurnEnd
    private lateinit var runWatch: ChatRunWatch

    private fun sentTurn(scope: CoroutineScope): ChatSentTurn {
        turnEnd =
            ChatTurnEnd(
                backend = backend,
                scope = scope,
                uiState = uiState,
                streamCache = streamCache,
                now = { 0L },
                refreshContextUsage = {},
                onSettled = { settles++ },
            )
        runWatch =
            ChatRunWatch(
                backend = backend,
                scope = scope,
                uiState = uiState,
                streamCache = streamCache,
                turnEnd = turnEnd,
                now = { 0L },
                isInlineSubagent = { false },
                refreshPendingQuestions = {},
            )
        return ChatSentTurn(
            uiState = uiState,
            streamCache = streamCache,
            turnEnd = turnEnd,
            runWatch = runWatch,
            refreshContextUsage = { callbacks += "context:$it" },
            drainHeldPrompts = { callbacks += "drain" },
            onSessionAborted = { callbacks += "aborted:$it" },
            onSessionCreated = { callbacks += "sessions" },
            reportError = { errors += it },
        )
    }

    @Test
    fun `a reply completed without an idle settles the turn and sends the next held prompt`() =
        runTest {
            val turn = sentTurn(this)
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant", completed = 2L))

            val generation = turn.startTurn()
            launch { turn.followTurn(backend, "s1", setOf("u1"), generation) }
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            runCurrent()

            assertFalse(uiState.value.isRunning)
            assertFalse(uiState.value.isThinking)
            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
            assertEquals(listOf("context:s1", "drain"), callbacks)
        }

    @Test
    fun `a reply still streaming when the poll times out leaves the turn running`() =
        runTest {
            val turn = sentTurn(this)
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant"))

            val generation = turn.startTurn()
            launch { turn.followTurn(backend, "s1", setOf("u1"), generation) }
            advanceTimeBy(RESPONSE_POLL_TIMEOUT_MS + RESPONSE_POLL_INTERVAL_MS)
            runCurrent()

            assertTrue(uiState.value.isRunning)
            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
            assertEquals(emptyList<String>(), callbacks)
        }

    @Test
    fun `a reply that completes only once the poll's time is up still settles the turn`() =
        runTest {
            val turn = sentTurn(this)
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant"))

            launch { turn.followTurn(backend, "s1", setOf("u1"), turn.startTurn()) }
            advanceTimeBy(RESPONSE_POLL_TIMEOUT_MS - 1L)
            val polls = backend.reads
            assertTrue(uiState.value.isRunning)

            // The reply completes, but no idle comes and the poll times out before it reads again.
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant", completed = 2L))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            runCurrent()

            // One more read, the settle's rather than another poll's.
            assertEquals(polls + 1, backend.reads)
            assertFalse(uiState.value.isRunning)
            assertEquals(listOf("context:s1", "drain"), callbacks)
        }

    @Test
    fun `a turn sent after it takes the poll, so the earlier one never settles the new run`() =
        runTest {
            val turn = sentTurn(this)
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant"))

            val first = turn.startTurn()
            launch { turn.followTurn(backend, "s1", setOf("u1"), first) }
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            assertEquals(1, backend.reads)

            // A held prompt goes out on the same session, and the first turn's reply completes.
            turn.startTurn()
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant", completed = 2L))
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            runCurrent()

            assertEquals(1, backend.reads)
            assertTrue(uiState.value.isRunning)
            assertEquals(emptyList<String>(), callbacks)
        }

    @Test
    fun `the slow heartbeat is only for a runtime that reports idles while its stream is up`() =
        runTest {
            val turn = sentTurn(this)
            backend.capabilities = RuntimeCapabilities(reliableIdleEvents = true)
            backend.transcript = listOf(message("u1", "user"), message("a1", "assistant"))

            launch { turn.followTurn(backend, "s1", setOf("u1"), turn.startTurn()) }
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS + 1L)
            assertEquals(0, backend.reads)
            advanceTimeBy(STREAM_HEALTHY_POLL_INTERVAL_MS)
            assertEquals(1, backend.reads)

            runWatch.streamError = "connection reset"
            // The heartbeat already waiting runs out; the polls after it come at the short cadence.
            advanceTimeBy(STREAM_HEALTHY_POLL_INTERVAL_MS)
            assertEquals(3, backend.reads)
            advanceTimeBy(RESPONSE_POLL_INTERVAL_MS)
            assertEquals(4, backend.reads)
        }

    @Test
    fun `a failed send ends the running state of the chat on screen and is reported`() =
        runTest {
            val turn = sentTurn(this)
            turnEnd.openInterruptWindow("s1")
            val error = IllegalStateException("refused")

            turn.failSend(error, capturedSessionId = "s1", draftGeneration = 0L)

            assertFalse(uiState.value.isRunning)
            assertEquals(listOf(error), errors)
            // The window closed, so the next idle settles again.
            turnEnd.settleIdle("s1")
            assertEquals(1, settles)
        }

    @Test
    fun `a failed send for a chat no longer on screen is reported but leaves this one running`() =
        runTest {
            val turn = sentTurn(this)

            turn.failSend(IllegalStateException("refused"), capturedSessionId = "s2", draftGeneration = 0L)

            assertTrue(uiState.value.isRunning)
            assertEquals(1, errors.size)
        }

    @Test
    fun `a new chat that failed before it had a session says nothing once the user has moved on`() =
        runTest {
            val turn = sentTurn(this)
            uiState.update { it.copy(sessionId = null, chatGeneration = 1L) }

            turn.failSend(IllegalStateException("no worktree"), capturedSessionId = null, draftGeneration = 0L)
            assertTrue(uiState.value.isRunning)
            assertEquals(0, errors.size)

            turn.failSend(IllegalStateException("no worktree"), capturedSessionId = null, draftGeneration = 1L)
            assertFalse(uiState.value.isRunning)
            assertEquals(1, errors.size)
        }

    @Test
    fun `interrupting on a runtime that drops a mid-turn prompt aborts the turn and skips its idle`() =
        runTest {
            val turn = sentTurn(this)
            backend.capabilities = RuntimeCapabilities(abortsBeforeInterrupt = true)
            uiState.update { it.copy(messages = it.messages + ChatMessage(id = "a1", isUser = false, isStreaming = true)) }

            turn.interruptRunningTurn(backend, "s1")

            assertEquals(listOf("aborted:s1"), callbacks)
            assertEquals(listOf("s1"), backend.aborted)
            assertFalse(uiState.value.messages.any { it.isStreaming })
            turnEnd.settleIdle("s1")
            assertEquals(0, settles)
        }

    @Test
    fun `interrupting elsewhere only reports the replaced turn, and a failed abort opens no window`() =
        runTest {
            val turn = sentTurn(this)

            turn.interruptRunningTurn(backend, "s1")
            assertEquals(listOf("aborted:s1"), callbacks)
            assertEquals(emptyList<String>(), backend.aborted)

            backend.capabilities = RuntimeCapabilities(abortsBeforeInterrupt = true)
            backend.abortResult = false
            turn.interruptRunningTurn(backend, "s1")
            turnEnd.settleIdle("s1")
            assertEquals(1, settles)
        }

    @Test
    fun `the title the runtime gave a new chat is shown once, and only on that chat`() =
        runTest {
            val turn = sentTurn(this)
            backend.sessions = listOf(OpenCodeSession(id = "s1", title = "Fix the parser"))

            turn.refreshTitleAfterSend(backend, "s1")
            turn.refreshTitleAfterSend(backend, "s1")
            assertEquals("Fix the parser", uiState.value.sessionTitle)
            assertEquals(listOf("sessions"), callbacks)

            uiState.update { it.copy(sessionId = "s2", sessionTitle = "Other") }
            turn.refreshTitleAfterSend(backend, "s1")
            assertEquals("Other", uiState.value.sessionTitle)
            assertEquals(listOf("sessions"), callbacks)
        }

    @Test
    fun `a turn is finished once a reply sent after the prompt is completed and newest`() {
        val before = setOf("u1", "a0")
        val oldReply = message("a0", "assistant", completed = 1L)

        assertFalse(turnFinished(emptyList(), before))
        assertFalse(turnFinished(listOf(oldReply, message("u1", "user")), before))
        assertFalse(turnFinished(listOf(message("u1", "user"), oldReply), before))
        assertFalse(turnFinished(listOf(message("u1", "user"), message("a1", "assistant")), before))
        assertTrue(turnFinished(listOf(message("u1", "user"), message("a1", "assistant", completed = 2L)), before))
    }

    private fun message(
        id: String,
        role: String,
        completed: Long? = null,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role, time = OpenCodeTime(created = 1L, completed = completed)),
        parts = listOf(OpenCodePart(id = "$id-p", type = "text", text = id)),
    )

    /** A runtime with a transcript, a session list and an abort; nothing else is used. */
    private class FakeTarget : RuntimeTarget {
        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL
        override val type = RuntimeType.LOCAL
        override var capabilities = RuntimeCapabilities()
        override val state: StateFlow<RuntimeState> = MutableStateFlow(RuntimeState.Connected("test"))

        var transcript: List<OpenCodeMessage> = emptyList()
        var sessions: List<OpenCodeSession> = emptyList()
        var abortResult = true
        var reads = 0
        val aborted = mutableListOf<String>()

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "test"))

        override fun disconnect() = Unit

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun health() = OpenCodeHealth(true, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = sessions

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            reads++
            return transcript
        }

        override suspend fun listProviders() = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean {
            aborted += sessionId
            return abortResult
        }

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }
}
