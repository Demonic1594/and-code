package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Bounds the initial transcript read in [ChatViewModel.openSession]. Without it a hung
 * `listMessages` (for example while the runtime is still starting) left the loading spinner up
 * forever; past this the load fails into the error state instead, where it can be retried (#652).
 * Long enough for a cold runtime start plus a large transcript on a slow link.
 */
internal const val HISTORY_LOAD_TIMEOUT_MS = 30_000L

/**
 * The state [ChatViewModel.openSession] shows while [sessionId]'s transcript loads.
 *
 * [switchingSession] is false when the chat already on screen is opened again: it keeps its rewind,
 * its restore, its run state and its context sheet. [alreadyRunning] is whether the opened chat already
 * has a run in flight as it opens: started elsewhere, or before the user left it.
 *
 * [effort] is the model and reasoning effort the chat saved for itself, brought back with the chat:
 * the composer stays active while the transcript loads, so even an immediate send belongs to the
 * chat that was opened and not to the one before it. Its complexity is what it was before [effort]
 * came; a pull request that moves these lines has DeepSource report it again.
 */
internal fun ChatUiState.openingChat( // skipcq: KT-R1006
    sessionId: String,
    title: String,
    parent: ParentSessionRef?,
    directory: String?,
    readOnly: Boolean,
    switchingSession: Boolean,
    alreadyRunning: Boolean,
    /** The chat's prompts sent but not recorded yet, back on screen until the transcript has them. */
    unrecordedBubbles: List<ChatMessage> = emptyList(),
    /** Put in the composer in place of what it holds, as a fork's context does. */
    initialDraft: String? = null,
    /** The conversation carried in from another agent before this chat began, shown ahead of it. */
    carried: List<ChatMessage> = emptyList(),
    /** The approvals this chat's runtime is already waiting on for it. */
    waitingPermissions: List<PermissionRequest> = emptyList(),
    /** When the opened chat's running turn started, if it was kept as the user left it. */
    runningStartedAt: Long? = null,
    effort: SessionEffort? = null,
): ChatUiState {
    val state = this
    return selectionOnOpening(effort).copy(
        sessionId = sessionId,
        sessionTitle = title,
        sessionUsage = if (state.sessionId == sessionId) state.sessionUsage else null,
        parentSession = parent,
        isReadOnly = readOnly,
        inlineSubagentCallId = null,
        // A retry notice is about the chat it was raised in.
        retry = if (switchingSession) null else state.retry,
        isLoadingHistory = true,
        historyLoadFailed = false,
        // The chat on screen opened again (from the drawer, say) keeps what it shows, its live reply
        // included: the transcript read below is merged into it rather than replacing it, since a
        // runtime's stored transcript can lag behind a reply still being written.
        messages =
            if (switchingSession) {
                carried + unrecordedBubbles
            } else {
                val shown = state.messages.mapTo(mutableSetOf()) { it.id }
                state.messages + unrecordedBubbles.filter { it.id !in shown }
            },
        editDraft = initialDraft ?: if (switchingSession) null else state.editDraft,
        editDraftJoinsInput = if (initialDraft != null || switchingSession) false else state.editDraftJoinsInput,
        permissions = waitingPermissions,
        pendingQuestions = emptyList(),
        sessionDirectory = directory?.takeIf { dir -> dir.isNotBlank() },
        rewoundFrom = if (switchingSession) null else state.rewoundFrom,
        isRewinding = if (switchingSession) false else state.isRewinding,
        // A restore's Undo belongs to the chat it was made in; offered in another, it would
        // throw away whatever was done there since.
        fileRestore = if (switchingSession) null else state.fileRestore,
        isRestoringFiles = if (switchingSession) false else state.isRestoringFiles,
        isRunning = if (switchingSession) alreadyRunning else state.isRunning,
        processingStartedAt = if (switchingSession) runningStartedAt else state.processingStartedAt,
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

/**
 * The selection the opened chat starts from: its own saved effort's, its level too where that is
 * Default; else the one on screen, except for a level that was the chat before's own choice, which
 * that chat takes with it. Without an effort, the level on screen was the one remembered for the
 * model, which is this chat's too.
 */
private fun ChatUiState.selectionOnOpening(effort: SessionEffort?): ChatUiState =
    copy(
        selectedProviderId = effort?.providerId ?: selectedProviderId,
        selectedModelId = effort?.modelId ?: selectedModelId,
        // The saved effort's level, Default included; else what was on screen, so long as that was
        // not the chat before's own choice.
        selectedVariant = if (effort != null) effort.variant else selectedVariant.takeUnless { this.effort != null },
        effort = effort,
    )

/** The state [ChatViewModel.newSession] shows: an empty chat with no session yet. */
internal fun ChatUiState.startingNewChat(): ChatUiState =
    copy(
        chatGeneration = chatGeneration + 1,
        draftSystemPrompt = null,
        // Words handed back to the composer of the chat being left are that chat's, not the new one's.
        editDraft = null,
        editDraftJoinsInput = false,
        sessionId = null,
        sessionTitle = "",
        sessionUsage = null,
        parentSession = null,
        isReadOnly = false,
        inlineSubagentCallId = null,
        // A history load still in flight for the chat being left must not park the new
        // chat on its spinner: the stale guard drops that load's apply entirely.
        isLoadingHistory = false,
        historyLoadFailed = false,
        messages = emptyList(),
        permissions = emptyList(),
        pendingQuestions = emptyList(),
        sessionDirectory = null,
        isRunning = false,
        processingStartedAt = null,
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
        // A new chat keeps the model on screen, but the effort saved belonged to the chat before,
        // and so did a level that was that chat's own and not the model's remembered one.
        effort = null,
        selectedVariant = if (effort == null) selectedVariant else null,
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
    /** The error shown when the read takes longer than [HISTORY_LOAD_TIMEOUT_MS]. */
    private val historyLoadTimeoutMessage: String =
        "Loading the chat history took too long. Check the connection and try again.",
    /** Runs once a load is on screen, while the chat it was loaded for is still the one open. */
    private val onLoaded: (sessionId: String) -> Unit,
    /** Prompts sent but not recorded yet, whose bubbles [openingChat] put back on screen. */
    private val undelivered: ChatUndeliveredPrompts? = null,
    /**
     * How often the chat's own selection was set to change (see `ModelSelection.revision`). A model
     * or effort picked after a transcript read began is newer than that transcript.
     */
    private val selectionRevision: () -> Long = { 0L },
) {
    /**
     * Reads [sessionId]'s transcript and shows it, selecting the model its last reply used, unless
     * the chat made a choice of its own since the read began or brought one back with it.
     * [generation] is the chat's generation when it was opened.
     */
    fun load(
        backend: OpenCodeBackend,
        sessionId: String,
        generation: Long,
    ) {
        val revision = selectionRevision()
        scope.launch {
            runCatching {
                val messages =
                    withTimeoutOrNull(HISTORY_LOAD_TIMEOUT_MS) { backend.listMessages(sessionId) }
                        ?: throw IllegalStateException(historyLoadTimeoutMessage)
                // Only the read is timed: a conversion that is slow is no hung runtime, is not cut
                // short, and a chat that huge should still open rather than be told to try again.
                streamCache.converted(messages)
            }
                .onSuccess { read ->
                    if (uiState.value.sessionId != sessionId) return@onSuccess
                    val messages = read.server
                    val selectedModel =
                        messages.asReversed()
                            .firstNotNullOfOrNull { it.info.effectiveModel }
                    // A choice made after the last turn may already be newer than the transcript.
                    val restore = revision == selectionRevision() && uiState.value.effort == null
                    val fromHistory = selectedModel?.takeIf { restore }
                    val reloaded = streamCache.shown(read)
                    // Restored bubbles of prompts recorded meanwhile are left out of the merge.
                    undelivered?.pruneRecordedIn(sessionId, reloaded)
                    val stillWaitingIds = undelivered?.bubbles(sessionId).orEmpty().mapTo(mutableSetOf()) { it.id }
                    // Replies streamed since the chat was opened, while this read was out: a reply the
                    // transcript has not caught up with stays, and one it has keeps the newer of each part.
                    val live = streamCache.streamedIds
                    uiState.update { state ->
                        if (state.chatGeneration != generation) {
                            state
                        } else {
                            // Those still waiting are known not to be in the transcript, so they are
                            // kept out of the merge, where they could be taken for an earlier message
                            // with the same text (or an earlier image), and go after it: they were
                            // sent last.
                            val (stillWaiting, restored) = state.messages.partition { it.id in stillWaitingIds }
                            val onScreen = restored.associateBy { it.id }
                            val merged =
                                mergeReloadedMessages(reloaded, restored, retainIds = live).map { message ->
                                    val streamed = onScreen[message.id]?.takeIf { message.id in live }
                                    if (streamed == null) {
                                        message
                                    } else {
                                        fresherReply(streamed, message, streamCache.partsBegunMidway(message.id))
                                    }
                                }
                            state.copy(
                                isLoadingHistory = false,
                                historyLoadFailed = false,
                                messages = merged + stillWaiting,
                                selectedProviderId = fromHistory?.providerId ?: state.selectedProviderId,
                                selectedModelId = fromHistory?.modelId ?: state.selectedModelId,
                                // The previous model's level does not carry over to the transcript's
                                // model; onLoaded's revalidation brings back the level remembered
                                // for it, once the catalogue confirms that model still offers it.
                                selectedVariant = if (fromHistory.switchesModel(state)) null else state.selectedVariant,
                            )
                        }
                    }
                    if (uiState.value.chatGeneration != generation) return@onSuccess
                    // A turn still running streams on from here: its next part extends what is shown.
                    streamCache.adoptTranscript(uiState.value.messages, uiState.value.isRunning, stillWaitingIds)
                    onLoaded(sessionId)
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    // A load that fails after the user switched chats must not clear the new
                    // chat's spinner or show the old chat's error there (#652).
                    if (uiState.value.chatGeneration != generation || uiState.value.sessionId != sessionId) return@onFailure
                    streamCache.transcriptUnavailable()
                    uiState.update {
                        it.copy(
                            isLoadingHistory = false,
                            historyLoadFailed = true,
                            error = error.safeMessage("OpenCode operation failed"),
                        )
                    }
                }
        }
    }
}

/** Whether a transcript's last model is a different model from the one the chat has selected. */
private fun OpenCodeModelReference?.switchesModel(state: ChatUiState): Boolean =
    this != null && (providerId != state.selectedProviderId || modelId != state.selectedModelId)
