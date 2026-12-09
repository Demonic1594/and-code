package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The state [ChatViewModel.openSession] shows while [sessionId]'s transcript loads.
 *
 * [switchingSession] is false when the chat already on screen is opened again: it keeps its rewind,
 * its restore, its run state and its context sheet. [alreadyRunning] is whether the opened chat already
 * has a run in flight as it opens: started elsewhere, or before the user left it.
 */
internal fun ChatUiState.openingChat(
    sessionId: String,
    title: String,
    parent: ParentSessionRef?,
    directory: String?,
    readOnly: Boolean,
    switchingSession: Boolean,
    alreadyRunning: Boolean,
): ChatUiState {
    val state = this
    return copy(
        sessionId = sessionId,
        sessionTitle = title,
        sessionUsage = if (state.sessionId == sessionId) state.sessionUsage else null,
        parentSession = parent,
        isReadOnly = readOnly,
        isLoadingHistory = true,
        messages = emptyList(),
        permissions = emptyList(),
        pendingQuestions = emptyList(),
        sessionDirectory = directory?.takeIf { dir -> dir.isNotBlank() },
        rewoundFrom = if (switchingSession) null else state.rewoundFrom,
        isRewinding = if (switchingSession) false else state.isRewinding,
        // A restore's Undo belongs to the chat it was made in; offered in another, it would
        // throw away whatever was done there since.
        fileRestore = if (switchingSession) null else state.fileRestore,
        isRestoringFiles = if (switchingSession) false else state.isRestoringFiles,
        isRunning = if (switchingSession) alreadyRunning else state.isRunning,
        isThinking = if (switchingSession) alreadyRunning else state.isThinking,
        // The opened chat's usage is unknown until its first refresh lands; keeping the
        // previous chat's number here let a >=90% reading fire summarizeSession on a
        // chat that never earned it.
        contextTokensUsed = 0L,
        contextWindow = 0L,
        // The window sheet describes the chat it was opened on.
        contextBreakdown = if (switchingSession) ContextBreakdownState.Hidden else state.contextBreakdown,
        dismissedTodoBarId = null,
        error = null,
    )
}

/** The state [ChatViewModel.newSession] shows: an empty chat with no session yet. */
internal fun ChatUiState.startingNewChat(): ChatUiState =
    copy(
        chatGeneration = chatGeneration + 1,
        draftSystemPrompt = null,
        sessionId = null,
        sessionTitle = "",
        sessionUsage = null,
        parentSession = null,
        isReadOnly = false,
        // A history load still in flight for the chat being left must not park the new
        // chat on its spinner: the stale guard drops that load's apply entirely.
        isLoadingHistory = false,
        messages = emptyList(),
        permissions = emptyList(),
        pendingQuestions = emptyList(),
        sessionDirectory = null,
        isRunning = false,
        isThinking = false,
        isListening = false,
        isSpeechProcessing = false,
        partialText = "",
        imagePreviews = emptyList(),
        contextTokensUsed = 0L,
        contextWindow = 0L,
        contextBreakdown = ContextBreakdownState.Hidden,
        dismissedTodoBarId = null,
        rewoundFrom = null,
        isRewinding = false,
        fileRestore = null,
        isRestoringFiles = false,
        error = null,
    )

/**
 * Loads an opened chat's transcript into [ChatViewModel]'s state. Launches on the view model's scope.
 *
 * The view model resets the chat ([openingChat]) and bumps its generation first; a load that comes
 * back after the user has moved on is dropped.
 */
internal class ChatHistory(
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val streamCache: ChatStreamCache,
    /** Runs once a load is on screen, while the chat it was loaded for is still the one open. */
    private val onLoaded: (sessionId: String) -> Unit,
) {
    /**
     * Reads [sessionId]'s transcript and shows it, selecting the model its last reply used.
     * [generation] is the chat's generation when it was opened.
     */
    fun load(
        backend: OpenCodeBackend,
        sessionId: String,
        generation: Long,
    ) {
        scope.launch {
            runCatching { backend.listMessages(sessionId) }
                .onSuccess { messages ->
                    if (uiState.value.sessionId != sessionId) return@onSuccess
                    val selectedModel =
                        messages.asReversed()
                            .firstNotNullOfOrNull { it.info.effectiveModel }
                    uiState.update { state ->
                        if (state.chatGeneration != generation) {
                            state
                        } else {
                            state.copy(
                                isLoadingHistory = false,
                                messages = mergeReloadedMessages(messages.mapNotNull(streamCache::toUiMessage), state.messages),
                                selectedProviderId = selectedModel?.providerId ?: state.selectedProviderId,
                                selectedModelId = selectedModel?.modelId ?: state.selectedModelId,
                            )
                        }
                    }
                    if (uiState.value.chatGeneration == generation) onLoaded(sessionId)
                }
                .onFailure { error ->
                    if (uiState.value.chatGeneration != generation) return@onFailure
                    uiState.update {
                        it.copy(isLoadingHistory = false, error = error.safeMessage("OpenCode operation failed"))
                    }
                }
        }
    }
}
