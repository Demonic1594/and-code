package com.yugahashimoto.andcode.feature.chat

import kotlinx.coroutines.flow.StateFlow

/**
 * A prompt the runtime accepted but has not written into the transcript yet. OpenCode 2.x holds a
 * prompt that arrives mid-turn in its inbox and only records it once the turn in flight has ended,
 * which can take minutes; until then every reload of the transcript erased the bubble, so the send
 * looked lost. [recordedAtSend] counts the recorded user messages on screen when it was sent. The
 * runtime records waiting prompts in the order they were sent, so once more have been recorded
 * since than the [waitingAhead] prompts sent before this one, this one has been recorded too, even
 * under other wording.
 */
private data class UndeliveredPrompt(
    val sessionId: String,
    val bubble: ChatMessage,
    val recordedAtSend: Int,
    val waitingAhead: Int,
)

/**
 * The prompts [ChatViewModel] sent into a running turn that the runtime has not recorded yet, so a
 * transcript reload keeps their bubbles ([mergeReloadedMessages]'s `retainUserIds`) and reopening the
 * chat shows them again. Sends into an idle chat are recorded straight away and are not tracked.
 *
 * Read and written on the view model's dispatcher only.
 */
internal class ChatUndeliveredPrompts(
    private val uiState: StateFlow<ChatUiState>,
    /** Whether a user bubble is a prompt shown while offline, which the runtime has not seen either. */
    private val isOfflinePlaceholder: (messageId: String) -> Boolean,
) {
    private var prompts: List<UndeliveredPrompt> = emptyList()

    /**
     * Notes that the prompt drawn as [bubbleId] was handed to [sessionId], so the bubble outlives the
     * reloads that come before the runtime records it.
     */
    fun track(
        sessionId: String,
        bubbleId: String,
    ) {
        val messages = uiState.value.messages
        val bubble = messages.lastOrNull { it.id == bubbleId } ?: return
        // An image sent without text is held the same way, so only an empty bubble is skipped.
        if (bubble.text.isBlank() && bubble.attachments.isEmpty()) return
        val others = prompts.filterNot { it.bubble.id == bubble.id }
        val onScreen = messages.mapTo(mutableSetOf()) { it.id }
        prompts = others +
            UndeliveredPrompt(
                sessionId = sessionId,
                bubble = bubble,
                // Less the bubble itself, which is not tracked yet as this counts.
                recordedAtSend = recordedUserCount(messages) - 1,
                // Only those still drawn as this client's own bubble: one the runtime's copy has
                // already replaced is counted in recordedAtSend and is not waited on.
                waitingAhead = others.count { it.sessionId == sessionId && it.bubble.id in onScreen },
            )
    }

    /** Stops keeping [bubbleId]'s bubble, for a send that failed. */
    fun forget(bubbleId: String) {
        prompts = prompts.filterNot { it.bubble.id == bubbleId }
    }

    /**
     * Bubble ids of [sessionId]'s prompts still waiting to be recorded, for a transcript reload to
     * keep. Reading it also drops the ones that are done (see [live]).
     */
    fun pendingIds(sessionId: String?): Set<String> = live(sessionId).mapTo(mutableSetOf()) { it.bubble.id }

    /** The bubbles of [sessionId]'s prompts not recorded yet, for reopening the chat. */
    fun bubbles(sessionId: String): List<ChatMessage> = prompts.filter { it.sessionId == sessionId }.map { it.bubble }

    /**
     * Drops [sessionId]'s prompts that the freshly loaded [transcript] already carries. A chat
     * reopened after the runtime recorded one under other wording would otherwise show the restored
     * bubble beside the runtime's copy, and nothing reloads an idle chat to clear it. The runtime's
     * copy is told apart by count, as in [live]; the transcript holds only recorded messages, so all
     * of its user messages count.
     */
    fun pruneRecordedIn(
        sessionId: String,
        transcript: List<ChatMessage>,
    ) {
        val recordedNow = transcript.count { it.isUser }
        prompts = prompts.filterNot { it.sessionId == sessionId && recordedNow - it.recordedAtSend > it.waitingAhead }
    }

    /**
     * [sessionId]'s prompts that are still waiting to be recorded. Checked against the chat on
     * screen, so reading it also drops the ones that are done: a bubble the last reload replaced with
     * the runtime's own copy (or removed), and a prompt the runtime has recorded under other wording
     * (see [UndeliveredPrompt.waitingAhead]).
     */
    private fun live(sessionId: String?): List<UndeliveredPrompt> {
        if (sessionId == null) return emptyList()
        if (sessionId == uiState.value.sessionId) {
            val messages = uiState.value.messages
            val onScreen = messages.mapTo(mutableSetOf()) { it.id }
            val recordedNow = recordedUserCount(messages)

            fun recorded(prompt: UndeliveredPrompt): Boolean =
                prompt.bubble.id !in onScreen || recordedNow - prompt.recordedAtSend > prompt.waitingAhead

            prompts = prompts.filterNot { it.sessionId == sessionId && recorded(it) }
        }
        return prompts.filter { it.sessionId == sessionId }
    }

    /** User messages in [messages] that are not this client's own bubbles for unrecorded prompts. */
    private fun recordedUserCount(messages: List<ChatMessage>): Int {
        val localIds = prompts.mapTo(mutableSetOf()) { it.bubble.id }
        return messages.count { it.isUser && it.id !in localIds && !isOfflinePlaceholder(it.id) }
    }
}
