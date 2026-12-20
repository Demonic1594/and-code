package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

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
    /** Whether a prompt was steered into its session's running turn, which the transcript does not record. */
    private val isSteered: (sessionId: String, messageId: String) -> Boolean = { _, _ -> false },
    /** The clock that times a turn the stream starts without a busy event. */
    private val now: () -> Long = System::currentTimeMillis,
    /** What a transcript read becomes, message for message; see [TranscriptBubbles]. */
    private val bubbles: TranscriptBubbles = TranscriptBubbles(),
    /**
     * Where a transcript is converted. Null, the default, converts where the read runs: on the app's
     * main thread, which a long transcript would freeze, so the app passes a dispatcher beside it
     * (see `ChatViewModel`). Tests keep the default: a virtual clock does not wait for another thread.
     */
    private val transcriptDispatcher: CoroutineDispatcher? = null,
) {
    private val streamedParts = mutableMapOf<String, LinkedHashMap<String, ChatPart>>()

    /** Message id to role, learned from `message.updated`, so user echoes can be skipped. */
    private val messageRoles = mutableMapOf<String, String>()

    /**
     * Whether the chat was opened and its transcript is not on screen yet ([adoptTranscript]). A delta
     * then can belong to a part that began before this chat was being followed: it holds the part's
     * end, not its whole text.
     */
    private var awaitingTranscript = false

    /** Message id to the parts a delta started while [awaitingTranscript], whose start only the transcript has. */
    private val begunMidway = mutableMapOf<String, MutableSet<String>>()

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
    fun clearStreamed() {
        streamedParts.clear()
        begunMidway.clear()
    }

    /** The ids of [messageId]'s streamed parts whose start came before the chat was opened. */
    fun partsBegunMidway(messageId: String): Set<String> = begunMidway[messageId].orEmpty().toSet()

    /** Starts a transcript read and returns its generation, which makes any read still out stale. */
    fun nextTranscript(): Long = ++transcriptGeneration

    /**
     * Forgets everything about the chat being left, and makes its reads still out stale. An opened
     * chat's transcript is on its way ([awaitTranscript]); a new chat has none to wait for.
     */
    fun forgetChat(awaitTranscript: Boolean = true) {
        streamedParts.clear()
        begunMidway.clear()
        awaitingTranscript = awaitTranscript
        transcriptGeneration++
        messageRoles.clear()
        bubbles.forget()
    }

    /** Lets go of what is held, for a view model the user has moved away from. */
    fun release() {
        streamedParts.clear()
        begunMidway.clear()
        messageRoles.clear()
        bubbles.forget()
    }

    /**
     * Reads [sessionId]'s transcript and converts it off the main thread ([TranscriptBubbles]); a
     * failure, the read's or the conversion's, is the result's. What a read came to is [shown] as
     * bubbles.
     */
    suspend fun readTranscript(
        backend: OpenCodeBackend,
        sessionId: String,
    ): Result<TranscriptRead> = runCatching { converted(backend.listMessages(sessionId)) }

    /** A transcript that was read some other way, converted as [readTranscript] does. */
    suspend fun converted(server: List<OpenCodeMessage>): TranscriptRead {
        val dispatcher = transcriptDispatcher
        val converted =
            if (dispatcher == null) {
                bubbles.convert(server)
            } else {
                // A reader that was cancelled meanwhile does not keep a thread converting to the end.
                withContext(dispatcher) { bubbles.convert(server) { !isActive } }
            }
        return TranscriptRead(server, converted)
    }

    /** The bubbles of [read] as the chat shows them, one for each message it has something to show for. */
    fun shown(read: TranscriptRead): List<ChatMessage> =
        read.server.indices.mapNotNull { index -> shownMessage(read.server[index], read.bubbles[index]) }

    fun recordRole(
        messageId: String,
        role: String,
    ) {
        messageRoles[messageId] = role
    }

    /** Whether [messageId] is the user's own prompt, whose parts the server echoes back. */
    fun isUserMessage(messageId: String): Boolean = messageRoles[messageId] == "user"

    /**
     * Streams a part into its reply, keeping text that deltas brought before it. A [settled] part
     * (Codex: a background command finishing after its turn) updates the stored reply in place.
     */
    fun showPart(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
        settled: Boolean = false,
    ) {
        if (settled) {
            updateSettledPart(messageId, partId, chatPart)
            return
        }
        if (messageId !in streamedParts && (chatPart as? ChatPart.Tool)?.subagent != null &&
            updateSettledPart(messageId, partId, chatPart)
        ) {
            return
        }
        val messageParts = streamedParts.getOrPut(messageId) { linkedMapOf() }
        val mergedPart = mergeStreamedPart(messageParts[partId], chatPart)
        messageParts[partId] = mergedPart
        // The part event carries the whole text so far.
        if (mergedPart == chatPart) begunMidway[messageId]?.remove(partId)
        updateStreamingMessage(messageId, messageParts.values.toList())
    }

    /** Appends a text or reasoning delta to its part, starting the part if it has not come yet. */
    fun showDelta(event: OpenCodeEvent.MessagePartDelta) {
        val messageParts = streamedParts.getOrPut(event.messageId) { linkedMapOf() }
        val existing = messageParts[event.partId]
        val updatedPart = appendStreamedDelta(existing, event) ?: return
        if (existing == null && awaitingTranscript) begunMidway.getOrPut(event.messageId) { mutableSetOf() } += event.partId
        messageParts[event.partId] = updatedPart
        updateStreamingMessage(event.messageId, messageParts.values.toList())
    }

    /** Takes [replies], as they are on screen, as the streamed copy, so the next delta extends them. */
    fun adopt(replies: List<ChatMessage>) {
        replies.forEach { message ->
            streamedParts[message.id] = LinkedHashMap(message.parts.associateBy { it.id })
            begunMidway.remove(message.id)
        }
    }

    /**
     * A transcript merged with the stream is on screen as [messages]. While the turn runs ([running]),
     * the replies after the last recorded prompt become the streamed copy: the cache held only what
     * streamed since the chat was opened, so the next part or delta would otherwise show those few
     * parts in place of every part already on screen, text and tool cards alike, until the turn's end
     * reloads it. [unrecorded] names the bubbles of prompts sent into the turn that the runtime has not
     * recorded yet: they are drawn last, after the reply still streaming.
     */
    fun adoptTranscript(
        messages: List<ChatMessage>,
        running: Boolean,
        unrecorded: Set<String> = emptySet(),
    ) {
        awaitingTranscript = false
        if (running) {
            val lastUser = messages.indexOfLast { it.isUser && it.id !in unrecorded }
            adopt(messages.drop(lastUser + 1).filter { !it.isUser && it.parts.isNotEmpty() })
        }
        // The merge that put [messages] on screen joined those parts to their start.
        begunMidway.clear()
    }

    /**
     * The opened chat's transcript did not load. Parts begun so far keep their mark, for a later read
     * to join to their start; parts that begin from here on are whole.
     */
    fun transcriptUnavailable() {
        awaitingTranscript = false
    }

    /** [message] as the chat shows it, learning its role; null for one a rewind dropped. */
    fun toUiMessage(message: OpenCodeMessage): ChatMessage? = shownMessage(message, toChatMessage(message))

    /**
     * [bubble], the converted [message], as the chat shows it: nothing for a message a rewind
     * dropped, and marked as steered for a prompt that joined its turn. What only this thread
     * decides, so it stays here while the conversion itself is done beside the main thread.
     */
    private fun shownMessage(
        message: OpenCodeMessage,
        bubble: ChatMessage?,
    ): ChatMessage? {
        if (isDiscarded(message.info.id)) return null
        messageRoles[message.info.id] = message.info.role
        if (bubble == null) return null
        return if (bubble.isUser && isSteered(message.info.sessionId, message.info.id)) bubble.copy(steered = true) else bubble
    }

    /**
     * Updates a tool or subagent card in place after its turn ends.
     *
     * A subagent can outlive the turn that launched it (Antigravity children keep running after the
     * parent's process exits), so its card keeps changing after the idle cleared this cache. Taking
     * the streaming path then would rebuild the message from that empty cache: the reply text and
     * every other part would be replaced by the lone card, and the chat would show the turn as
     * running again. Returns false when this is not such an update.
     */
    private fun updateSettledPart(
        messageId: String,
        partId: String,
        chatPart: ChatPart,
    ): Boolean {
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
        uiState.update { state -> withStreamedParts(state, messageId, parts, now) }
    }
}
