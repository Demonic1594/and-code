package com.yugahashimoto.andcode.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHeldPromptsTest {
    private val uiState = MutableStateFlow(ChatUiState(sessionId = "a", isConnected = true))
    private val sendBehavior = MutableStateFlow("interrupt")
    private var restoring = false
    private val sent = mutableListOf<Pair<String, Boolean>>()

    private fun heldPrompts(scope: CoroutineScope = TestScope()) =
        ChatHeldPrompts(
            scope = scope,
            uiState = uiState,
            sendBehavior = sendBehavior,
            restoreInFlight = { restoring },
            send = { prompt, sendNow -> sent += prompt.text to sendNow },
        )

    private val held = heldPrompts()

    @Test
    fun `only the open chat's prompts go out, one at a time`() {
        held.hold(prompt("a1", "a"))
        held.hold(prompt("b1", "b"))
        held.hold(prompt("a2", "a"))

        held.drain()
        assertEquals(listOf("a1" to false), sent)
        held.drain()
        held.drain()
        assertEquals(listOf("a1" to false, "a2" to false), sent)

        uiState.value = uiState.value.copy(sessionId = "b")
        held.drain()
        assertEquals("b1", sent.last().first)
    }

    @Test
    fun `nothing goes out while a rewind or file restore lands, or in a read-only view`() {
        held.hold(prompt("a1", "a"))

        uiState.value = uiState.value.copy(isRewinding = true)
        held.drain()
        uiState.value = uiState.value.copy(isRewinding = false, isReadOnly = true)
        held.drain()
        uiState.value = uiState.value.copy(isReadOnly = false)
        restoring = true
        held.drain()
        assertTrue(sent.isEmpty())

        // Sending one at once waits for the restore too.
        val now = prompt("now", "a")
        held.hold(now)
        held.sendNow(now.id)
        assertTrue(sent.isEmpty())

        restoring = false
        held.drain()
        assertEquals(listOf("a1" to false), sent)
    }

    @Test
    fun `offline prompts go out first, and the rest wait for the next idle`() {
        held.hold(prompt("queued", "a"))
        held.holdOffline(prompt("offline1", "a"))
        held.holdOffline(prompt("other", "b"))
        held.holdOffline(prompt("offline2", "a"))
        uiState.value = uiState.value.copy(isRunning = true, offlineQueue = listOf("offline1", "offline2"), isOfflineQueued = true)

        held.drainHeld()

        assertEquals(listOf("offline1" to false), sent)
        assertEquals(emptyList<String>(), uiState.value.offlineQueue)
        assertFalse(uiState.value.isOfflineQueued)

        uiState.value = uiState.value.copy(isRunning = false)
        held.drainHeld()
        held.drainHeld()
        assertEquals(listOf("offline1", "queued", "offline2"), sent.map { it.first })

        // The other chat's offline prompt waits for that chat.
        held.drainHeld()
        assertEquals(3, sent.size)
        uiState.value = uiState.value.copy(sessionId = "b")
        held.drainHeld()
        assertEquals("other", sent.last().first)
    }

    @Test
    fun `a new chat's prompts follow only its own session`() {
        uiState.value = uiState.value.copy(sessionId = null)
        held.hold(prompt("first chat", sessionId = null, generation = 1))
        held.hold(prompt("second chat", sessionId = null, generation = 2))

        held.adopt("s1", generation = 1)
        held.dropNewChatPrompts()

        held.drain()
        assertTrue(sent.isEmpty())
        uiState.value = uiState.value.copy(sessionId = "s1")
        held.drain()
        held.drain()
        assertEquals(listOf("first chat" to false), sent)
    }

    @Test
    fun `a prompt waits for a running turn only when it has to`() {
        assertFalse(held.holdsForRunningTurn(queues = true, sendNow = false))

        uiState.value = uiState.value.copy(isRunning = true)
        assertFalse(held.holdsForRunningTurn(queues = false, sendNow = false))
        assertTrue(held.holdsForRunningTurn(queues = true, sendNow = false))
        assertFalse(held.holdsForRunningTurn(queues = true, sendNow = true))

        sendBehavior.value = "queue"
        assertTrue(held.holdsForRunningTurn(queues = false, sendNow = false))
        assertFalse(held.holdsForRunningTurn(queues = false, sendNow = true))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the queue above the composer shows the open chat's prompts and acts on them`() =
        runTest(UnconfinedTestDispatcher()) {
            var canInterrupt = true
            val shown = heldPrompts(backgroundScope)
            shown.followOpenChat { canInterrupt }
            val first = prompt("first", "a")
            val second = prompt("second", "a")
            shown.hold(first)
            shown.hold(prompt("elsewhere", "b"))
            shown.hold(second)
            assertEquals(listOf("first", "second"), uiState.value.queuedPrompts.map { it.text })

            uiState.value = uiState.value.copy(editDraft = "typed", editDraftJoinsInput = true)
            shown.edit(first.id)
            assertEquals("typed\n\nfirst", uiState.value.editDraft)
            assertEquals(listOf("second"), uiState.value.queuedPrompts.map { it.text })

            shown.sendNow(second.id)
            assertEquals(listOf("second" to true), sent)
            assertTrue(uiState.value.queuedPrompts.isEmpty())

            canInterrupt = false
            val third = prompt("third", "a")
            shown.hold(third)
            assertFalse(uiState.value.canSendQueuedNow)
            shown.sendNow(third.id)
            assertEquals(1, sent.size)

            shown.remove(third.id)
            assertTrue(uiState.value.queuedPrompts.isEmpty())
            uiState.value = uiState.value.copy(sessionId = "b")
            assertEquals(listOf("elsewhere"), uiState.value.queuedPrompts.map { it.text })
        }

    private fun prompt(
        text: String,
        sessionId: String?,
        generation: Long = 0,
    ) = QueuedPrompt(text, emptyList(), emptyList(), sessionId, generation)
}
