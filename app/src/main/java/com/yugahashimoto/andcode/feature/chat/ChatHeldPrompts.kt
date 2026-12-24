package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.PromptAttachment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

internal data class QueuedPrompt(
    val text: String,
    val attachments: List<PromptAttachment>,
    val imagePreviews: List<Bitmap>,
    /**
     * The chat it was written in; null while that chat is new and has no session yet. Only the open
     * chat's prompts are sent, so one queued in another chat never lands here.
     */
    val sessionId: String?,
    /** The chat generation it was queued in, so a new chat's prompts follow only that chat's session. */
    val chatGeneration: Long,
    /** False for a review from the diff screen, which must not touch the composer when it goes out. */
    val fromComposer: Boolean = true,
    /** For a retry, the model and agent its prompt went to; null goes with the picker's. */
    val model: OpenCodeModelReference? = null,
    val agent: String? = null,
    /** Names it for the actions on the queue above the composer. */
    val id: String = UUID.randomUUID().toString(),
)

/**
 * The prompts [ChatViewModel] holds back: those waiting for a running turn, and those written while
 * the runtime was unreachable. One queue of each is shared by every chat the view model has shown;
 * only the open chat's prompts are ever sent. Launches on the view model's scope and writes into its
 * state.
 *
 * Sending stays in the view model; a held prompt goes out through [send], with the prompt's own
 * attachments, leaving the composer alone.
 */
internal class ChatHeldPrompts(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    /** The user's send behaviour, "interrupt" or "queue". */
    private val sendBehavior: StateFlow<String>,
    /** Whether a file restore is landing; held prompts wait for it as they wait for a rewind. */
    private val restoreInFlight: () -> Boolean,
    private val send: (prompt: QueuedPrompt, sendNow: Boolean) -> Unit,
) {
    private val messageQueue = MutableStateFlow<List<QueuedPrompt>>(emptyList())
    private val offlineMessageQueue = MutableStateFlow<List<QueuedPrompt>>(emptyList())

    /**
     * Keeps [ChatUiState.queuedPrompts] to the open chat's held prompts, for the queue above the
     * composer. [canInterrupt] is false for a runtime whose prompts always wait.
     */
    fun followOpenChat(canInterrupt: () -> Boolean) {
        scope.launch {
            combine(messageQueue, uiState.map { it.sessionId }.distinctUntilChanged()) { queue, sessionId ->
                // An image is in both lists (its preview pairs with it), so only attachments count.
                queue.filter { it.sessionId == sessionId }.map { QueuedPromptView(it.id, it.text, it.attachments.size) }
            }.distinctUntilChanged().collect { held ->
                val canSendNow = canInterrupt()
                uiState.update { it.copy(queuedPrompts = held, canSendQueuedNow = canSendNow) }
            }
        }
    }

    /** Holds [prompt] until the running turn ends. */
    fun hold(prompt: QueuedPrompt) {
        messageQueue.update { it + prompt }
    }

    /** Holds [prompt] until the runtime is reachable again. */
    fun holdOffline(prompt: QueuedPrompt) {
        offlineMessageQueue.update { it + prompt }
    }

    /** Sends what queued up while a rewind or file restore was landing, now that things are settled. */
    fun drainHeld() {
        val state = uiState.value
        if (state.isConnected && offlineMessageQueue.value.any { it.sessionId == state.sessionId }) {
            drainOffline()
        } else if (!state.isRunning) {
            drain()
        }
    }

    /**
     * Sends the open chat's next held prompt. Prompts held for another chat stay held until that chat
     * is open again and finishes a turn: sending one on the way back in could interrupt a turn the
     * app has not yet heard is still running.
     */
    fun drain() {
        // A read-only subagent view cannot send; the queue waits for the parent chat.
        if (uiState.value.isReadOnly) return
        // A send is waiting for the user to decide about compacting: it goes first, or drains after.
        if (uiState.value.compactionQuestion != null) return
        // Held, not dropped: send() refuses while a rewind lands, and the rewind drains after.
        if (uiState.value.isRewinding || restoreInFlight()) return
        val queued = messageQueue.value
        val next = queued.indexOfFirst { it.sessionId == uiState.value.sessionId }
        if (next >= 0) {
            messageQueue.value = queued.filterIndexed { index, _ -> index != next }
            sendQueued(queued[next])
        } else if (uiState.value.isConnected) {
            // Written offline here while another chat was open when the connection came back.
            drainOffline()
        }
    }

    /** Sends the open chat's first prompt written offline; the rest join the queue for the next idle. */
    fun drainOffline() {
        // A read-only subagent view cannot send; the queue waits for the parent chat.
        if (uiState.value.isReadOnly) return
        if (uiState.value.isRewinding || restoreInFlight()) return
        val (open, others) = offlineMessageQueue.value.partition { it.sessionId == uiState.value.sessionId }
        if (open.isEmpty()) return
        offlineMessageQueue.value = others
        uiState.update { it.copy(offlineQueue = emptyList(), isOfflineQueued = false) }
        messageQueue.update { it + open.drop(1) }
        sendQueued(open.first())
    }

    /**
     * A new chat's held prompts were queued before it had an id: they belong to the session it got.
     * Only that chat's: one started after it, while its session was still being created, keeps its own.
     */
    fun adopt(
        sessionId: String,
        generation: Long,
    ) {
        val adopt = { queue: List<QueuedPrompt> ->
            queue.map { if (it.sessionId == null && it.chatGeneration == generation) it.copy(sessionId = sessionId) else it }
        }
        messageQueue.update(adopt)
        offlineMessageQueue.update(adopt)
    }

    /** Leaving a new chat that never got a session leaves its held prompts nowhere to go. */
    fun dropNewChatPrompts() {
        messageQueue.update { queue -> queue.filter { it.sessionId != null } }
        offlineMessageQueue.update { queue -> queue.filter { it.sessionId != null } }
    }

    /**
     * Whether a prompt sent now waits for the running turn: with send behaviour "queue" (or "steer",
     * when the runtime could not take it into the turn), or when
     * [queues] says this prompt always waits (a runtime that cannot interrupt, a review); never for
     * a prompt the user chose to send now.
     */
    fun holdsForRunningTurn(
        queues: Boolean,
        sendNow: Boolean,
    ): Boolean = !sendNow && uiState.value.isRunning && (sendBehavior.value in WAITING_BEHAVIOURS || queues)

    /** Drops a held prompt; it is not sent. */
    fun remove(id: String) {
        messageQueue.update { queue -> queue.filterNot { it.id == id } }
    }

    /**
     * Takes a held prompt back into the composer to change it, with its attachments; it joins what
     * the user is typing rather than replacing it. A review from the diff screen comes back as plain
     * text and goes out again as an ordinary message. A file that could not go to the model is
     * already a note in the text, so it comes back as that note, not as a chip.
     */
    fun edit(id: String) {
        val prompt = messageQueue.value.firstOrNull { it.id == id } ?: return
        remove(id)
        uiState.update {
            // Two taken back before the composer picks the first up both arrive.
            val pending = it.editDraft.takeIf { _ -> it.editDraftJoinsInput }
            it.copy(
                editDraft = listOfNotNull(pending, prompt.text).joinToString("\n\n"),
                editDraftJoinsInput = true,
                attachments = it.attachments + prompt.attachments,
                imagePreviews = it.imagePreviews + prompt.imagePreviews,
            )
        }
    }

    /**
     * Sends a held prompt at once, stopping the running turn as the "interrupt" send behaviour does.
     * Not for a runtime that cannot interrupt a turn, whose prompts always wait.
     */
    fun sendNow(id: String) {
        if (!uiState.value.canSendQueuedNow) return
        val prompt = messageQueue.value.firstOrNull { it.id == id } ?: return
        if (uiState.value.isRewinding || restoreInFlight()) return
        remove(id)
        sendQueued(prompt, sendNow = true)
    }

    /**
     * Sends one held prompt and leaves the rest of the queue for the next idle.
     *
     * Firing a whole queue at once only worked while a send could not interrupt: the first prompt
     * marks the chat as running, so every prompt after it would now abort the turn the one before it
     * just started and take its place. See [ChatSentTurn.interruptRunningTurn].
     */
    private fun sendQueued(
        queuedPrompt: QueuedPrompt,
        sendNow: Boolean = false,
    ) = send(queuedPrompt, sendNow)

    private companion object {
        /** Send behaviours under which a prompt waits for the running turn. */
        val WAITING_BEHAVIOURS = setOf("queue", "steer")
    }
}
