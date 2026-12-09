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
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ChatRunWatch]: re-reading a chat the live stream fell behind on, and probing a run gone quiet. */
class ChatRunWatchTest {
    private val prompt = ChatMessage(id = "u1", isUser = true, parts = listOf(ChatPart.Text("u1-p", "fix it")))
    private val uiState = MutableStateFlow(ChatUiState(sessionId = "s1", messages = listOf(prompt), isRunning = true))
    private val streamCache = ChatStreamCache(uiState, isDiscarded = { false })
    private val backend = TranscriptBackend(listOf(message("u1", "user", "fix it")))
    private var clock = 0L
    private var inlineSubagent = false

    /** The sessions whose open questions were re-read, in order. */
    private val questionReads = mutableListOf<String>()

    private fun watch(scope: CoroutineScope): ChatRunWatch {
        val turnEnd =
            ChatTurnEnd(
                backend = backend,
                scope = scope,
                uiState = uiState,
                streamCache = streamCache,
                now = { clock },
                refreshContextUsage = {},
                onSettled = {},
            )
        return ChatRunWatch(
            backend = backend,
            scope = scope,
            uiState = uiState,
            streamCache = streamCache,
            turnEnd = turnEnd,
            now = { clock },
            isInlineSubagent = { inlineSubagent },
            refreshPendingQuestions = { questionReads += it },
        )
    }

    @Test
    fun `coming back after a while re-reads the open chat, and a glance away does not`() =
        runTest {
            val watch = watch(this)

            watch.onVisibilityChanged(onScreen = false)
            clock = RESYNC_AFTER_AWAY_MS - 1
            watch.onVisibilityChanged(onScreen = true)
            runCurrent()
            assertEquals(0, backend.reads)

            watch.onVisibilityChanged(onScreen = false)
            clock += RESYNC_AFTER_AWAY_MS
            watch.onVisibilityChanged(onScreen = true)
            runCurrent()
            assertEquals(1, backend.reads)
            assertEquals(listOf("s1"), questionReads)
        }

    @Test
    fun `a quiet running chat is re-read, then less often while it stays quiet`() =
        runTest {
            val watch = watch(this)

            clock = CATCH_UP_QUIET_MS
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(1, backend.reads)

            // The next re-read waits twice the interval.
            clock += CATCH_UP_INTERVAL_MS
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(1, backend.reads)

            clock += CATCH_UP_INTERVAL_MS
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(2, backend.reads)
        }

    @Test
    fun `progress puts the re-reads back on the short interval and takes a stall warning down`() =
        runTest {
            val watch = watch(this)
            uiState.value = uiState.value.copy(stall = StallDiagnosis(StallReason.NO_OUTPUT))
            clock = CATCH_UP_QUIET_MS
            watch.maybeCatchUp()
            runCurrent()

            clock += 1
            watch.recordProgress()

            assertNull(uiState.value.stall)
            clock += CATCH_UP_QUIET_MS
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(2, backend.reads)
        }

    @Test
    fun `a chat showing a subagent inline is not replaced by the parent's transcript`() =
        runTest {
            inlineSubagent = true

            watch(this).resyncOpenChat()
            runCurrent()

            assertEquals(0, backend.reads)
            assertEquals(emptyList<String>(), questionReads)
        }

    @Test
    fun `a re-read settles a turn whose end never arrived, once the stream has been quiet`() =
        runTest {
            backend.transcript = listOf(message("u1", "user", "fix it"), message("a1", "assistant", "done", completed = 5L))
            val watch = watch(this)

            clock = CATCH_UP_QUIET_MS
            watch.resyncOpenChat()
            runCurrent()

            assertFalse(uiState.value.isRunning)
            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
        }

    @Test
    fun `a live stream holds off the re-read and keeps a re-read from settling the turn`() =
        runTest {
            backend.transcript = listOf(message("u1", "user", "fix it"), message("a1", "assistant", "done", completed = 5L))
            val watch = watch(this)

            // Progress has been quiet, but an event for another chat just came down the stream.
            clock = CATCH_UP_QUIET_MS
            watch.noteStreamEvent()
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(0, backend.reads)

            // Between two steps of a live turn the newest message is briefly complete too.
            watch.resyncOpenChat()
            runCurrent()
            assertEquals(1, backend.reads)
            assertTrue(uiState.value.isRunning)
            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
        }

    @Test
    fun `a dropped stream is re-read despite recent progress, and blamed for a silent run`() =
        runTest {
            val watch = watch(this)
            watch.streamError = "connection reset"

            clock = CATCH_UP_INTERVAL_MS
            watch.recordProgress()
            watch.maybeCatchUp()
            runCurrent()
            assertEquals(1, backend.reads)

            clock += STALL_THRESHOLD_MS
            watch.checkForStall()
            runCurrent()
            assertEquals(StallReason.STREAM_DISCONNECTED, uiState.value.stall?.reason)
            assertEquals("connection reset", uiState.value.stall?.detail)
        }

    @Test
    fun `a run quiet past the threshold gets a verdict, and is probed again only after the recheck wait`() =
        runTest {
            val watch = watch(this)

            clock = STALL_THRESHOLD_MS
            watch.watchForStall()
            runCurrent()

            assertEquals(StallReason.NO_OUTPUT, uiState.value.stall?.reason)
            assertEquals(1, backend.healthChecks)
            // A question the app never received can be what blocks it, so the open ones are re-read.
            assertEquals(listOf("s1"), questionReads)

            clock += STALL_CHECK_INTERVAL_MS
            watch.watchForStall()
            runCurrent()
            assertEquals(1, backend.healthChecks)

            clock += STALL_RECHECK_INTERVAL_MS
            watch.watchForStall()
            runCurrent()
            assertEquals(2, backend.healthChecks)
            // The same verdict again: nothing new to fetch.
            assertEquals(listOf("s1"), questionReads)
        }

    @Test
    fun `a run that showed progress recently is not probed`() =
        runTest {
            val watch = watch(this)

            clock = STALL_THRESHOLD_MS
            watch.recordProgress()
            clock += STALL_THRESHOLD_MS - 1
            watch.checkForStall()
            runCurrent()

            assertEquals(0, backend.healthChecks)
            assertNull(uiState.value.stall)
        }

    private fun message(
        id: String,
        role: String,
        text: String,
        completed: Long? = null,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role, time = OpenCodeTime(created = 1L, completed = completed)),
        parts = listOf(OpenCodePart(id = "$id-p", type = "text", text = text)),
    )

    /** A healthy backend whose transcript is [transcript], counting its reads and health checks. */
    private class TranscriptBackend(
        var transcript: List<OpenCodeMessage>,
    ) : OpenCodeBackend {
        var reads = 0
        var healthChecks = 0

        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL

        override suspend fun health(): OpenCodeHealth {
            healthChecks++
            return OpenCodeHealth(true, "1.18.5")
        }

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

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

        override suspend fun abortSession(sessionId: String) = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }
}
