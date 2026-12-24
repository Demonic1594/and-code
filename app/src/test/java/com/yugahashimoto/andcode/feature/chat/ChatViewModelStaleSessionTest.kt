package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.ContextUsage
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.settings.Draft
import com.yugahashimoto.andcode.data.settings.DraftStore
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.PromptStoppedException
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Verifies that slow transcript and context-usage reloads started for one chat never overwrite
 * the messages, streamed parts, or context token count of a different chat opened in the meantime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelStaleSessionTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `stale refreshMessages after SessionIdle does not overwrite newly opened session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(userMessage("s1", "m1", "First chat"))
            backend.messagesBySession["s2"] = listOf(userMessage("s2", "m2", "Second chat"))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Chat 1")
            advanceUntilIdle()

            val staleReloadGate = CompletableDeferred<Unit>()
            backend.gateForSession["s1"] = staleReloadGate
            backend.events.tryEmit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()

            viewModel.openSession("s2", "Chat 2")
            advanceUntilIdle()
            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(listOf("Second chat"), viewModel.uiState.value.messages.map { it.text })

            staleReloadGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(listOf("Second chat"), viewModel.uiState.value.messages.map { it.text })
        }

    @Test
    fun `stale ServerConnected reload does not overwrite newly opened session or clear its stream`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(userMessage("s1", "m1", "First chat"))
            backend.messagesBySession["s2"] = listOf(userMessage("s2", "m2", "Second chat"))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Chat 1")
            advanceUntilIdle()

            val staleReconnectGate = CompletableDeferred<Unit>()
            backend.gateForSession["s1"] = staleReconnectGate
            backend.events.tryEmit(OpenCodeEvent.ServerConnected)
            runCurrent()

            viewModel.openSession("s2", "Chat 2")
            advanceUntilIdle()
            backend.events.tryEmit(
                OpenCodeEvent.MessagePartUpdated(
                    OpenCodePart(
                        id = "p-stream",
                        sessionId = "s2",
                        messageId = "assistant-s2",
                        type = "text",
                        text = "Streaming reply",
                    ),
                ),
            )
            runCurrent()

            staleReconnectGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(
                listOf("Second chat", "Streaming reply"),
                viewModel.uiState.value.messages.map { it.text },
            )
        }

    @Test
    fun `stale refreshContextUsage does not overwrite newly opened session contextTokensUsed`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Heavy chat", contextTokens = 12_000L))
            backend.messagesBySession["s2"] = listOf(assistantMessage("s2", "a2", "Light chat", contextTokens = 500L))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            val usageGate = CompletableDeferred<Unit>()
            backend.secondCallGateForSession["s1"] = usageGate
            viewModel.openSession("s1", "Heavy")
            runCurrent()

            viewModel.openSession("s2", "Light")
            advanceUntilIdle()
            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(500L, viewModel.uiState.value.contextTokensUsed)

            usageGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(500L, viewModel.uiState.value.contextTokensUsed)
        }

    @Test
    fun `the context the runtime reports wins over the message estimate`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Cached chat", contextTokens = 900L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 64_000L, windowTokens = 128_000L)
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Cached")
            advanceUntilIdle()

            assertEquals(64_000L, viewModel.uiState.value.contextTokensUsed)
            assertEquals(128_000L, viewModel.uiState.value.contextWindow)
        }

    @Test
    fun `pre-prompt compaction runs without an explicit model when runtime reports context near limit`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            advanceUntilIdle()

            assertEquals(listOf("summarize:s1::", "send:s1:next prompt"), backend.operations)
        }

    @Test
    fun `a nearly full chat asks before sending and compacts when told to`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend, compactionPolicy = { CompactionPolicy(CompactionMode.ASK) })
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            advanceUntilIdle()

            assertEquals(emptyList<String>(), backend.operations)
            assertEquals("next prompt", viewModel.uiState.value.compactionQuestion?.text)

            viewModel.answerCompactionQuestion(compact = true)
            advanceUntilIdle()

            assertEquals(listOf("summarize:s1::", "send:s1:next prompt"), backend.operations)
        }

    @Test
    fun `declining to compact sends the prompt as is`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend, compactionPolicy = { CompactionPolicy(CompactionMode.ASK) })
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            advanceUntilIdle()

            viewModel.answerCompactionQuestion(compact = false)
            advanceUntilIdle()

            assertEquals(listOf("send:s1:next prompt"), backend.operations)
        }

    @Test
    fun `closing the compaction question puts the prompt back unsent`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend, compactionPolicy = { CompactionPolicy(CompactionMode.ASK) })
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            advanceUntilIdle()

            viewModel.dismissCompactionQuestion()
            advanceUntilIdle()

            assertEquals(emptyList<String>(), backend.operations)
            assertEquals("next prompt", viewModel.uiState.value.editDraft)
        }

    @Test
    fun `compaction switched off sends straight away`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend, compactionPolicy = { CompactionPolicy(CompactionMode.OFF) })
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            advanceUntilIdle()

            assertEquals(listOf("send:s1:next prompt"), backend.operations)
        }

    @Test
    fun `leaving the chat withdraws the compaction question without sending`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val drafts = FakeDrafts()
            val viewModel = ChatViewModel(backend, draftRepo = drafts, compactionPolicy = { CompactionPolicy(CompactionMode.ASK) })
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()
            viewModel.sendMessage("next prompt")
            viewModel.newSession()
            advanceUntilIdle()

            assertEquals(null, viewModel.uiState.value.compactionQuestion)
            // The held words belong to the chat left behind, not the new one.
            assertEquals("next prompt", drafts.load("s1")?.text)
            assertEquals(null, viewModel.uiState.value.editDraft)
            assertEquals(emptyList<String>(), backend.operations)
        }

    @Test
    fun `stopping during pre-prompt compaction cancels the pending prompt and restores draft`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val compactGate = CompletableDeferred<Unit>()
            backend.summarizeGate = compactGate
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("hold this")
            runCurrent()

            viewModel.abort()
            compactGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("summarize:s1::"), backend.operations)
            assertEquals("hold this", viewModel.uiState.value.editDraft)
        }

    @Test
    fun `stale reloadMessages after failed edit delete does not overwrite newly opened session`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(userMessage("s1", "m1", "First chat"))
            backend.messagesBySession["s2"] = listOf(userMessage("s2", "m2", "Second chat"))
            backend.deleteMessageResult = false
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()

            viewModel.openSession("s1", "Chat 1")
            advanceUntilIdle()

            val staleReloadGate = CompletableDeferred<Unit>()
            backend.gateForSession["s1"] = staleReloadGate
            viewModel.editLastUserMessage()
            runCurrent()

            viewModel.openSession("s2", "Chat 2")
            advanceUntilIdle()
            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(listOf("Second chat"), viewModel.uiState.value.messages.map { it.text })

            staleReloadGate.complete(Unit)
            advanceUntilIdle()

            assertEquals("s2", viewModel.uiState.value.sessionId)
            assertEquals(listOf("Second chat"), viewModel.uiState.value.messages.map { it.text })
        }

    @Test
    fun `the idle that ends a compaction does not end the turn its prompt starts`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val compactGate = CompletableDeferred<Unit>()
            backend.summarizeGate = compactGate
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("next prompt")
            runCurrent()
            backend.events.emit(OpenCodeEvent.SessionIdle("s1"))
            runCurrent()

            assertEquals(true, viewModel.uiState.value.isRunning)

            compactGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("summarize:s1::", "send:s1:next prompt"), backend.operations)
        }

    @Test
    fun `an agent that compacts on its own is neither compacted nor asked about`() =
        runTest(dispatcher) {
            val backend = FakeBackend().apply { agent = LocalAgent.CLAUDE_CODE }
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            var mode = CompactionMode.ASK
            val viewModel = ChatViewModel(backend, compactionPolicy = { CompactionPolicy(mode) })
            advanceUntilIdle()
            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("first")
            advanceUntilIdle()
            assertEquals(null, viewModel.uiState.value.compactionQuestion)

            mode = CompactionMode.AUTOMATIC
            viewModel.sendMessage("second")
            advanceUntilIdle()

            assertEquals(listOf("send:s1:first", "send:s1:second"), backend.operations)
        }

    @Test
    fun `a prompt stopped before it went out comes back to the composer without an error`() =
        runTest(dispatcher) {
            val backend = FakeBackend().apply { sendFailure = PromptStoppedException() }
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Chat", contextTokens = 5_000L))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", "Chat")
            advanceUntilIdle()

            viewModel.sendMessage("not yet")
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals("not yet", state.editDraft)
            assertEquals(null, state.error)
            assertEquals(false, state.isRunning)
            assertEquals(listOf("Chat"), state.messages.map { it.text })
        }

    @Test
    fun `a prompt replaced while it waited leaves the next one's turn running`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Chat", contextTokens = 5_000L))
            val first = CompletableDeferred<Unit>().also { backend.sendGates["first"] = it }
            backend.sendGates["second"] = CompletableDeferred()
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", "Chat")
            advanceUntilIdle()

            viewModel.sendMessage("first")
            runCurrent()
            viewModel.sendMessage("second")
            runCurrent()
            first.completeExceptionally(PromptStoppedException())
            runCurrent()

            val state = viewModel.uiState.value
            assertEquals("first", state.editDraft)
            assertEquals(true, state.isRunning)
            assertEquals(listOf("Chat", "second"), state.messages.map { it.text })
            viewModel.release()
        }

    @Test
    fun `a command stopped before it went out comes back to the composer without an error`() =
        runTest(dispatcher) {
            val backend = FakeBackend().apply { sendFailure = PromptStoppedException() }
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Chat", contextTokens = 5_000L))
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", "Chat")
            advanceUntilIdle()

            viewModel.sendSlashCommand("review", "main")
            advanceUntilIdle()

            val state = viewModel.uiState.value
            assertEquals("/review main", state.editDraft)
            assertEquals(null, state.error)
            assertEquals(false, state.isRunning)
        }

    @Test
    fun `a compaction stopped before it began does not let the prompt out`() =
        runTest(dispatcher) {
            val backend = FakeBackend().apply { summarizeFailure = PromptStoppedException() }
            backend.messagesBySession["s1"] = listOf(assistantMessage("s1", "a1", "Long chat", contextTokens = 5_000L))
            backend.reportedUsage["s1"] = ContextUsage(usedTokens = 95_000L, windowTokens = 100_000L)
            val viewModel = ChatViewModel(backend)
            advanceUntilIdle()
            viewModel.openSession("s1", "Long")
            advanceUntilIdle()

            viewModel.sendMessage("hold this")
            advanceUntilIdle()

            assertEquals(listOf("summarize:s1::"), backend.operations)
            assertEquals("hold this", viewModel.uiState.value.editDraft)
            assertEquals(null, viewModel.uiState.value.error)
        }

    private class FakeDrafts : DraftStore {
        private val saved = mutableMapOf<String, Draft>()

        override fun save(
            sessionId: String,
            draft: Draft,
        ) {
            saved[sessionId] = draft
        }

        override fun load(sessionId: String): Draft? = saved[sessionId]

        override fun clear(sessionId: String) {
            saved.remove(sessionId)
        }
    }

    private class FakeBackend : RuntimeTarget {
        override val id: String = "fake-stale"
        override val displayName: String = "Fake stale"
        override val kind: BackendKind = BackendKind.LOCAL
        override val type: RuntimeType = RuntimeType.LOCAL
        override var agent: LocalAgent? = null
        override val capabilities: RuntimeCapabilities = RuntimeCapabilities(editMessages = true)
        override val state: StateFlow<RuntimeState> =
            MutableStateFlow<RuntimeState>(RuntimeState.Connected("test")).asStateFlow()

        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 20)
        val messagesBySession = mutableMapOf<String, List<OpenCodeMessage>>()
        val gateForSession = mutableMapOf<String, CompletableDeferred<Unit>>()
        val secondCallGateForSession = mutableMapOf<String, CompletableDeferred<Unit>>()
        private val callCountBySession = mutableMapOf<String, Int>()
        var deleteMessageResult: Boolean = true
        val reportedUsage = mutableMapOf<String, ContextUsage>()
        val operations = mutableListOf<String>()
        var summarizeGate: CompletableDeferred<Unit>? = null
        var sendFailure: Exception? = null
        var summarizeFailure: Exception? = null
        val sendGates = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun contextUsage(sessionId: String): ContextUsage? = reportedUsage[sessionId]

        override suspend fun summarizeSession(
            sessionId: String,
            providerId: String,
            modelId: String,
        ): Boolean {
            operations += "summarize:$sessionId:$providerId:$modelId"
            summarizeGate?.await()
            summarizeFailure?.let { throw it }
            return true
        }

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "test"))

        override fun disconnect() = Unit

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "test")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = OpenCodeSession(id = "s1", title = title ?: "", directory = directory, time = OpenCodeTime(created = 1L))

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> {
            val count = (callCountBySession[sessionId] ?: 0) + 1
            callCountBySession[sessionId] = count
            if (count == 2) {
                secondCallGateForSession.remove(sessionId)?.await()
            }
            gateForSession.remove(sessionId)?.await()
            return messagesBySession[sessionId].orEmpty()
        }

        override suspend fun deleteMessage(
            sessionId: String,
            messageId: String,
        ): Boolean = deleteMessageResult

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            operations += "send:$sessionId:${request.text}"
            sendGates[request.text]?.await()
            sendFailure?.let { throw it }
        }

        override suspend fun executeCommand(
            sessionId: String,
            command: String,
            arguments: String,
        ) {
            sendFailure?.let { throw it }
        }

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = events
    }

    private fun userMessage(
        sessionId: String,
        id: String,
        text: String,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = id, sessionId = sessionId, role = "user", time = OpenCodeTime(created = 1L)),
            parts = listOf(OpenCodePart(id = "$id-part", type = "text", text = text)),
        )

    private fun assistantMessage(
        sessionId: String,
        id: String,
        text: String,
        contextTokens: Long,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = id,
                    sessionId = sessionId,
                    role = "assistant",
                    time = OpenCodeTime(created = 2L, completed = 3L),
                    tokens = OpenCodeSessionTokens(input = contextTokens),
                ),
            parts = listOf(OpenCodePart(id = "$id-part", type = "text", text = text)),
        )
}
