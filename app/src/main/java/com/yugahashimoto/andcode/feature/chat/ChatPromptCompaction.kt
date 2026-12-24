package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PromptStoppedException
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Compacting a nearly full chat before the next prompt goes out, for [ChatViewModel]: when it
 * happens ([CompactionPolicy]), asking first, and a stop while it runs. Writes into the view model's
 * state; sending stays in the view model.
 *
 * Only for OpenCode, on this device or remote. Claude Code, Codex and Antigravity compact on their
 * own, so nothing is asked or done for them.
 */
internal class ChatPromptCompaction(
    private val backend: OpenCodeBackend?,
    private val uiState: MutableStateFlow<ChatUiState>,
    /** Read at each send, so a change in Settings applies to the next prompt. */
    private val policy: () -> CompactionPolicy,
    /** The selected model's listed window, for a runtime that does not report the chat's own. */
    private val modelContextLimit: () -> Long,
    private val saveDraft: (sessionId: String, text: String) -> Unit,
) {
    /**
     * Chats compacting before a prompt. The compaction's own idle must not end the turn, or drain the
     * queue over the prompt still waiting to go out, and a stop during it cancels that prompt too.
     */
    private val compacting = mutableSetOf<String>()
    private val stopped = mutableSetOf<String>()

    /** Whether [sessionId]'s idle ends a compaction rather than the turn: its prompt goes out next. */
    fun isCompacting(sessionId: String): Boolean = sessionId in compacting

    /** Whether a prompt is held back while the user decides; the queue waits for that decision. */
    val isAsking: Boolean
        get() = uiState.value.compactionQuestion != null

    fun onStop(sessionId: String) {
        if (sessionId in compacting) stopped += sessionId
    }

    /** Asks before [text] goes out when the user wants to be asked. True when it was held back. */
    fun ask(text: String): Boolean {
        val state = uiState.value
        val policy = policy()
        if (state.sessionId == null || policy.mode != CompactionMode.ASK || !isNearlyFull(policy)) return false
        uiState.update { it.copy(compactionQuestion = CompactionQuestion(text, state.chatGeneration)) }
        return true
    }

    /** Closes the question and returns its prompt, or null when there is none for the open chat. */
    fun takeQuestion(): CompactionQuestion? {
        val state = uiState.value
        val question = state.compactionQuestion ?: return null
        uiState.update { it.copy(compactionQuestion = null) }
        return question.takeIf { it.chatGeneration == state.chatGeneration }
    }

    /**
     * Drops the question when the screen is about to show something else, keeping the text as the
     * draft of the chat it was typed in: the composer was already cleared by the send. The attachments
     * never left the composer.
     */
    fun withdrawQuestion() {
        val question = takeQuestion() ?: return
        uiState.value.sessionId?.let { saveDraft(it, question.text) }
        // For reopening the same chat, where the stored draft is not read again.
        uiState.update { it.copy(editDraft = question.text, editDraftJoinsInput = true) }
    }

    /** Whether to compact before the prompt: the user's answer in [compactFirst], else the setting. */
    fun isDue(compactFirst: Boolean?): Boolean {
        if (compactFirst != null) return compactFirst
        val policy = policy()
        return policy.mode == CompactionMode.AUTOMATIC && isNearlyFull(policy)
    }

    /**
     * Compacts [sessionId]. False when the user stopped it: the stop was for the whole send, so the
     * prompt must not go out either. A compaction that failed lets the prompt go out as it is.
     */
    suspend fun compact(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        providerId: String?,
        modelId: String?,
    ): Boolean {
        compacting += sessionId
        return try {
            runCatching { currentBackend.summarizeSession(sessionId, providerId.orEmpty(), modelId.orEmpty()) }
                .onFailure { if (it is CancellationException) throw it }
            sessionId !in stopped
        } catch (_: PromptStoppedException) {
            // Stopped before it began, perhaps from a notification or the inbox, which do not call [onStop].
            false
        } finally {
            compacting -= sessionId
            stopped -= sessionId
        }
    }

    private fun isNearlyFull(policy: CompactionPolicy): Boolean {
        val agent = (backend as? RuntimeTarget)?.agent
        if (agent != null && agent != LocalAgent.OPEN_CODE) return false
        val state = uiState.value
        // The window the runtime reports is the one the chat runs in, which need not be the selected model's.
        val limit = state.contextWindow.takeIf { it > 0L } ?: modelContextLimit()
        return policy.isNearlyFull(state.contextTokensUsed, limit)
    }
}
