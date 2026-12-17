package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Edit and resend, and delete from here, for [ChatViewModel]: a message of the user's and everything
 * after it are deleted (for an edit, the last one, whose text goes back into the composer), and the
 * transcript is re-read when the runtime kept any of them. Launches on the view model's scope and
 * writes into its state; [toUiMessage] is the view model's own mapping of a transcript message, and failures go to [reportError].
 */
internal class ChatMessageEdit(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val toUiMessage: (OpenCodeMessage) -> ChatMessage?,
    private val reportError: (Throwable) -> Unit,
) {
    fun editLastUserMessage() {
        val currentBackend = backend ?: return
        val sessionId = uiState.value.sessionId ?: return
        if (uiState.value.isRunning || uiState.value.isReadOnly) return
        // While rewound, the last message on screen is not the last one stored; deleting "the last"
        // would delete a hidden one.
        if (uiState.value.rewoundFrom != null || uiState.value.isRewinding) return
        if ((currentBackend as? RuntimeTarget)?.capabilities?.editMessages != true) return
        val messages = uiState.value.messages
        val lastUserIndex = messages.indexOfLast { it.isUser }
        if (lastUserIndex < 0) return
        // Messages carried from another agent exist only on this client, not in this session.
        if (isCarriedMessageId(messages[lastUserIndex].id)) return
        val toRemove = messages.subList(lastUserIndex, messages.size).toList()
        val originalText = messages[lastUserIndex].text
        val idsToRemove = toRemove.map { it.id }.toSet()
        uiState.update {
            it.copy(
                messages = it.messages.filterNot { message -> message.id in idsToRemove },
                editDraft = originalText,
            )
        }
        scope.launch { deleteTranscriptTail(currentBackend, sessionId, toRemove) }
    }

    /**
     * Removes the user message [messageId] and everything after it from the open session: the
     * "delete from here" action, for a sent prompt that should never have been sent (a typo, the
     * wrong prompt, or one a provider refusal left poisoning the context).
     *
     * Deleting only the tapped message would strand the replies to it with nothing to answer, so the
     * tail from that message on goes together, exactly as [editLastUserMessage] removes its tail. The
     * same gates hold: the backend must delete server-side
     * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.editMessages]), the turn must be idle,
     * and a rewound chat is left alone, since what it shows is not what is stored.
     */
    fun deleteMessagesFrom(messageId: String) {
        val currentBackend = backend ?: return
        val state = uiState.value
        val sessionId = state.sessionId?.takeIf { canDeleteFrom(currentBackend, state) } ?: return
        val messages = state.messages
        val index = messages.indexOfFirst { it.id == messageId }
        if (index < 0 || !messages[index].isUser) return
        val toRemove = messages.subList(index, messages.size).toList()
        val idsToRemove = toRemove.map { it.id }.toSet()
        uiState.update { it.copy(messages = it.messages.filterNot { message -> message.id in idsToRemove }) }
        scope.launch { deleteTranscriptTail(currentBackend, sessionId, toRemove) }
    }

    /** Idle, writable, not rewound, and on a runtime that deletes messages server-side. */
    private fun canDeleteFrom(
        currentBackend: OpenCodeBackend,
        state: ChatUiState,
    ): Boolean =
        !state.isRunning && !state.isReadOnly && state.rewoundFrom == null && !state.isRewinding &&
            (currentBackend as? RuntimeTarget)?.capabilities?.editMessages == true

    /**
     * Deletes [toRemove] from the backend, newest first: if a later delete fails, the ones already
     * gone still leave a clean, shorter transcript instead of a surviving message stranded ahead of
     * a gap. A refused delete leaves the backend holding messages this screen already dropped, so
     * the transcript is re-read to show what the backend actually kept; if that read fails too,
     * the failure is reported rather than swallowed.
     */
    private suspend fun deleteTranscriptTail(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        toRemove: List<ChatMessage>,
    ) {
        var anyDeleteFailed = false
        toRemove.asReversed().forEach { message ->
            runCatching { currentBackend.deleteMessage(sessionId, message.id) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    anyDeleteFailed = true
                    reportError(error)
                }
                .onSuccess { deleted ->
                    // Real failures arrive as thrown HTTP errors, but a `false` body must not
                    // silently look like success either: it gets the same reconciling reload.
                    if (!deleted) anyDeleteFailed = true
                }
        }
        if (anyDeleteFailed) {
            runCatching { reloadMessages(currentBackend, sessionId) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    reportError(error)
                }
        }
    }

    /**
     * Re-fetches [sessionId]'s transcript from the backend and reconciles it into
     * [ChatUiState.messages], the same merge [ChatViewModel.openSession] does on its initial load. Used to bring
     * the on-screen transcript back in line with the backend after an optimistic change it turns out
     * the backend did not actually apply.
     *
     * Throws if the fetch itself fails; callers decide how to surface that.
     */
    private suspend fun reloadMessages(
        currentBackend: OpenCodeBackend,
        sessionId: String,
    ) {
        val messages = currentBackend.listMessages(sessionId)
        uiState.update {
            // The user may have opened another chat while the read was out.
            if (it.sessionId != sessionId) return@update it
            it.copy(messages = mergeReloadedMessages(messages.mapNotNull(toUiMessage), it.messages))
        }
    }
}
