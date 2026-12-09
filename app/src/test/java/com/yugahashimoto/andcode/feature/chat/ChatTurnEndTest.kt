package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ChatTurnEnd]: which idles end a turn, settling it, and the transcript read after. */
class ChatTurnEndTest {
    private val prompt = ChatMessage(id = "u1", isUser = true, parts = listOf(ChatPart.Text("u1-p", "fix it")))
    private val uiState = MutableStateFlow(ChatUiState(sessionId = "s1", messages = listOf(prompt), isRunning = true))
    private val streamCache = ChatStreamCache(uiState, isDiscarded = { false })
    private val backend = TranscriptBackend(listOf(message("u1", "user", "fix it")))
    private var clock = 0L

    /** What the settle called back, in order. */
    private val callbacks = mutableListOf<String>()
    private var settles = 0

    private fun turnEnd(scope: CoroutineScope = TestScope()) =
        ChatTurnEnd(
            backend = backend,
            scope = scope,
            uiState = uiState,
            streamCache = streamCache,
            now = { clock },
            refreshContextUsage = { callbacks += "context:$it" },
            onSettled = {
                settles++
                callbacks += "settled"
            },
        )

    @Test
    fun `an idle settles the turn and the reload keeps the reply only this client streamed`() =
        runTest {
            val turnEnd = turnEnd(this)
            streamCache.showPart("a1", "p1", ChatPart.Text("p1", "partial"))
            val generation = streamCache.transcriptGeneration

            turnEnd.settleIdle("s1")

            val settled = uiState.value
            assertFalse(settled.isRunning)
            assertFalse(settled.isThinking)
            assertFalse(settled.messages.any { it.isStreaming })
            assertEquals(emptySet<String>(), streamCache.streamedIds)
            assertTrue(streamCache.transcriptGeneration > generation)
            assertEquals(listOf("context:s1", "settled"), callbacks)

            runCurrent()

            assertEquals(listOf("u1", "a1"), uiState.value.messages.map { it.id })
        }

    @Test
    fun `an idle echoing the last settle is ignored, and one past the window settles again`() {
        val turnEnd = turnEnd()

        turnEnd.settleIdle("s1")
        clock = 749L
        turnEnd.settleIdle("s1")
        assertEquals(1, settles)

        clock = 750L
        turnEnd.settleIdle("s1")
        assertEquals(2, settles)
    }

    @Test
    fun `another session's idle inside the window settles`() {
        val turnEnd = turnEnd()

        turnEnd.settleIdle("s1")
        clock = 10L
        turnEnd.settleIdle("s2")

        assertEquals(2, settles)
    }

    @Test
    fun `an idle inside an open interrupt window is ignored until the window closes`() {
        val turnEnd = turnEnd()
        turnEnd.openInterruptWindow("s1")

        turnEnd.settleIdle("s1")
        assertEquals(0, settles)
        assertTrue(uiState.value.isRunning)

        turnEnd.closeInterruptWindow("s1")
        turnEnd.settleIdle("s1")
        assertEquals(1, settles)
    }

    @Test
    fun `leaving a chat forgets its interrupts and its last settle`() {
        val turnEnd = turnEnd()
        turnEnd.openInterruptWindow("s1")
        turnEnd.forgetInterrupts()
        turnEnd.settleIdle("s1")

        turnEnd.forgetLastSettle()
        turnEnd.settleIdle("s1")

        assertEquals(2, settles)
    }

    @Test
    fun `a reload that comes back after the user opened another chat is dropped`() =
        runTest {
            val turnEnd = turnEnd(this)
            val otherChat = listOf(ChatMessage(id = "b1", isUser = true, parts = listOf(ChatPart.Text("b1-p", "other"))))

            turnEnd.refreshMessages("s1")
            uiState.update { it.copy(chatGeneration = it.chatGeneration + 1, messages = otherChat) }
            runCurrent()

            assertEquals(otherChat, uiState.value.messages)
        }

    private fun message(
        id: String,
        role: String,
        text: String,
    ) = OpenCodeMessage(
        info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = role),
        parts = listOf(OpenCodePart(id = "$id-p", type = "text", text = text)),
    )

    /** A backend whose transcript is [transcript]; nothing else is used. */
    private class TranscriptBackend(
        private val transcript: List<OpenCodeMessage>,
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

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = transcript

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
