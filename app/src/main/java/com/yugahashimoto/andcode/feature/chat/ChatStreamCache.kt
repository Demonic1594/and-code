package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * What [ChatViewModel] keeps of the open chat's live stream: the parts streamed into each reply that
 * no transcript read has carried yet, every message's role, and the generation that orders
 * transcript reads. Streamed parts are written into the view model's state as they arrive.
 *
 * The view model decides which events reach here and when a turn's end clears the cache.
 */
internal class ChatStreamCache(
    private val uiState: MutableStateFlow<ChatUiState>,
    /** Whether a rewind dropped the message for good, so a transcript read leaves it out. */
    private val isDiscarded: (messageId: String) -> Boolean,
) {
    private val streamedParts = mutableMapOf<String, LinkedHashMap<String, ChatPart>>()

    /** Message id to role, learned from `message.updated`, so user echoes can be skipped. */
    private val messageRoles = mutableMapOf<String, String>()

    /**
     * Bumped by every read that replaces the transcript, so a re-read that comes back after a
     * newer one (or after the turn's own end-of-run reload) is dropped instead of rolling the chat
     * back to an older snapshot.
     */
    var transcriptGeneration: Long = 0L
        private set

    /**
     * The replies streamed in so far. A transcript that does not carry them yet would drop them in a
     * merge, so a read snapshots these first and keeps them.
     */
    val streamedIds: Set<String> get() = streamedParts.keys.toSet()

    /** Drops the streamed parts, once a transcript read carries them. */
    fun clearStreamed() = streamedParts.clear()

    /** Starts a transcript read and returns its generation, which makes any read still out stale. */
    fun nextTranscript(): Long = ++transcriptGeneration

    /** Forgets everything about the chat being left, and makes its reads still out stale. */
    fun forgetChat() {
        streamedParts.clear()
        transcriptGeneration++
        messageRoles.clear()
    }

    /** Lets go of what is held, for a view model the user has moved away from. */
    fun release() {
        streamedParts.clear()
        messageRoles.clear()
    }

    fun recordRole(
        messageId: String,
        role: String,
    ) {
        messageRoles[messageId] = role
    }

    /** Whether [messageId] is the user's own prompt, whose parts the server echoes back. */
    fun isUserMessage(messageId: String): Boolean = messageRoles[messageId] == "user"

    /** Streams a part into its reply, keeping text that deltas brought before it. */
    fun showPart(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
    ) {
        if (messageId !in streamedParts && updateSettledSubagentCard(messageId, partId, chatPart)) return
        val messageParts = streamedParts.getOrPut(messageId) { linkedMapOf() }
        val mergedPart = mergeStreamedPart(messageParts[partId], chatPart)
        messageParts[partId] = mergedPart
        updateStreamingMessage(messageId, messageParts.values.toList())
    }

    /** Appends a text or reasoning delta to its part, starting the part if it has not come yet. */
    fun showDelta(event: OpenCodeEvent.MessagePartDelta) {
        val messageParts = streamedParts.getOrPut(event.messageId) { linkedMapOf() }
        val updatedPart = appendStreamedDelta(messageParts[event.partId], event) ?: return
        messageParts[event.partId] = updatedPart
        updateStreamingMessage(event.messageId, messageParts.values.toList())
    }

    /** Takes [replies], as they are on screen, as the streamed copy, so the next delta extends them. */
    fun adopt(replies: List<ChatMessage>) {
        replies.forEach { message ->
            streamedParts[message.id] = LinkedHashMap(message.parts.associateBy { it.id })
        }
    }

    /** [message] as the chat shows it, learning its role; null for one a rewind dropped. */
    fun toUiMessage(message: OpenCodeMessage): ChatMessage? {
        if (isDiscarded(message.info.id)) return null
        messageRoles[message.info.id] = message.info.role
        return toChatMessage(message)
    }

    /**
     * Applies an update to a subagent card of a message whose turn is already over, in place.
     *
     * A subagent can outlive the turn that launched it (Antigravity children keep running after the
     * parent's process exits), so its card keeps changing after the idle cleared this cache. Taking
     * the streaming path then would rebuild the message from that empty cache: the reply text and
     * every other part would be replaced by the lone card, and the chat would show the turn as
     * running again. Returns false when this is not such an update.
     */
    private fun updateSettledSubagentCard(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
    ): Boolean {
        if ((chatPart as? ChatPart.Tool)?.subagent == null) return false
        var applied = false
        uiState.update { state ->
            val index = state.messages.indexOfFirst { it.id == messageId }
            val message = state.messages.getOrNull(index)?.takeUnless { it.isStreaming } ?: return@update state
            val partIndex = message.parts.indexOfFirst { it.id == partId }
            val parts = message.parts.toMutableList().apply { if (partIndex >= 0) this[partIndex] = chatPart else add(chatPart) }
            applied = true
            state.copy(messages = state.messages.toMutableList().apply { this[index] = message.copy(parts = parts) })
        }
        return applied
    }

    private fun updateStreamingMessage(
        messageId: String,
        parts: List<ChatPart>,
    ) {
        uiState.update { state -> withStreamedParts(state, messageId, parts) }
    }
}
