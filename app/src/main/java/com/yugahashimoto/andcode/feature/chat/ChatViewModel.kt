package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.core.api.ConnectionQualityMonitor
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.RunActivity
import com.yugahashimoto.andcode.core.api.sessionIdOrNull
import com.yugahashimoto.andcode.core.diagnostics.provesRunProgress
import com.yugahashimoto.andcode.core.pricing.PriceCatalog
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.data.repository.PullRequestStatusRepository
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import com.yugahashimoto.andcode.data.settings.ContinuityAttachment
import com.yugahashimoto.andcode.data.settings.ContinuityMessage
import com.yugahashimoto.andcode.data.settings.ContinuityRecord
import com.yugahashimoto.andcode.data.settings.Draft
import com.yugahashimoto.andcode.data.settings.DraftStore
import com.yugahashimoto.andcode.data.settings.SessionContinuityStore
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.feature.agentchat.AppApprovals
import com.yugahashimoto.andcode.feature.todooverlay.FloatingTodoChatSnapshot
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreeException
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreeMaker
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.PromptStoppedException
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.runtime.local.VideoAttachmentHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

private const val HEALTH_CHECK_ATTEMPTS = 15
private const val HEALTH_CHECK_DELAY_MS = 2000L

/** Data URLs longer than this are not copied into persisted continuation history. */
private const val MAX_CONTINUITY_URL_CHARS = 4096

class ChatViewModel(
    private val backend: OpenCodeBackend? = null,
    private val eventFlow: Flow<OpenCodeEvent>? = null,
    private val onPermissionResolved: (String) -> Unit = {},
    /**
     * Answers the approvals the app raises itself (an agent asking to reach another chat), which no
     * runtime knows about. Null leaves every approval to the backend, as in tests.
     */
    private val appApprovals: AppApprovals? = null,
    /** Reports a question that was answered or declined, so its notification can be cancelled. */
    private val onQuestionResolved: (String) -> Unit = {},
    private val onSessionCreated: () -> Unit = {},
    /**
     * Records [ChatUiState.draftSystemPrompt] against the session the first message just created.
     *
     * Injected rather than reached for directly so this stays backend-agnostic: only Claude Code
     * carries a system prompt, and only the app knows how to route it there.
     */
    private val onApplySystemPrompt: (sessionId: String, presetId: String?) -> Unit = { _, _ -> },
    /**
     * Reports whether this chat is working, so the drawer shows real state even when no stream
     * events arrive. Deriving it from events alone left every chat on the idle marker.
     */
    private val onRunStateChanged: (String, Boolean) -> Unit = { _, _ -> },
    private val onSessionAborted: (String) -> Unit = {},
    private val draftRepo: DraftStore? = null,
    /**
     * Starts the periodic connection probe. It runs an unbounded polling loop, which a virtual
     * test clock advances through forever, so it stays off unless the real app asks for it.
     */
    private val monitorConnectionQuality: Boolean = false,
    private val resolvedPermissionFlow: Flow<String>? = null,
    /** Questions answered from their notification, whose cards the chat drops. */
    private val resolvedQuestionFlow: Flow<String>? = null,
    /** Absent in tests and previews, where the pull request badges stay unresolved. */
    private val pullRequestStatuses: PullRequestStatusRepository? = null,
    /**
     * Starts the stall watchdog. Like [monitorConnectionQuality] it polls for as long as a turn
     * runs, so it stays off unless the real app asks for it; tests drive [checkForStall] directly.
     */
    private val monitorStalls: Boolean = false,
    /** The event stream's last failure, so a silent run can be blamed on a dead stream. */
    private val streamErrorFlow: Flow<String?>? = null,
    /** Wall clock, replaced in tests by the virtual one the watchdog is advanced against. */
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Where a transcript is converted for the screen. A chat reads its whole transcript when it
     * opens, at each poll of a running turn and at a turn's end, and converting it on the main
     * thread froze the app on a long chat until the system offered to close it. So the app passes
     * `Dispatchers.Default` (see [ChatStreamCache.readTranscript]). The default keeps the conversion
     * on the caller's dispatcher, which tests that drive the view model on a virtual clock need:
     * they do not wait for another thread.
     */
    private val transcriptDispatcher: CoroutineDispatcher? = null,
    /**
     * Where each chat keeps the reasoning effort it made its own, so that opening the chat again
     * brings it back; see [SessionEffortRepository]. Tests leave the default, which keeps it in memory.
     */
    private val effortStore: SessionEffortRepository = SessionEffortRepository(InMemorySharedPreferences()),
    /**
     * Suspends until the app is back in the foreground. Gates the connection probe and the stall
     * watchdog, both of which poll on a fixed interval for as long as a chat is open; without this
     * they keep doing so while the app is backgrounded, for a result the user cannot see. The
     * no-op default keeps every existing test - which drives these loops with a virtual clock that
     * would otherwise never return from a real wait - running unattended.
     */
    private val awaitForeground: suspend () -> Unit = {},
    /**
     * Publishes each chat state's latest todo entry for the floating todo overlay, and applies the
     * overlay's dismissals through [dismissTodoBar] so both surfaces share one dismissal. Off
     * unless the real app asks: the publish collector re-derives the timeline on every state
     * change, which tests driving the view model with a virtual clock do not need. Publishing
     * itself also waits for [floatingTodoOverlayEnabledFlow]: re-deriving the timeline per
     * streamed token is only worth paying for a user who turned the overlay on.
     *
     * [onFloatingTodoSnapshot] receives this view model's stable [floatingTodoKey] with each
     * snapshot, so one chat's state cannot overwrite another's card; [onFloatingTodoClear] drops
     * that key when this view model is cleared.
     */
    private val publishFloatingTodoOverlay: Boolean = false,
    private val onFloatingTodoSnapshot: (key: String, snapshot: FloatingTodoChatSnapshot) -> Unit = { _, _ -> },
    private val onFloatingTodoClear: (key: String) -> Unit = {},
    private val floatingTodoOverlayEnabledFlow: Flow<Boolean> = flowOf(false),
    /**
     * The floating overlay's most recent dismissal as entry id to a sequence number (null before
     * the first); see [dismissTodoBar]. A state flow, not a one-shot event, so a dismissal
     * reported while this view model is not collecting is still applied when it next runs, and
     * the sequence keeps a repeat dismissal of the same entry (after a chat reopen cleared
     * [ChatUiState.dismissedTodoBarId]) from being conflated away.
     */
    private val floatingTodoDismissals: Flow<Pair<String, Int>?> = emptyFlow(),
    /** Returns true on metered (cellular) networks so background probes back off. */
    private val isMeteredNetwork: () -> Boolean = { false },
    /**
     * Whether the app is on screen. Coming back re-reads the open chat: whatever the runtime did
     * while the app was away - and a local agent's stream never reconnects to say so - is shown
     * without the user having to open the chat again from the drawer.
     */
    private val foreground: Flow<Boolean>? = null,
    /**
     * Shown when a video attachment reaches the send path. Videos are converted to image
     * frames at attach time, so this only fires for stale or queued attachments that slipped
     * through. Injected the same way as WorkspaceViewModel.incompleteConnectionMessage so
     * the real app shows a localized string while tests keep the English default.
     */
    private val videoNotSupportedMessage: String =
        "Video files cannot be sent directly. Remove the video and attach images instead.",
    /**
     * Shown when the initial transcript read exceeds [HISTORY_LOAD_TIMEOUT_MS]. Injected the same
     * way as [videoNotSupportedMessage] so the app passes the localized string while tests keep the
     * English default.
     */
    private val historyLoadTimeoutMessage: String =
        "Loading the chat history took too long. Check the connection and try again.",
    /**
     * Template (one `%s`) telling the agent where a non-sendable attachment was copied inside the
     * workspace. Injected the same way as [videoNotSupportedMessage]; the app passes the string
     * resource (kept English-only, since it is a prompt fragment for the model) while tests keep
     * the same default.
     */
    private val workspaceAttachmentNoteTemplate: String = "[Attached file available in the workspace: %s]",
    /** Shown when the runtime took a rewind request but rewound nothing; localized by the app. */
    private val rewindNothingMessage: String = "There was nothing to rewind to at that message.",
    /**
     * Workspace snapshots before each user message, for runtimes without checkpoints of their own:
     * files can be put back to a message, and a turn's changes diffed outside a git repository.
     */
    private val turnSnapshots: TurnSnapshots? = null,
    /**
     * Makes the git worktree a new chat asked for (see [ChatUiState.worktreeAvailable]): with git on
     * a runtime on this device, or through a remote OpenCode server's worktree API. Null for
     * runtimes that can do neither, tests included.
     */
    private val worktrees: ChatWorktreeMaker? = null,
    /** Shown when the new chat's worktree could not be made, with git's reason; localized by the app. */
    private val worktreeFailedMessage: (String) -> String = { reason -> "Could not create the chat's worktree: $reason" },
    /** Shown when putting the files back failed; localized by the app. */
    private val restoreFailedMessage: String = "The files could not be put back.",
    /** Shown when a restore was refused because an ignored file is in the way, named when known; localized by the app. */
    private val restoreRefusedMessage: (String?) -> String = { path -> "Nothing was changed: ${path ?: "an ignored file"} is in the way." },
    /**
     * Shown when compacting failed and the runtime gave no reason; localized by the app. Read when
     * shown, as are the three below, not when this view model is built: a language change recreates
     * the screen but keeps the view model (see AppLanguage.stringResolver).
     */
    private val compactFailedMessage: () -> String = { "Could not compact the conversation" },
    /** When to compact a nearly full chat before the next prompt; read at each send. */
    private val compactionPolicy: () -> CompactionPolicy = { CompactionPolicy() },
    /** Shown when the runtime refused an answer to a permission card; localized by the app. */
    private val permissionNotAppliedMessage: () -> String = { "OpenCode could not apply that permission response" },
    /** Shown on a question card submitted without an answer to every question; localized by the app. */
    private val questionAnswerRequiredMessage: () -> String = { "Answer required" },
    /** Shown on a question card whose answer or decline the runtime refused; localized by the app. */
    private val questionFailedMessage: () -> String = { "OpenCode question failed" },
    /**
     * Title of a Claude subagent view whose run names no description or type. Injected like
     * [videoNotSupportedMessage] so the app shows the localized string.
     */
    private val subagentDefaultTitle: String = "Subagent",
    /** Persists the Codex fast-mode choice (null = follow the model default). */
    private val onCodexFastModeChanged: (Boolean?) -> Unit = {},
    /** The user's saved Codex fast-mode choice, read when the ViewModel starts. */
    private val initialCodexFastMode: Boolean? = null,
    /** Persists the Claude Code ultracode choice. */
    private val onClaudeUltracodeChanged: (Boolean) -> Unit = {},
    /** The user's saved Claude Code ultracode choice, read when the ViewModel starts. */
    private val initialClaudeUltracode: Boolean = false,
    /** Persists the thinking level picked for a model (null = back to that model's default). */
    private val onThinkingLevelChanged: (providerId: String, modelId: String, level: String?) -> Unit = { _, _, _ -> },
    /** The user's saved thinking level per model (`provider/model` -> level), read when the ViewModel starts. */
    private val initialThinkingLevels: Map<String, String> = emptyMap(),
    /**
     * The current price catalog, for the ⋮ usage row's "≈ at list prices" line on turns the
     * runtime priced at nothing. Absent in tests; the app passes the repository's live value.
     */
    private val priceCatalog: () -> PriceCatalog? = { null },
    /** The user's saved send behavior ("interrupt" or "queue"), read when the ViewModel starts. */
    private val initialSendBehavior: String = "interrupt",
    /**
     * The active runtime's model catalogue, or null when it cannot be tied to this chat's runtime.
     * Read at the moment a transcript is restored because a model that a newer runtime no longer
     * offers would otherwise be sent on the next prompt and fail with `ProviderModelNotFoundError`.
     */
    private val runtimeCatalogue: () -> RuntimeModelCatalogue? = { null },
    /**
     * Whether a session already has a run in flight, learned from the app's activity store.
     *
     * Opening such a chat used to leave [ChatUiState.isRunning] false, so a send there was treated
     * as idle and went straight to the runtime. Antigravity cannot interrupt a one-shot turn (it
     * kills the process), so that send silently discarded the run the user was watching.
     */
    private val isSessionRunning: (String) -> Boolean = { false },
    private val shouldAutoAccept: () -> Boolean = { false },
    private val pendingPermissions: (String) -> List<PermissionRequest> = { emptyList() },
    /** Prior conversation carried here by an in-session agent switch. */
    private val continuation: ChatContinuation? = null,
    /** Keeps the pre-switch transcript attached to the session created on the new agent. */
    private val continuityStore: SessionContinuityStore? = null,
) : ViewModel() {
    /**
     * Messages from before the agent switch, kept ahead of everything the new backend returns.
     * Ids are namespaced so they can never collide with ids minted by the new runtime.
     */
    private val continuationMessages: List<ChatMessage> =
        continuation?.messages.orEmpty().map { message ->
            message.copy(id = carriedMessageId(message.id), isStreaming = false)
        }
    private var transcriptPrefix: List<ChatMessage> = continuationMessages
    private var continuationSourceLabel: String = continuation?.sourceLabel.orEmpty()
    private var continuationTitle: String? =
        continuation?.title?.takeIf { it.isNotBlank() && continuationMessages.isNotEmpty() }

    /** Handoff block waiting to be prefixed to the first prompt sent on the new agent. */
    private var pendingHandoffContext: String? =
        continuation
            ?.takeIf { it.messages.isNotEmpty() }
            ?.let { buildHandoffContext(continuationMessages, sourceLabel = it.sourceLabel) }

    /**
     * Incremented when [continueFrom] gives this view model a different carried conversation: a
     * send already under way for the chat it replaced checks it and stops.
     */
    private var continuationEpoch: Long = 0L

    /** Prompt and command jobs launched for the current chat, cancelled when [continueFrom] replaces it. */
    private val activeTurnJobs = mutableSetOf<Job>()

    private val _uiState =
        MutableStateFlow(
            ChatUiState(
                backendName = backend?.displayName.orEmpty(),
                sessionTitle = continuationTitle.orEmpty(),
                messages = continuationMessages,
                selectedWorkspacePath = continuation?.directory,
                contextBreakdownAvailable = (backend as? RuntimeTarget)?.capabilities?.contextBreakdown == true,
                compactAvailable = (backend as? RuntimeTarget)?.capabilities?.compact == true,
                sideQuestionsAvailable = (backend as? RuntimeTarget)?.capabilities?.sideQuestions == true,
            ),
        )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private val _sendBehavior = MutableStateFlow(initialSendBehavior)
    val sendBehavior: StateFlow<String> = _sendBehavior.asStateFlow()

    private val _workspaceTitleSource = MutableStateFlow("title")
    val workspaceTitleSource: StateFlow<String> = _workspaceTitleSource.asStateFlow()

    private val pullRequestBadges = PullRequestBadges(viewModelScope, _uiState, pullRequestStatuses)

    private val voice = ChatVoice(_uiState)

    private val systemPrompt = SystemPromptDraft(_uiState, onApplySystemPrompt)

    private val contextUsage = ContextUsage(backend, viewModelScope, _uiState, priceCatalog, compactFailedMessage)

    private val sideQuestions = ChatSideQuestions(backend, viewModelScope, _uiState)

    private val transientRecovery = ChatTransientRecovery(backend, viewModelScope, _uiState, ::restoreConnection)

    private val restorePoints =
        RestorePoints(viewModelScope, _uiState, turnSnapshots, restoreFailedMessage, restoreRefusedMessage) { heldPrompts.drainHeld() }

    private val undelivered = ChatUndeliveredPrompts(_uiState, isOfflinePlaceholder = restorePoints::isOfflinePlaceholder)

    /** Guards against a double tap on Fork creating two sessions while the first is in flight. */
    private var isForking = false

    /**
     * The last session failure that is not transient (a local runtime restart that interrupted a
     * turn, say), which a reconnect must leave on screen: it is about the session, not the link.
     */
    private var stickySessionError: String? = null

    private val rewind =
        ChatRewind(
            backend = backend,
            scope = viewModelScope,
            uiState = _uiState,
            rewindNothingMessage = rewindNothingMessage,
            reportError = { reportError(it) },
            onSettled = { heldPrompts.drainHeld() },
        )

    /**
     * What the transcript does not record about a chat's running turn: when the local queue sent its
     * prompt, and which prompts were steered into it. Kept while the user is in another chat, so the
     * processing row times the turn from its start when they come back.
     */
    private data class RunningChat(
        val startedAt: Long?,
        val steeredIds: Set<String>,
    )

    private val runningChats = mutableMapOf<String, RunningChat>()

    private val streamCache =
        ChatStreamCache(
            _uiState,
            isDiscarded = rewind::isDiscarded,
            isSteered = { sessionId, messageId -> messageId in runningChats[sessionId]?.steeredIds.orEmpty() },
            now = now,
            transcriptDispatcher = transcriptDispatcher,
        )

    private val messageEdit =
        ChatMessageEdit(backend, viewModelScope, _uiState, streamCache, reportError = { reportError(it) })

    private val previews = ChatPreviews(backend, viewModelScope, _uiState, turnSnapshots, restorePoints)

    private val permissions: ChatPermissions =
        ChatPermissions(
            backend,
            viewModelScope,
            _uiState,
            onPermissionResolved,
            permissionNotAppliedMessage,
            appApprovals,
            shouldAutoAccept,
            onProgress = { runWatch.recordProgress() },
        )

    private val questions: ChatQuestions =
        ChatQuestions(
            backend,
            viewModelScope,
            _uiState,
            onQuestionResolved,
            questionAnswerRequiredMessage,
            questionFailedMessage,
            onProgress = { runWatch.recordProgress() },
        )

    private val modelSelection =
        ModelSelection(
            uiState = _uiState,
            onCodexFastModeChanged = onCodexFastModeChanged,
            initialCodexFastMode = initialCodexFastMode,
            onClaudeUltracodeChanged = onClaudeUltracodeChanged,
            initialClaudeUltracode = initialClaudeUltracode,
            onThinkingLevelChanged = onThinkingLevelChanged,
            initialThinkingLevels = initialThinkingLevels,
            offeredThinkingLevels = { providerId, modelId ->
                runtimeCatalogue()
                    ?.providers
                    ?.all
                    ?.firstOrNull { it.id == providerId }
                    ?.models
                    ?.get(modelId)
                    ?.variants
                    ?.keys
            },
            hooks =
                SelectionHooks(
                    isCodex = { (backend as? RuntimeTarget)?.agent == LocalAgent.CODEX },
                    hasCatalogue = { runtimeCatalogue() != null },
                    forgetEffort = { clearSessionEffort(it) },
                    pickEffort = { sessionId, effort -> saveEffort(sessionId, effort) },
                    revalidate = { revalidateModelSelection() },
                ),
        )

    private val subagentView =
        ChatSubagentView(
            backend = backend,
            scope = viewModelScope,
            uiState = _uiState,
            defaultTitle = subagentDefaultTitle,
            openSession = ::openSession,
            settleIdle = { turnEnd.settleIdle(it) },
            rememberRunningChat = ::rememberRunningChat,
            runningStartedAt = { runningChats[it]?.startedAt },
        )

    private val turnEnd =
        ChatTurnEnd(
            backend = backend,
            scope = viewModelScope,
            uiState = _uiState,
            streamCache = streamCache,
            now = now,
            refreshContextUsage = { contextUsage.refresh(it) },
            onSettled = {
                onSessionCreated()
                refreshSettledTitle()
                heldPrompts.drain()
            },
            unrecordedPromptIds = undelivered::pendingIds,
        )

    private val promptCompaction =
        ChatPromptCompaction(
            backend = backend,
            uiState = _uiState,
            policy = compactionPolicy,
            modelContextLimit = { modelSelection.contextLimit },
            saveDraft = { sessionId, text -> saveDraft(sessionId, text) },
        )

    // Typed explicitly: the restore points' callback drains it and its restoreInFlight reads them, a
    // cycle the compiler cannot infer the types through.
    private val heldPrompts: ChatHeldPrompts =
        ChatHeldPrompts(
            scope = viewModelScope,
            uiState = _uiState,
            sendBehavior = _sendBehavior,
            restoreInFlight = { restorePoints.inFlight },
            // With its own attachments: the composer, where the user may be writing the next message,
            // is left alone.
            send = { prompt, sendNow -> send(prompt.text, fromComposer = prompt.fromComposer, sendNow = sendNow, held = prompt) },
        )

    /** Arguments of the most recent [openSession], so a failed history load can be retried as-is. */
    private var lastOpenedSessionId: String? = null
    private var lastOpenedTitle: String = ""
    private var lastOpenedParent: ParentSessionRef? = null
    private var lastOpenedDirectory: String? = null
    private var lastOpenedReadOnly: Boolean = false

    private val history =
        ChatHistory(
            scope = viewModelScope,
            uiState = _uiState,
            streamCache = streamCache,
            historyLoadTimeoutMessage = historyLoadTimeoutMessage,
            selectionRevision = { modelSelection.revision },
            onLoaded = { sessionId ->
                // A transcript can name a model its provider no longer offers.
                revalidateModelSelection()
                contextUsage.refresh(sessionId)
                // A turn that ended while another chat was on screen never reached this
                // chat's idle handler, so its held prompts go out now that it is reopened:
                // after the load selected this chat's own model from its transcript, so
                // a held prompt does not go out under the model of the chat just left.
                if (_uiState.value.isConnected && !_uiState.value.isRunning) heldPrompts.drainHeld()
            },
            undelivered = undelivered,
        )

    private var eventJob: Job? = null

    /** Whether the backend streams text as deltas; until it does, whole-part growth feeds the token speed. */
    private var streamsDeltas = false
    private val partGrowth = StreamedPartGrowth()

    /** A runtime that sends no deltas sends each text part whole as it grows: that growth is its stream. */
    private fun recordPartGrowth(
        event: OpenCodeEvent.MessagePartUpdated,
        partId: String,
    ) {
        if (streamsDeltas || event.settled) return
        val part = event.part
        if (part.type != "text" && part.type != "reasoning") return
        val grown = partGrowth.grown(partId, part.text ?: return)
        if (grown.isNotEmpty()) connectionMonitor.recordStreamText(grown)
    }

    private val connectionMonitor =
        ConnectionQualityMonitor(
            scope = viewModelScope,
            awaitForeground = awaitForeground,
            isMeteredNetwork = isMeteredNetwork,
        )

    private val runWatch: ChatRunWatch =
        ChatRunWatch(
            backend = backend,
            scope = viewModelScope,
            uiState = _uiState,
            streamCache = streamCache,
            turnEnd = turnEnd,
            now = now,
            isInlineSubagent = { subagentView.isInline },
            refreshPendingQuestions = { questions.refreshPendingQuestions(it) },
            unrecordedPromptIds = undelivered::pendingIds,
        )

    private val sentTurn =
        ChatSentTurn(
            uiState = _uiState,
            streamCache = streamCache,
            turnEnd = turnEnd,
            runWatch = runWatch,
            refreshContextUsage = { contextUsage.refresh(it) },
            drainHeldPrompts = { heldPrompts.drain() },
            onSessionAborted = onSessionAborted,
            onSessionCreated = onSessionCreated,
            reportError = { reportError(it) },
            unrecordedPromptIds = undelivered::pendingIds,
        )

    /** Subagent sessions and their parents, for [handleEvent]'s stall clock. */
    private val lineage = SessionLineage()

    /** This view model's key in the floating todo overlay's registry. */
    private val floatingTodoKey: String = UUID.randomUUID().toString()

    init {
        (backend as? CodexTarget)?.let(contextUsage::trackCodexUsage)
        if (publishFloatingTodoOverlay) {
            // The overlay lives outside this chat screen, so the chats dismissal and the overlay's
            // share one via this flow: a dismissal from either surface lands in
            // [ChatUiState.dismissedTodoBarId] and re-publishes, hiding the other surface too.
            viewModelScope.launch {
                floatingTodoDismissals.collect { dismissal -> dismissal?.first?.let(::dismissTodoBar) }
            }
            viewModelScope.launch {
                floatingTodoOverlayEnabledFlow.collectLatest { enabled ->
                    if (!enabled) return@collectLatest
                    uiState
                        .map { state ->
                            val latest = latestTodoEntry(state.messages)
                            FloatingTodoChatSnapshot(
                                sessionId = state.sessionId,
                                runtimeId = backend?.id,
                                entryId = latest?.id,
                                todos = latest?.todos.orEmpty(),
                                dismissedTodoBarId = state.dismissedTodoBarId,
                                isRunning = state.isRunning,
                            )
                        }.distinctUntilChanged()
                        .conflate()
                        .collect { snapshot -> onFloatingTodoSnapshot(floatingTodoKey, snapshot) }
                }
            }
        }
        pullRequestStatuses?.let(pullRequestBadges::track)
        streamErrorFlow?.let { flow ->
            viewModelScope.launch { flow.collect { runWatch.streamError = it } }
        }
        // A permission answered from the notification (or the activity screen) never comes back
        // as an event, so without this the chat keeps showing a card for a settled request.
        resolvedPermissionFlow?.let(permissions::followResolvedElsewhere)
        // Nor does a question answered from its notification.
        resolvedQuestionFlow?.let(questions::followResolvedElsewhere)
        if (backend != null) {
            // The project's own saved prompts follow the folder the chat works in. They are read
            // only once the backend answers, so opening a chat never starts a runtime just for them.
            viewModelScope.launch {
                uiState
                    .map { (it.sessionDirectory ?: it.selectedWorkspacePath) to it.isConnected }
                    .distinctUntilChanged()
                    .collectLatest { (directory, connected) ->
                        if (directory == null) {
                            _uiState.update { it.copy(repoPrompts = emptyList()) }
                        } else if (connected) {
                            loadRepoPrompts(backend, directory)
                        }
                    }
            }
            // The open chat's held prompts, for the queue above the composer: the queue itself is shared by
            // every chat this view model has shown.
            heldPrompts.followOpenChat { (backend as? RuntimeTarget)?.capabilities?.forcesQueue != true }
            viewModelScope.launch {
                // Only real transitions are reported, so merely opening an idle chat is not
                // mistaken for a run that just ended.
                var runningSession: String? = null
                uiState
                    .map { it.sessionId to it.isRunning }
                    .distinctUntilChanged()
                    .collect { (sessionId, running) ->
                        if (sessionId == null) return@collect
                        // Only a run of the chat that is still on screen can be tracked here, so
                        // moving to another chat hands the old one to the runtime's own stream
                        // rather than reporting it finished. Reporting it finished on navigation
                        // cleared the drawer spinner for a turn that was still in flight, and a
                        // runtime that emits no busy status (Antigravity) never put it back until
                        // the next streamed token - so the drawer showed the chat as idle mid-run.
                        // The activity store still settles the session on the runtime's idle (or
                        // its watchdog if that never arrives).
                        runningSession?.let { previous ->
                            if (previous == sessionId && !running) {
                                onRunStateChanged(previous, false)
                                runningSession = null
                            } else if (previous != sessionId) {
                                runningSession = null
                            }
                        }
                        if (running && runningSession != sessionId) {
                            runningSession = sessionId
                            onRunStateChanged(sessionId, true)
                        }
                    }
            }
            eventJob =
                viewModelScope.launch {
                    (eventFlow ?: backend.events())
                        .catch { error -> reportError(error) }
                        .collect(::handleEvent)
                }
            viewModelScope.launch {
                var lastError: String? = null
                repeat(HEALTH_CHECK_ATTEMPTS) {
                    runCatching { backend.health() }
                        .onSuccess { health ->
                            _uiState.update {
                                it.copy(
                                    isConnected = health.healthy,
                                    backendName = "${backend.displayName} · ${health.version}",
                                    error = null,
                                )
                            }
                            refreshSlashCatalog()
                            return@launch
                        }
                        .onFailure { error -> lastError = error.safeMessage() }
                    delay(HEALTH_CHECK_DELAY_MS)
                }
                reportError(lastError)
            }
            foreground?.let { visible ->
                viewModelScope.launch {
                    visible.distinctUntilChanged().drop(1).collect(runWatch::onVisibilityChanged)
                }
            }
            // Wired up only where the app's visibility is known: the loop waits on it, and screens or
            // tests that do not pass it keep the transcript reads they already expect.
            if (foreground != null) {
                viewModelScope.launch {
                    uiState
                        .map { it.isRunning }
                        .distinctUntilChanged()
                        .collectLatest { running ->
                            if (!running) return@collectLatest
                            while (true) {
                                awaitForeground()
                                delay(CATCH_UP_CHECK_MS)
                                runWatch.maybeCatchUp()
                            }
                        }
                }
            }
            if (monitorConnectionQuality) {
                connectionMonitor.startMonitoring { backend.health() }
                viewModelScope.launch {
                    connectionMonitor.quality.collect { quality ->
                        _uiState.update { it.copy(connectionQuality = quality) }
                    }
                }
            }
            viewModelScope.launch {
                uiState
                    .map { it.isRunning }
                    .distinctUntilChanged()
                    .collectLatest { running ->
                        if (!running) {
                            // Whatever the run was doing, it is not doing it any more. A question
                            // hidden during it no longer holds the turn up either.
                            if (!subagentView.isInline) questions.forgetDismissals()
                            _uiState.update { it.copy(stall = null, retry = null, runActivity = null, processingStartedAt = null) }
                            // Most replies stream for under the rate window; without this flush
                            // their chunks sat unpublished until some LATER turn's first delta.
                            connectionMonitor.flushStreamRate()
                            return@collectLatest
                        }
                        runWatch.recordProgress()
                        if (!monitorStalls) return@collectLatest
                        while (true) {
                            awaitForeground()
                            delay(STALL_CHECK_INTERVAL_MS)
                            runWatch.watchForStall()
                        }
                    }
            }
        }
    }

    /**
     * Refetches any pull request state that has gone stale. The chat screen calls this on a timer
     * while it is on screen, so a badge follows a pull request that is merged or closed elsewhere.
     */
    fun refreshPullRequests() = pullRequestBadges.refresh()

    /**
     * Hides one pull request's badges above the composer. Nothing server-side tracks this — the
     * badge is a view over the transcript, and the transcript keeps its link — so this is purely a
     * local "stop showing me this": the ref is dropped from the composer here and stays dismissed
     * for as long as this chat is open. The drawer still shows the chat's pull request, because it
     * tracks the transcript independently of this dismissal.
     */
    fun dismissPullRequest(key: String) = pullRequestBadges.dismiss(key)

    /**
     * Loads the backend's slash commands and skills so the composer's `/` popup can offer them.
     */
    fun refreshSlashCatalog() {
        val currentBackend = backend ?: return
        refreshRepoPrompts()
        viewModelScope.launch {
            runCatching { currentBackend.commands() }
                .onSuccess { commands ->
                    if (backend == currentBackend) {
                        _uiState.update { it.copy(slashCommands = commands) }
                    }
                }
            runCatching { currentBackend.skills() }
                .onSuccess { skills ->
                    if (backend == currentBackend) {
                        _uiState.update { it.copy(slashSkills = skills) }
                    }
                }
        }
    }

    private var repoPromptsRefresh: Job? = null

    /**
     * Reads the open project's saved prompts again, for when a file was just added there (the
     * settings screen's copy to the project) or the slash catalog is refreshed.
     */
    fun refreshRepoPrompts() {
        val currentBackend = backend ?: return
        val directory = _uiState.value.let { it.sessionDirectory ?: it.selectedWorkspacePath } ?: return
        repoPromptsRefresh?.cancel()
        repoPromptsRefresh = viewModelScope.launch { loadRepoPrompts(currentBackend, directory) }
    }

    private suspend fun loadRepoPrompts(
        currentBackend: OpenCodeBackend,
        directory: String,
    ) {
        val prompts = ChatRepoPrompts.load(currentBackend, directory)
        // The chat may have moved to another folder while the files were read.
        _uiState.update { state ->
            if ((state.sessionDirectory ?: state.selectedWorkspacePath) == directory) state.copy(repoPrompts = prompts) else state
        }
    }

    fun selectWorkspace(path: String?) {
        if (_uiState.value.sessionId != null) return
        _uiState.update { it.copy(selectedWorkspacePath = path) }
        checkWorktreeAvailable()
    }

    /** The new chat's choice of its own worktree; see [ChatUiState.worktreeEnabled]. */
    fun setWorktreeEnabled(enabled: Boolean) {
        _uiState.update { it.copy(worktreeEnabled = enabled) }
    }

    private var worktreeCheck: Job? = null

    /**
     * Asks git whether the project a new chat would start in can have worktrees, so the switch only
     * shows where it can work. The answer is dropped if the chat or project changed meanwhile.
     */
    private fun checkWorktreeAvailable() {
        worktreeCheck?.cancel()
        val project = _uiState.value.selectedWorkspacePath
        val maker = worktrees
        if (maker == null || project.isNullOrBlank() || _uiState.value.sessionId != null) {
            worktreeCheckedProject = null
            _uiState.update { it.copy(worktreeAvailable = false) }
            return
        }
        // Another project's answer is not this one's: a send before the check returns must not try
        // a worktree in a folder that is no repository.
        if (project != worktreeCheckedProject) _uiState.update { it.copy(worktreeAvailable = false) }
        worktreeCheckedProject = project
        worktreeCheck =
            viewModelScope.launch {
                val available = maker.isRepository(project)
                _uiState.update {
                    if (it.sessionId == null && it.selectedWorkspacePath == project) {
                        it.copy(worktreeAvailable = available, worktreeOnServer = maker.onServer)
                    } else {
                        it
                    }
                }
            }
    }

    /** The project [checkWorktreeAvailable] last asked about. */
    private var worktreeCheckedProject: String? = null

    /** The worktree made for a chat whose first message then failed, kept for that chat's next try. */
    private var draftWorktree: DraftWorktree? = null

    private class DraftWorktree(val chatGeneration: Long, val project: String, val path: String)

    /**
     * The folder the chat being created starts in: the selected project, or a new worktree of it
     * when the user asked for one. A worktree made for a first message that then failed is reused on
     * the next try instead of leaving one behind per attempt. [hint] names it.
     */
    private suspend fun newChatDirectory(
        hint: String,
        chatGeneration: Long,
    ): String? {
        val state = _uiState.value
        val project = state.selectedWorkspacePath
        val maker = worktrees
        val wanted = state.worktreeAvailable && state.worktreeEnabled
        if (maker == null || project.isNullOrBlank() || !wanted) return project
        draftWorktree
            ?.takeIf { it.chatGeneration == chatGeneration && it.project == project }
            ?.let { return it.path }
        val slug = ChatWorktreePaths.slug(hint, ChatWorktreePaths.randomSuffix())
        val worktree =
            maker.create(project, slug).getOrElse { error ->
                throw ChatWorktreeException(worktreeFailedMessage(error.message.orEmpty().ifBlank { error.javaClass.simpleName }))
            }
        draftWorktree = DraftWorktree(chatGeneration, project, worktree.path)
        return worktree.path
    }

    fun selectConfiguration(
        providerId: String?,
        modelId: String?,
        agentId: String?,
        contextLimit: Long = 0L,
        fastServiceTier: String? = null,
        fastByDefault: Boolean = false,
        fastDescription: String? = null,
        ultracodeAvailable: Boolean = false,
        fromPreferences: Boolean = false,
    ) = modelSelection.selectConfiguration(
        providerId,
        modelId,
        agentId,
        contextLimit,
        fastServiceTier,
        fastByDefault,
        fastDescription,
        ultracodeAvailable,
        fromPreferences,
    )

    /** Sets the Claude Code ultracode choice and persists it. It takes effect from the next message. */
    fun setUltracode(enabled: Boolean) = modelSelection.setUltracode(enabled)

    /**
     * Sets the Codex fast-mode choice and persists it. Passing null returns to the model's default.
     */
    fun setFastMode(enabled: Boolean?) = modelSelection.setFastMode(enabled)

    fun setSendBehavior(behavior: String) {
        _sendBehavior.value = behavior
    }

    fun setWorkspaceTitleSource(source: String) {
        _workspaceTitleSource.value = source
    }

    /**
     * Keeps unsent composer text for [sessionId]. Blank text clears the entry instead, so emptying
     * the field never leaves an empty draft behind to be "restored" later.
     */
    fun saveDraft(
        sessionId: String,
        text: String,
        model: String? = null,
        agent: String? = null,
    ) {
        if (text.isBlank()) {
            draftRepo?.clear(sessionId)
        } else {
            draftRepo?.save(sessionId, Draft(text, emptyList(), model, agent))
        }
    }

    fun loadDraft(sessionId: String): Draft? = draftRepo?.load(sessionId)

    fun clearDraft(sessionId: String) {
        draftRepo?.clear(sessionId)
    }

    /**
     * Selects the thinking level for the next prompt, as this chat's own effort, and remembers it for
     * the selected model. [providerId] and [modelId] name the model when the chat has none of its
     * own yet, as before a preference has been applied; the chat takes them as its selection.
     */
    fun selectVariant(
        variant: String?,
        providerId: String? = null,
        modelId: String? = null,
    ) = modelSelection.selectThinkingLevel(variant, providerId, modelId)

    private fun saveEffort(
        sessionId: String,
        effort: SessionEffort,
    ) {
        backend?.let { effortStore.save(it.id, sessionId, effort) }
    }

    private fun clearSessionEffort(sessionId: String) {
        backend?.let { effortStore.clear(it.id, sessionId) }
    }

    fun addAttachment(attachment: PromptAttachment) {
        _uiState.update { it.copy(attachments = it.attachments + attachment) }
    }

    fun addImageAttachment(
        attachment: PromptAttachment,
        preview: Bitmap,
    ) {
        _uiState.update {
            it.copy(
                attachments = it.attachments + attachment,
                imagePreviews = it.imagePreviews + preview,
            )
        }
    }

    /**
     * Drops the attachment at [index], along with its preview thumbnail when it has one.
     *
     * The preview bitmap is dropped, never recycled: the same instance is still referenced by the
     * composer row Compose is drawing this frame (and, once sent, by the optimistic message in the
     * transcript and by any queued prompt), so recycling it here crashed the next draw pass with
     * "Canvas: trying to use a recycled bitmap". Since API 26 the pixels live on the native heap
     * and are freed with the bitmap by the GC, so letting the last reference go is enough.
     */
    fun removeAttachment(index: Int) {
        _uiState.update { state ->
            val previewIndex = previewIndexForAttachment(state.attachments, index)
            state.copy(
                attachments = state.attachments.filterIndexed { i, _ -> i != index },
                imagePreviews =
                    previewIndex?.let { removed -> state.imagePreviews.filterIndexed { i, _ -> i != removed } }
                        ?: state.imagePreviews,
            )
        }
    }

    /**
     * Shows a chat's new name in the header when that chat is the one open. Renames come from outside
     * (the drawer or the ⋮ menu, through the chat lifecycle), and an on-device runtime sends no event
     * for them, so the header would otherwise keep the old name until the chat is reopened.
     */
    fun showRenamedTitle(
        sessionId: String,
        title: String,
    ) {
        _uiState.update { state -> if (state.sessionId == sessionId) state.copy(sessionTitle = title) else state }
    }

    /**
     * @param parent the session this one was spawned from when the caller already knows it
     * (subagent drill-in). When null the parent is resolved from the backend so a subagent session
     * opened from anywhere else still offers a way back to the main agent.
     */
    fun openSession(
        sessionId: String,
        title: String = "",
        parent: ParentSessionRef? = null,
        directory: String? = null,
        readOnly: Boolean = false,
        /** Put in the composer once the chat is open, as a fork's context carried over. */
        initialDraft: String? = null,
    ) {
        val currentBackend = backend ?: return
        // A blank id is not a session: loading it would ask the runtime for `session//message` and
        // render its parameter error in place of the transcript. Open an empty chat instead.
        if (sessionId.isBlank()) {
            newSession()
            return
        }
        leaveChat()
        // The model and effort this chat made its own, restored with it: the composer stays active
        // while the transcript loads, so even an immediate send belongs to the chat that was opened.
        val saved = effortStore.load(currentBackend.id, sessionId)
        lastOpenedSessionId = sessionId
        lastOpenedTitle = title
        lastOpenedParent = parent
        lastOpenedDirectory = directory
        lastOpenedReadOnly = readOnly
        continuationTitle = null
        val record = continuityStore?.load(currentBackend.id, sessionId)
        transcriptPrefix = record?.messages.orEmpty().mapNotNull(::fromContinuityMessage)
        continuationSourceLabel = record?.sourceLabel.orEmpty()
        pendingHandoffContext =
            record
                ?.takeIf { !it.delivered && transcriptPrefix.isNotEmpty() }
                ?.let { buildHandoffContext(transcriptPrefix, sourceLabel = it.sourceLabel) }
        // Switching away from whatever chat was previously loaded here must drop its running
        // state too — otherwise the composer opens the new chat already stuck on the stop button
        // because the old chat happened to be mid-turn when the user navigated away.
        val switchingSession = _uiState.value.sessionId != sessionId
        // Opening a chat whose run is still in flight (started before this client opened it) must
        // not look idle: a send there would reach the runtime as an interrupt, which on Antigravity
        // kills the one-shot process instead of cancelling anything.
        val alreadyRunning = switchingSession && isSessionRunning(sessionId)
        if (switchingSession) turnEnd.forgetInterrupts()
        // A side question belongs to the chat it was asked in.
        if (switchingSession) sideQuestions.dismiss()
        heldPrompts.dropNewChatPrompts()
        // The composer is moving to another chat, so a preset chosen for the one it is leaving -
        // which never got a session to record it on - stops applying here.
        _uiState.update { it.copy(chatGeneration = it.chatGeneration + 1, draftSystemPrompt = null) }
        // The same chat opened again keeps the parts it is streaming, so its reply is not wiped and
        // the transcript read below merges into it.
        if (switchingSession) streamCache.forgetChat()
        turnEnd.forgetLastSettle()
        subagentView.forgetInline()
        // Opening the chat is an explicit act of attention, so questions the user hid earlier are
        // offered again rather than staying suppressed by a stale dismissal.
        questions.forgetDismissals()
        pullRequestBadges.forgetDismissals()
        _uiState.update {
            it.openingChat(
                sessionId,
                title,
                parent,
                directory,
                readOnly,
                switchingSession,
                alreadyRunning,
                // Prompts sent here but not recorded yet would otherwise read as swallowed.
                unrecordedBubbles = undelivered.bubbles(sessionId),
                initialDraft = initialDraft,
                carried = transcriptPrefix,
                waitingPermissions = pendingPermissions(sessionId),
                runningStartedAt = runningChats[sessionId]?.startedAt,
                effort = saved,
            )
        }
        // A chat that brought its own model back has what follows from it applied anew; one that did
        // not may show the level remembered for its model, now that the chat before's own is gone.
        if (saved != null) revalidateModelSelection() else modelSelection.restoreThinkingLevel()
        if (alreadyRunning) runWatch.recordProgress()
        refreshBackendName()
        if (parent == null) subagentView.resolveParentSession(sessionId)
        rewind.refreshRewind(sessionId)
        questions.refreshPendingQuestions(sessionId)
        // Captured after the generation bump above: the history fetch below is async, and a
        // quick switch to another chat must not land THIS chat's transcript under THAT one's
        // title (the merge drops the other chat's unmatched bubbles).
        val generation = _uiState.value.chatGeneration
        history.load(currentBackend, sessionId, generation)
    }

    /**
     * Reads the runtime's version again for the header. It was read once as the chat started, and
     * this view model outlives an update of the runtime (OpenCode 1.19.6 to 2.5.1 in Settings), which
     * left the header naming the old version.
     */
    private fun refreshBackendName() {
        val current = backend ?: return
        viewModelScope.launch {
            val health = runCatching { current.health() }.getOrNull() ?: return@launch
            if (backend !== current || health.version.isBlank()) return@launch
            _uiState.update { it.copy(backendName = "${current.displayName} · ${health.version}") }
        }
    }

    /**
     * The inline parts of a prompt for [providerId]/[modelId]. A file that model's catalogue entry
     * says it cannot take (a PDF on a text+image model, issue #644) is left out when it has a
     * workspace copy, because the server would reject the whole turn for that one part; the prompt's
     * path note points the agent at the copy. The guest path itself is never sent.
     */
    private fun requestAttachments(
        attachments: List<PromptAttachment>,
        providerId: String?,
        modelId: String?,
    ): List<PromptAttachment> {
        val model = catalogueModel(providerId, modelId)
        return attachments
            .filterNot { it.hasWorkspaceCopy() && model.refuses(it.mime) }
            .map { it.copy(workspacePath = null) }
    }

    /** [modelId]'s entry in this runtime's catalogue, or null when it is not known. */
    private fun catalogueModel(
        providerId: String?,
        modelId: String?,
    ): OpenCodeModel? {
        if (modelId == null) return null
        return runtimeCatalogue()
            ?.takeIf { catalogue -> catalogue.runtimeId == backend?.id }
            ?.providers
            ?.all
            ?.firstOrNull { it.id == providerId }
            ?.models
            ?.get(modelId)
    }

    /** Re-runs the most recent [openSession] as-is, for the retry offer after a failed history load. */
    fun retryHistoryLoad() {
        val sessionId = lastOpenedSessionId ?: return
        openSession(
            sessionId = sessionId,
            title = lastOpenedTitle,
            parent = lastOpenedParent,
            directory = lastOpenedDirectory,
            readOnly = lastOpenedReadOnly,
        )
    }

    /**
     * Looks at the chat's selection again. A history load can restore a model before its catalogue
     * arrives, and a catalogue change can drop a model, or a model's level, that the chat still
     * holds; so this runs after a load and from the UI whenever the catalogue or the selection
     * changes. Only a catalogue that belongs to this runtime and is not refreshing proves a model
     * gone. It is also what the level remembered for the chat's model needs to come back: either
     * can be what finally confirms the model still offers it.
     */
    fun revalidateModelSelection() {
        refreshRestoredModel()
        validateCatalogueSelection()
    }

    /**
     * Brings back what follows from the chat's own selection. A transcript can restore a different
     * model before its catalogue arrives: until then nothing of the previous model's fast tier or
     * context limit is borrowed for it.
     */
    private fun refreshRestoredModel() {
        modelSelection.refreshRestoredModel(::applyCatalogueModel)
    }

    /** The selection as given, with what the catalogue says of that model, and nothing of it where the catalogue cannot say. */
    private fun applyCatalogueModel(
        providerId: String?,
        modelId: String?,
    ) {
        val model = catalogueModel(providerId, modelId)
        modelSelection.applyConfiguration(
            providerId,
            modelId,
            _uiState.value.selectedAgentId,
            contextLimit = model?.limit?.context ?: 0L,
            fastServiceTier = model?.codexFastServiceTier,
            fastByDefault = model?.codexFastByDefault == true,
            fastDescription = model?.codexFastDescription,
            ultracodeAvailable = model?.claudeUltracode == true,
        )
    }

    private fun validateCatalogueSelection() {
        val state = _uiState.value
        val catalogue = runtimeCatalogue() ?: return
        // The effort saved for the chat goes back to the model's default when the model no longer
        // offers its level; a catalogue from another runtime, or one still loading, proves nothing.
        val validated = state.effort?.validated(backend?.id, catalogue)
        if (validated != null && validated != state.effort) {
            _uiState.update {
                it.copy(
                    effort = validated,
                    selectedVariant =
                        if (validated.matches(
                                it.selectedProviderId,
                                it.selectedModelId,
                            )
                        ) {
                            validated.variant
                        } else {
                            it.selectedVariant
                        },
                )
            }
            if (!state.isReadOnly) state.sessionId?.let { saveEffort(it, validated) }
        }
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection(state.selectedProviderId, state.selectedModelId),
                runtimeId = backend?.id,
                agent = (backend as? RuntimeTarget)?.agent,
                catalogue = catalogue,
            ) ?: return
        modelSelection.noteSelectionReplaced()
        if (!state.isReadOnly) state.sessionId?.let(::clearSessionEffort)
        // A fallback belongs to this chat. Keep the global preference unchanged.
        applyCatalogueModel(corrected.providerId, corrected.modelId)
    }

    /** Opens a subagent session started by the open chat, remembering the session to return to. */
    fun openSubagentSession(
        sessionId: String,
        title: String = "",
        directory: String? = null,
        readOnly: Boolean = false,
    ) = subagentView.openSubagentSession(sessionId, title, directory, readOnly)

    /**
     * Opens any [SubagentMeta] card in the shared read-only subagent view: external Codex threads
     * load via [openSubagentSession], while Claude `Task`/`Agent` runs project their grouped parts
     * inline and stay live while the parent turn streams.
     */
    fun openSubagent(meta: SubagentMeta) = subagentView.openSubagent(meta)

    /**
     * Opens a Claude Code subagent's grouped conversation in the shared read-only chat view,
     * showing [SubagentSessionBanner] to return to the parent chat and updating live as child
     * events arrive on the parent session stream.
     */
    fun openInlineSubagent(meta: SubagentMeta.ClaudeRun) {
        promptCompaction.withdrawQuestion()
        subagentView.openInlineSubagent(meta)
    }

    /** Returns from a subagent session to the session that spawned it. */
    fun openParentSession() = subagentView.openParentSession()

    /**
     * Picks a system-prompt preset for this chat.
     *
     * Recorded on the session when there is one, and held as [ChatUiState.draftSystemPrompt] until
     * the first message creates one when there is not.
     */
    fun selectSystemPrompt(presetId: String?) = systemPrompt.selectSystemPrompt(presetId)

    fun newSession() {
        leaveChat()
        // A fresh chat has no failed load to retry: forget the last open so a later generic
        // error cannot resurrect its retry button or reopen the session that failed (#652).
        lastOpenedSessionId = null
        lastOpenedTitle = ""
        lastOpenedParent = null
        lastOpenedDirectory = null
        lastOpenedReadOnly = false
        heldPrompts.dropNewChatPrompts()
        streamCache.forgetChat(awaitTranscript = false)
        subagentView.forgetInline()
        questions.forgetDismissals()
        pullRequestBadges.forgetDismissals()
        turnEnd.forgetInterrupts()
        sideQuestions.dismiss()
        turnEnd.forgetLastSettle()
        forgetContinuation()
        _uiState.update { it.startingNewChat() }
        // The chat just left may have put its own transcript model in place of the user's pick.
        modelSelection.applyPreferred()
        checkWorktreeAvailable()
    }

    // A createSession call may outlive its draft: the view can move to another chat before the
    // session of the one the prompt was typed in exists. Each turn keeps its own reference to the
    // draft's effort, so even several creations finishing out of order cannot read a later chat's.
    private class DraftEffort {
        var onLeave: SessionEffort? = null
    }

    private var draftEffort = DraftEffort()

    /** What [rememberRunningChat] keeps, and the effort of the chat being left for the session it may still get. */
    private fun leaveChat() {
        promptCompaction.withdrawQuestion()
        rememberRunningChat()
        draftEffort.onLeave = _uiState.value.effort
        draftEffort = DraftEffort()
    }

    /**
     * Keeps the open chat's run clock and steered prompts before the view moves to another chat (or
     * an inline subagent), and drops those of chats no longer running.
     */
    private fun rememberRunningChat() {
        val state = _uiState.value
        runningChats.keys.removeAll { it != state.sessionId && !isSessionRunning(it) }
        val sessionId = state.sessionId ?: return
        if (state.inlineSubagentCallId != null) return
        if (!state.isRunning) {
            runningChats.remove(sessionId)
            return
        }
        if (state.isLoadingHistory) return
        val ids = state.messages.filter { it.steered }.mapTo(mutableSetOf()) { it.id }
        runningChats[sessionId] = RunningChat(state.processingStartedAt, ids)
    }

    /**
     * How long [sessionId]'s running turn has shown nothing new, for the processing row. Null when
     * the chat is not the one open, nothing runs, or the turn waits on the user (a card, or a
     * question they hid) rather than being quiet. Reads the clock only: probes nothing.
     */
    internal fun quietDurationMs(sessionId: String?): Long? {
        val state = _uiState.value
        if (sessionId == null || sessionId != state.sessionId || !state.isRunning) return null
        if (state.permissions.isNotEmpty() || state.pendingQuestions.isNotEmpty()) return null
        if (questions.hasDismissals) return null
        return runWatch.quietForMs()
    }

    /** A new or reopened chat carries nothing from another agent unless its own record says so. */
    private fun forgetContinuation() {
        transcriptPrefix = emptyList()
        continuationSourceLabel = ""
        continuationTitle = null
        pendingHandoffContext = null
    }

    /**
     * Replaces this runtime's chat with a conversation carried over from another agent: the
     * transcript stays on screen and the next prompt carries it as context.
     *
     * Used instead of creating another keyed view model per switch, so each runtime keeps one
     * instance with one event subscription and a long session of switching back and forth does
     * not accumulate abandoned view models.
     */
    fun continueFrom(continuation: ChatContinuation) {
        leaveChat()
        // Work started for the chat this replaces must not resume later and take this one's
        // carried context or state.
        continuationEpoch++
        cancelActiveTurns()
        val seedMessages =
            continuation.messages.map { message ->
                message.copy(id = carriedMessageId(message.id), isStreaming = false)
            }
        transcriptPrefix = seedMessages
        continuationSourceLabel = continuation.sourceLabel
        continuationTitle = continuation.title.takeIf { it.isNotBlank() && seedMessages.isNotEmpty() }
        pendingHandoffContext =
            continuation
                .takeIf { it.messages.isNotEmpty() }
                ?.let { buildHandoffContext(seedMessages, sourceLabel = it.sourceLabel) }
        lastOpenedSessionId = null
        lastOpenedTitle = ""
        lastOpenedParent = null
        lastOpenedDirectory = null
        lastOpenedReadOnly = false
        heldPrompts.dropNewChatPrompts()
        streamCache.forgetChat(awaitTranscript = false)
        subagentView.forgetInline()
        questions.forgetDismissals()
        pullRequestBadges.forgetDismissals()
        turnEnd.forgetInterrupts()
        sideQuestions.dismiss()
        turnEnd.forgetLastSettle()
        isForking = false
        stickySessionError = null
        _uiState.update {
            it.startingNewChat().copy(
                sessionTitle = continuationTitle.orEmpty(),
                messages = seedMessages,
                selectedWorkspacePath = continuation.directory,
                attachments = emptyList(),
                editDraft = null,
            )
        }
        // As for a new chat: the user's pick, not the model of the chat this replaces.
        modelSelection.applyPreferred()
        checkWorktreeAvailable()
    }

    /** Tracks a prompt or command job so [continueFrom] can cancel work for the replaced chat. */
    private fun launchTurn(block: suspend CoroutineScope.() -> Unit) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { block() }
        synchronized(activeTurnJobs) { activeTurnJobs += job }
        job.invokeOnCompletion {
            synchronized(activeTurnJobs) { activeTurnJobs.remove(job) }
        }
        job.start()
    }

    private fun cancelActiveTurns() {
        val jobs =
            synchronized(activeTurnJobs) {
                activeTurnJobs.toList().also { activeTurnJobs.clear() }
            }
        jobs.forEach { it.cancel() }
    }

    private fun takePendingHandoffContext(): String? {
        val context = pendingHandoffContext ?: return null
        pendingHandoffContext = null
        return context
    }

    private fun restorePendingHandoffContext(context: String?) {
        if (context != null && pendingHandoffContext == null) pendingHandoffContext = context
    }

    /**
     * Keeps the transcript from before an agent switch attached to the session just created on the
     * new runtime, so reopening it from the drawer does not show only the post-switch half.
     */
    private fun saveContinuationPrefix(
        sessionId: String,
        prefix: List<ChatMessage>,
        sourceLabel: String,
    ) {
        val store = continuityStore ?: return
        val runtimeId = backend?.id ?: return
        val stored = prefix.mapNotNull(::toContinuityMessage)
        if (stored.isEmpty()) return
        store.save(runtimeId, sessionId, ContinuityRecord(messages = stored, sourceLabel = sourceLabel, delivered = false))
    }

    /** Records that the first prompt carrying the pre-switch context reached the new backend. */
    private fun markContinuationDelivered(sessionId: String) {
        val store = continuityStore ?: return
        val runtimeId = backend?.id ?: return
        val record = store.load(runtimeId, sessionId) ?: return
        if (!record.delivered) store.save(runtimeId, sessionId, record.copy(delivered = true))
    }

    /**
     * Creates the session a prompt or command is about to use. Null when the chat this send belongs
     * to has since been replaced by [continueFrom]; a session made meanwhile is deleted again.
     */
    private suspend fun createTurnSession(
        currentBackend: OpenCodeBackend,
        title: String?,
        directory: String?,
        expectedContinuationEpoch: Long,
    ): OpenCodeSession? {
        if (continuationEpoch != expectedContinuationEpoch) return null
        val session = currentBackend.createSession(title = title, directory = directory)
        if (continuationEpoch != expectedContinuationEpoch) {
            runCatching { currentBackend.deleteSession(session.id) }
            return null
        }
        return session
    }

    /** Ties a carried conversation to the session just created for it on this runtime. */
    private fun adoptContinuation(
        sessionId: String,
        prefix: List<ChatMessage>,
        sourceLabel: String,
        draftGeneration: Long,
    ) {
        saveContinuationPrefix(sessionId, prefix, sourceLabel)
        if (_uiState.value.chatGeneration == draftGeneration) continuationTitle = null
    }

    private fun toContinuityMessage(message: ChatMessage): ContinuityMessage? {
        val attachments =
            message.attachments.map { attachment ->
                ContinuityAttachment(
                    filename = attachment.filename,
                    mime = attachment.mime,
                    // A pasted image as a data URL is too large to keep in the preferences.
                    url = attachment.url.takeUnless { it.startsWith("data:") && it.length > MAX_CONTINUITY_URL_CHARS }.orEmpty(),
                )
            }
        if (message.text.isBlank() && attachments.isEmpty()) return null
        return ContinuityMessage(
            id = message.id,
            isUser = message.isUser,
            text = message.text,
            timestamp = message.timestamp,
            completedAt = message.completedAt,
            attachments = attachments,
        )
    }

    private fun fromContinuityMessage(stored: ContinuityMessage): ChatMessage? {
        val attachments = stored.attachments.map { PromptAttachment(it.filename, it.mime, it.url) }
        if (stored.text.isBlank() && attachments.isEmpty()) return null
        return ChatMessage(
            id = stored.id,
            isUser = stored.isUser,
            parts =
                stored.text.takeIf { it.isNotBlank() }?.let {
                    listOf(ChatPart.Text(id = "${stored.id}:text", text = it))
                }.orEmpty(),
            attachments = attachments,
            timestamp = stored.timestamp,
            completedAt = stored.completedAt,
            isStreaming = false,
        )
    }

    /** How many of the user's messages went out before the one being sent: its turn number. */
    private fun sentTurns(): Int = restorePoints.sentTurns(rewind.keepRewind(_uiState.value))

    /** Project files for the `@` mention being typed in the composer. */
    val fileMentions =
        FileMentionSearch(viewModelScope) { query ->
            val directory = restorePoints.snapshotDirectory()
            val currentBackend = backend
            if (directory == null || currentBackend == null) {
                emptyList()
            } else {
                currentBackend.findFiles(
                    directory = directory,
                    query = query,
                    includeDirectories = false,
                    type = "file",
                    limit = FileMentionSearch.LIMIT,
                )
            }
        }

    /** Whether the files can be put back to how they were before [messageId], a message of the user's. */
    fun canRestoreFiles(messageId: String): Boolean = restorePoints.canRestoreFiles(messageId)

    /**
     * Puts the workspace's files back to how they were before [messageId], from the snapshot taken
     * when it was sent. The messages stay: only files change. [undoFileRestore] takes it back.
     */
    fun restoreFilesTo(messageId: String) = restorePoints.restoreFilesTo(messageId)

    /** Takes the last [restoreFilesTo] back: the files return to how they were just before it. */
    fun undoFileRestore() = restorePoints.undoFileRestore()

    /**
     * Sends [promptMessageId], the prompt behind the latest reply, again: to the model and agent it
     * went to, with its own attachments, leaving the composer alone. The earlier reply stays. With
     * [restoreFilesFirst], the files are first put back to how they were before that prompt, which
     * drops the reply's changes once the retry goes out, and nothing is sent if they could not be.
     */
    fun retryReply(
        promptMessageId: String,
        restoreFilesFirst: Boolean,
    ) {
        val state = _uiState.value
        if (state.isRunning || state.isRewinding || restorePoints.inFlight) return
        val prompt = state.messages.firstOrNull { it.id == promptMessageId && it.isUser } ?: return
        val retry =
            QueuedPrompt(
                text = prompt.text,
                // A file copied into the workspace is already a note in the text, not an attachment.
                attachments = prompt.attachments.filter { it.workspacePath.isNullOrBlank() },
                imagePreviews = prompt.imagePreviews,
                sessionId = state.sessionId,
                chatGeneration = state.chatGeneration,
                fromComposer = false,
                model = prompt.model,
                agent = prompt.agent,
            )
        // A command goes back through the command path, as it went the first time; it carries no
        // attachments, and the runtime runs it with the command's own settings either way.
        val command = _uiState.value.matchSlashCommand(prompt.text).takeIf { prompt.attachments.isEmpty() }
        val sendRetry = {
            if (command != null) {
                sendSlashCommand(command.first, command.second, usesComposer = false)
            } else {
                send(retry.text, fromComposer = false, held = retry)
            }
        }
        when {
            !restoreFilesFirst -> sendRetry()
            restorePoints.canRestoreFiles(promptMessageId) -> restorePoints.restoreFilesTo(promptMessageId, onRestored = sendRetry)
        }
    }

    fun dismissFileRestore() = restorePoints.dismissFileRestore()

    /**
     * Rewinds the chat to just before [messageId], a message of the user's: the runtime restores
     * the files the chat changed from then on, and the message and every later one are hidden. Its
     * text goes back into the composer, ready to send again as it was or changed.
     *
     * Nothing is lost yet: [undoRewind] brings it all back until the next message is sent, which is
     * when the runtime drops the rewound messages for good. See
     * [com.yugahashimoto.andcode.runtime.RuntimeCapabilities.checkpoints] for which runtimes can.
     */
    fun rewindTo(messageId: String) {
        // Messages carried from another agent exist only on this client, not in this session.
        if (isCarriedMessageId(messageId)) return
        rewind.rewindTo(messageId)
    }

    /** Takes a rewind back: the files return to how the chat left them, and so do the messages. */
    fun undoRewind() = rewind.undoRewind()

    /**
     * Forks the active session into a new chat that ends with [messageId], and opens it.
     *
     * Backends with [com.yugahashimoto.andcode.runtime.RuntimeCapabilities.forkSessions] (OpenCode)
     * perform a native server-side fork. Other agents (Claude Code, Codex, Antigravity) create a new
     * session in the same workspace and pre-fill the composer with the transcript up to [messageId],
     * so the user can carry on from there. Only from an idle, writable session, so the user cannot
     * fork mid-turn or out of a read-only subagent view. [labels] word the new chat's title and that
     * draft in the language the app shows.
     */
    fun forkSessionAt(
        messageId: String,
        labels: ForkPromptLabels = ForkPromptLabels.English,
    ) {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        if (_uiState.value.isRunning || _uiState.value.isReadOnly || isForking) return
        if (isCarriedMessageId(messageId)) return
        val nativeFork = (currentBackend as? RuntimeTarget)?.capabilities?.forkSessions == true
        val snapshotMessages = _uiState.value.messages
        val generation = _uiState.value.chatGeneration
        val currentTitle = _uiState.value.sessionTitle
        val currentDirectory = _uiState.value.sessionDirectory ?: _uiState.value.selectedWorkspacePath
        isForking = true
        viewModelScope.launch {
            try {
                runCatching {
                    if (nativeFork) {
                        currentBackend.forkSession(sessionId, forkBoundaryAfter(snapshotMessages, messageId)) to null
                    } else {
                        val contextPrompt = buildForkContextPrompt(snapshotMessages, messageId.takeIf { it.isNotBlank() }, labels)
                        val created =
                            currentBackend.createSession(title = formatForkedTitle(currentTitle, labels), directory = currentDirectory)
                        created to contextPrompt.takeIf(String::isNotBlank)
                    }
                }.onSuccess { (forked, draft) ->
                    onSessionCreated()
                    // The user may have opened another chat while the fork was in flight; the new
                    // chat still appears in the list, but it must not replace what they are reading.
                    if (_uiState.value.chatGeneration != generation) return@onSuccess
                    openSession(
                        sessionId = forked.id,
                        title = forked.title.orEmpty(),
                        directory = forked.directory,
                        initialDraft = draft,
                    )
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    reportError(error)
                }
            } finally {
                isForking = false
            }
        }
    }

    /**
     * Notes a sent prompt the transcript may not show yet, before any reload under way can erase
     * its bubble: one sent into a running turn may wait in the runtime's inbox until that turn ends
     * (see [ChatUndeliveredPrompts]), and Codex can still return the previous transcript while its
     * turn/start is pending. Other sends are recorded straight away and need no help.
     */
    private fun trackOutgoingPrompt(
        sessionId: String?,
        bubbleId: String,
        target: RuntimeTarget?,
        interrupting: Boolean,
    ) {
        if (sessionId != null && (interrupting || target?.agent == LocalAgent.CODEX)) {
            undelivered.track(sessionId, bubbleId)
        }
    }

    /**
     * Fetches and shows the diff for a tapped [ChatPart.Patch] card, or the "diff unavailable"
     * state straight away when the backend cannot produce one at all
     * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.diffCapable]) — a backend that cannot
     * produce a diff skips the round trip entirely rather than being called when it is already known
     * to have nothing to return.
     *
     * A git-capable backend can still come back empty for a workspace that turns out not to be a
     * git repository (see [ClaudeCodeTarget.sessionDiff]'s own git fallback); that is treated the
     * same as [RuntimeCapabilities.diffCapable] being false, since [ChatPart.Patch.files] is only
     * ever non-empty when the event stream already reported real changes, so an empty diff response
     * in that situation is itself the "can't diff here" signal rather than "nothing changed".
     */
    fun openPatchDiff(patch: ChatPart.Patch) = previews.openPatchDiff(patch)

    /**
     * Opens [artifact] in the preview: reads the file - from the chat's workspace when it lies in
     * it, else from its own folder - and shows it as what it is: a page, a drawing, a document, a
     * picture. See [collectArtifacts] and [artifactReadPair].
     */
    fun openArtifact(artifact: Artifact.File) = previews.openArtifact(artifact)

    fun dismissArtifact() = previews.dismissArtifact()

    fun dismissPatchDiff() = previews.dismissPatchDiff()

    /** Asks the agent how this chat's context window is split, for the sheet the context meter opens. */
    fun showContextBreakdown() = contextUsage.showBreakdown()

    fun hideContextBreakdown() = contextUsage.hideBreakdown()

    /** Closes the side question's sheet, and stops an answer still coming; see [ChatSideQuestions]. */
    fun dismissSideQuestion() = sideQuestions.dismiss()

    /**
     * Has the agent compact the open chat now, from the context window sheet. Not while a turn runs:
     * the compaction is a turn of its own, which the agent would refuse to start beside another. The
     * sheet closes; the chat then shows the compaction running, and the meter refreshes when it ends.
     */
    fun compactContext() = contextUsage.compact()

    /**
     * Removes the last user message from the open session — and anything the runtime already
     * replied with since — so its text can be corrected and resent: the "edit & resend" affordance
     * other chat UIs offer for undoing what you just sent (see issue #269).
     *
     * Only available while the backend can actually delete a message server-side
     * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.editMessages]) and the turn is idle —
     * OpenCode itself refuses to delete out of a busy session, and a chat mid-turn has nothing
     * settled yet to edit. The removed messages are dropped from [ChatUiState.messages]
     * optimistically so the edit feels instant; a delete call that fails is surfaced through
     * [ChatUiState.error], and the transcript is immediately reloaded from the backend so any
     * message it refused to delete reappears instead of staying gone on screen. If that reload
     * itself fails, the failure is also surfaced through [ChatUiState.error] rather than left
     * silent — there is nothing left to reconcile the optimistic deletion against.
     *
     * The original text comes back through [ChatUiState.editDraft] rather than a return value, so it
     * reaches the composer the same one-shot way [ChatUiState.partialText] carries dictation in —
     * see [consumeEditDraft].
     */
    fun editLastUserMessage() = messageEdit.editLastUserMessage()

    /** Deletes the user message [messageId] and everything after it; see [ChatMessageEdit.deleteMessagesFrom]. */
    fun deleteMessagesFrom(messageId: String) {
        if (isCarriedMessageId(messageId)) return
        messageEdit.deleteMessagesFrom(messageId)
    }

    /** Clears [ChatUiState.editDraft] once the composer has copied it into its own input state. */
    fun consumeEditDraft() {
        _uiState.update { it.copy(editDraft = null, editDraftJoinsInput = false) }
    }

    /**
     * The runtime names a chat while its first turn runs, after the read right after sending, and some
     * never announce it (OpenCode on this device); so the title is read again now the turn is over.
     */
    private fun refreshSettledTitle() {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        viewModelScope.launch { sentTurn.refreshTitleAfterSend(currentBackend, sessionId) }
    }

    fun sendMessage(text: String) = send(text, fromComposer = true)

    /** Sends the prompt [ChatUiState.compactionQuestion] held back, compacting first when [compact] is true. */
    fun answerCompactionQuestion(compact: Boolean) {
        val question = promptCompaction.takeQuestion() ?: return
        send(question.text, fromComposer = true, compactFirst = compact)
    }

    /** Puts the held prompt back in the composer, unsent. Attachments never left it. */
    fun dismissCompactionQuestion() {
        val question = promptCompaction.takeQuestion() ?: return
        returnToComposer(question.text)
        heldPrompts.drain()
    }

    private fun returnToComposer(text: String) {
        if (text.isNotBlank()) _uiState.update { it.copy(editDraft = text, editDraftJoinsInput = true) }
    }

    /**
     * A prompt stopped before it went out (while its chat was compacted or its history loaded) comes
     * back to the composer as if it had not been sent: the stop was for the whole send. In another
     * chat by now, its text is kept as the draft of the chat it was for.
     */
    private fun returnStoppedPrompt(
        sessionId: String,
        bubble: ChatMessage,
        text: String,
        held: QueuedPrompt?,
        runGenerationAtSend: Long,
    ) {
        undelivered.forget(bubble.id)
        if (_uiState.value.sessionId != sessionId) {
            saveDraft(sessionId, text)
            return
        }
        returnToComposer(text)
        // Stopped by the prompt sent after it: that one's turn is running, or waiting to.
        val replaced = !sentTurn.isLatest(runGenerationAtSend)
        _uiState.update {
            it.copy(
                messages = it.messages.filterNot { message -> message.id == bubble.id },
                isRunning = replaced && it.isRunning,
                isThinking = replaced && it.isThinking,
                // Its own attachments are still in the composer; a held prompt's never were.
                attachments = it.attachments + held?.attachments.orEmpty(),
                imagePreviews = it.imagePreviews + held?.imagePreviews.orEmpty(),
            )
        }
    }

    /**
     * Sends review comments from the diff review screen. Unlike [sendMessage] it leaves the
     * composer alone - an attachment or draft waiting there is not part of the review and must not
     * go out with it - and it queues behind a running turn rather than interrupting it: the
     * comments are about the turn's result, so cutting the turn short would review half of it.
     */
    fun sendReview(text: String) = send(text, fromComposer = false)

    /**
     * Sends the answers from an [AsyncQuestionCard]: an ordinary prompt to [sessionId] that, like a
     * review, leaves the composer alone and waits for a running turn instead of interrupting it.
     * False when the card's chat is not the open, writable, connected one.
     */
    fun sendAsyncReply(
        sessionId: String,
        text: String,
    ): Boolean {
        val state = _uiState.value
        if (state.sessionId != sessionId || state.isReadOnly) return false
        if (!state.isConnected || text.isBlank()) return false
        send(text, fromComposer = false)
        return true
    }

    private fun send(
        text: String,
        fromComposer: Boolean,
        /** Interrupts a running turn even where prompts otherwise queue; see [sendQueuedPromptNow]. */
        sendNow: Boolean = false,
        /**
         * A held prompt going out, with its own attachments. It never reads or clears the composer,
         * where the user may be writing the next message.
         */
        held: QueuedPrompt? = null,
        /** The user's answer to [ChatUiState.compactionQuestion]; null when they were not asked. */
        compactFirst: Boolean? = null,
    ) {
        // A rewind or its undo in flight decides which messages the next one follows; the screen
        // holds the composer until it lands.
        if (_uiState.value.isRewinding || restorePoints.inFlight) return
        // A subagent's read-only thread takes no prompts; its parent chat does.
        if (_uiState.value.isReadOnly) return
        // A send can come before the effect that looks at the selection over again after a catalogue
        // change: a model the catalogue no longer lists is not sent.
        validateCatalogueSelection()
        // A side question goes to the agent beside the chat, never into it: it neither waits for a
        // running turn nor interrupts one, and it takes nothing else from the composer.
        if (fromComposer && held == null && sideQuestions.ask(text)) return
        val normalized = text.trim()
        // Whether this send takes, and afterwards clears, what is in the composer.
        val usesComposer = fromComposer && held == null
        val pendingAttachments = held?.attachments ?: if (usesComposer) _uiState.value.attachments else emptyList()
        val messageIdsBeforeSend = _uiState.value.messages.map { it.id }.toSet()
        val pendingPreviews = held?.imagePreviews ?: if (usesComposer) _uiState.value.imagePreviews else emptyList()
        // The model identity is part of the prompt, exactly like its text: reading it from live
        // state after the createSession/summarize suspensions below sent turn 1 with whatever
        // model the user switched to mid-dispatch. Text and attachments were already captured
        // this way; the selection now is too.
        // A retry goes to the model and agent its prompt went to, and a variant belongs to the
        // picker's model, so it goes only when that is the model the prompt goes to.
        val heldModel = held?.model?.takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
        val providerAtSend = heldModel?.providerId ?: _uiState.value.selectedProviderId
        val modelAtSend = heldModel?.modelId ?: _uiState.value.selectedModelId
        val agentAtSend = held?.agent ?: _uiState.value.selectedAgentId
        val pickerModel = providerAtSend == _uiState.value.selectedProviderId && modelAtSend == _uiState.value.selectedModelId
        // A level is not sent while the catalogue knows the model and lists no level for it: a
        // cold start can name a model before it can say which levels it has.
        val variantAtSend =
            _uiState.value.selectedVariant.takeIf { pickerModel }.takeUnless {
                catalogueModel(_uiState.value.selectedProviderId, _uiState.value.selectedModelId)?.variants?.isEmpty() == true
            }
        // Like the variant, ultracode and the service tier are settings of the picker's model.
        val ultracodeAtSend = pickerModel && modelSelection.ultracodeForPrompt
        val serviceTierAtSend = modelSelection.serviceTierForPrompt().takeIf { pickerModel }
        // The prompt keeps what it went to, so a retry before the transcript reloads (or from a
        // runtime that never reports it) sends it there again.
        val promptModel =
            OpenCodeModelReference(providerAtSend.orEmpty(), modelAtSend.orEmpty())
                .takeIf { it.providerId.isNotBlank() && it.modelId.isNotBlank() }
        val pendingPreviewsByFilename =
            pendingAttachments
                .filter { it.mime.startsWith("image/") }
                .mapIndexedNotNull { index, attachment ->
                    pendingPreviews.getOrNull(index)?.let { attachment.filename to it }
                }.toMap()
        if (normalized.isEmpty() && pendingAttachments.isEmpty()) return
        // Video file parts are rejected by most providers
        // ("'file part media type video/mp4' functionality not supported"), failing the
        // whole turn. Videos are converted to image frames at attach time, so reaching
        // here means a stale/queued attachment slipped through: block the send with a
        // clear error instead of breaking the session.
        if (pendingAttachments.any { VideoAttachmentHelper.isVideoMime(it.mime) }) {
            _uiState.update { it.copy(error = videoNotSupportedMessage) }
            return
        }
        // On a local runtime every attachment was copied into the workspace at attach time, and the
        // outgoing text points the agent at each copy. Only those that still carry inline content
        // reach the runtime as file parts: a MIME a provider would reject was copied with a blank url
        // and stays visible as a chip only. They keep their guest path until the request is built
        // (see [requestAttachments]), so a prompt held in a queue can still fall back to its copy. A
        // held prompt's text already carries the path notes, so they are not appended twice.
        val modelAttachments = pendingAttachments.filter { it.url.isNotBlank() }
        val workspaceAttachments = pendingAttachments.filterNot { it.workspacePath.isNullOrBlank() }
        val outgoingText =
            if (held != null) {
                normalized
            } else {
                appendWorkspaceAttachmentRefs(normalized, workspaceAttachments, workspaceAttachmentNoteTemplate)
            }
        val currentBackend = backend
        if (currentBackend == null) {
            _uiState.update { it.copy(error = "OpenCode connection is not configured") }
            return
        }

        // A known backend command or skill is executed through the runtime's own command handling
        // (OpenCode expands the template server-side) rather than sent as a plain prompt.
        val slashCommand = if (fromComposer) _uiState.value.matchSlashCommand(normalized) else null
        if (slashCommand != null) {
            sendSlashCommand(slashCommand.first, slashCommand.second, sendNow, usesComposer)
            return
        }

        if (!_uiState.value.isConnected) {
            heldPrompts.holdOffline(
                QueuedPrompt(
                    outgoingText,
                    modelAttachments,
                    pendingPreviews,
                    _uiState.value.sessionId,
                    _uiState.value.chatGeneration,
                    fromComposer,
                    model = held?.model,
                    agent = held?.agent,
                ),
            )
            val userMessage =
                ChatMessage(
                    isUser = true,
                    parts = listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = outgoingText)),
                    attachments = pendingAttachments,
                    imagePreviews = pendingPreviews,
                    model = promptModel,
                    agent = agentAtSend,
                    queuedOffline = true,
                )
            restorePoints.markOffline(userMessage.id)
            _uiState.update {
                it.copy(
                    messages = rewind.keepRewind(it) + userMessage,
                    rewoundFrom = null,
                    offlineQueue = it.offlineQueue + outgoingText,
                    isOfflineQueued = true,
                    attachments = if (usesComposer) emptyList() else it.attachments,
                    imagePreviews = if (usesComposer) emptyList() else it.imagePreviews,
                )
            }
            return
        }

        // Some runtimes (Antigravity) must always queue behind a running turn rather than interrupt
        // it - interrupting there kills the in-flight one-shot process instead of cancelling a
        // request, which surfaced as a crash. See RuntimeCapabilities.forcesQueue.
        val mustQueue = (currentBackend as? RuntimeTarget)?.capabilities?.forcesQueue == true
        // A review, a held prompt sent now, or a runtime that must queue never joins the running turn.
        val mayJoinTurn = fromComposer && !sendNow && !mustQueue
        if (mayJoinTurn &&
            steerIntoRunningTurn(
                currentBackend,
                normalized,
                outgoingText,
                modelAttachments,
                pendingAttachments,
                pendingPreviews,
                usesComposer,
            )
        ) {
            return
        }
        if (heldPrompts.holdsForRunningTurn(queues = mustQueue || !fromComposer, sendNow = sendNow)) {
            heldPrompts.hold(
                QueuedPrompt(
                    outgoingText,
                    modelAttachments,
                    pendingPreviews,
                    _uiState.value.sessionId,
                    _uiState.value.chatGeneration,
                    fromComposer,
                    model = held?.model,
                    agent = held?.agent,
                ),
            )
            if (usesComposer) _uiState.update { it.copy(attachments = emptyList(), imagePreviews = emptyList()) }
            return
        }
        // Only a prompt the user is sending right now is worth a question; a held one goes as it is.
        if (usesComposer && compactFirst == null && promptCompaction.ask(normalized)) return
        val interrupting = _uiState.value.isRunning
        // The position this message takes among the user's messages, which names its snapshot.
        val turnAtSend = sentTurns()
        questions.forgetDismissals()
        val startedAt = now()

        val userMessage =
            ChatMessage(
                isUser = true,
                parts =
                    outgoingText.takeIf { it.isNotEmpty() }?.let {
                        listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = it))
                    }.orEmpty(),
                attachments = pendingAttachments,
                imagePreviews = pendingPreviews,
                model = promptModel,
                agent = agentAtSend,
            )

        _uiState.update {
            it.copy(
                messages = rewind.keepRewind(it) + userMessage,
                rewoundFrom = null,
                // Undoing a restore after the agent has worked again would throw that work away.
                fileRestore = null,
                isRunning = true,
                processingStartedAt = startedAt,
                isThinking = true,
                retry = null,
                runActivity = null,
                partialText = "",
                error = null,
            )
        }
        val runGenerationAtSend = sentTurn.startTurn()
        trackOutgoingPrompt(_uiState.value.sessionId, userMessage.id, currentBackend as? RuntimeTarget, interrupting)

        // Which chat asked, captured here because the coroutine below does not begin until the
        // dispatcher runs it - long enough for another chat to have been started. See
        // SystemPromptDraft.applyDraftSystemPrompt.
        val draftGeneration = _uiState.value.chatGeneration
        val draft = draftEffort
        // What a conversation carried from another agent adds to this send, taken now: the first
        // prompt after the switch carries it, and a failed send puts it back for the next one.
        val prefixSnapshot = transcriptPrefix
        val titleSnapshot = continuationTitle
        val sourceLabelSnapshot = continuationSourceLabel
        val continuationEpochSnapshot = continuationEpoch
        val handoffContextSnapshot = takePendingHandoffContext()
        // What a stop before the prompt went out gives back: the user's own words, without the path notes.
        val returnedText = if (held == null) normalized else outgoingText
        launchTurn {
            // Captured once the target session is known so onFailure below can tell whether the
            // failure still concerns the chat currently on screen.
            var capturedSessionId: String? = null
            var handoffContextSent = false
            runCatching {
                val existingSessionId = _uiState.value.sessionId
                val session =
                    if (existingSessionId == null) {
                        createTurnSession(
                            currentBackend,
                            // A carried chat keeps its title; otherwise OpenCode names it from the first prompt.
                            title = titleSnapshot,
                            directory = newChatDirectory(text, draftGeneration),
                            expectedContinuationEpoch = continuationEpochSnapshot,
                        ) ?: return@runCatching
                    } else {
                        null
                    }
                val targetSessionId = existingSessionId ?: requireNotNull(session).id
                capturedSessionId = targetSessionId
                if (session != null) {
                    adoptNewSession(session, draftGeneration, draft)
                    adoptContinuation(session.id, prefixSnapshot, sourceLabelSnapshot, draftGeneration)
                    trackOutgoingPrompt(session.id, userMessage.id, currentBackend as? RuntimeTarget, interrupting)
                }
                if (existingSessionId != null && promptCompaction.isDue(compactFirst)) {
                    if (!promptCompaction.compact(currentBackend, targetSessionId, providerAtSend, modelAtSend)) {
                        if (_uiState.value.chatGeneration == draftGeneration) restorePendingHandoffContext(handoffContextSnapshot)
                        returnStoppedPrompt(targetSessionId, userMessage, returnedText, held, runGenerationAtSend)
                        return@runCatching
                    }
                    contextUsage.refresh(targetSessionId)
                }
                if (interrupting) sentTurn.interruptRunningTurn(currentBackend, targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                restorePoints.recordTurnSnapshot(targetSessionId, turnAtSend, session?.directory)
                currentBackend.sendMessage(
                    targetSessionId,
                    PromptRequest(
                        text = handoffContextSnapshot?.let { appendHandoffContext(it, outgoingText) } ?: outgoingText,
                        providerId = providerAtSend,
                        modelId = modelAtSend,
                        agent = agentAtSend,
                        variant = variantAtSend,
                        attachments = requestAttachments(modelAttachments, providerAtSend, modelAtSend),
                        serviceTier = serviceTierAtSend,
                        ultracode = ultracodeAtSend,
                    ),
                )
                handoffContextSent = true
                if (handoffContextSnapshot != null) markContinuationDelivered(targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                sentTurn.refreshTitleAfterSend(currentBackend, targetSessionId)
                if (usesComposer) {
                    _uiState.update {
                        if (it.sessionId == targetSessionId) {
                            it.copy(attachments = emptyList(), imagePreviews = emptyList())
                        } else {
                            // The composer stayed with the chat the user moved to: only what this
                            // message carried leaves it, not what was added there since.
                            it.copy(
                                attachments = it.attachments - pendingAttachments.toSet(),
                                imagePreviews = it.imagePreviews - pendingPreviews.toSet(),
                            )
                        }
                    }
                    clearDraft(targetSessionId)
                }
                sentTurn.followTurn(currentBackend, targetSessionId, messageIdsBeforeSend, runGenerationAtSend, pendingPreviewsByFilename)
            }.onFailure { error ->
                undelivered.forget(userMessage.id)
                // Cancelled because continueFrom replaced this chat: nothing here is the user's to see. A timeout
                // inside the backend call is a CancellationException too, but this turn is still live: that one fails
                // the send like any other error.
                if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                if (!handoffContextSent && _uiState.value.chatGeneration == draftGeneration) {
                    restorePendingHandoffContext(handoffContextSnapshot)
                }
                if (error is PromptStoppedException) {
                    capturedSessionId?.let { returnStoppedPrompt(it, userMessage, returnedText, held, runGenerationAtSend) }
                    return@onFailure
                }
                sentTurn.failSend(error, capturedSessionId, draftGeneration)
            }
        }
    }

    /**
     * With the "steer" send behaviour, adds a prompt to the turn that is running instead of
     * stopping it or waiting for it: Codex's `turn/steer`, OpenCode V2's prompt endpoint and a
     * message written into Claude Code's running stream all reach the agent before its turn ends.
     * The prompt keeps the session's model and agent. False when steering does not apply (another
     * behaviour, nothing running, a runtime that cannot steer, a turn not ready for it), and the
     * prompt then waits for the turn as with "queue" (see [ChatHeldPrompts.holdsForRunningTurn]).
     */
    private fun steerIntoRunningTurn(
        currentBackend: OpenCodeBackend,
        /** What was typed, before the attachment notes; what a refused steer puts back. */
        typedText: String,
        outgoingText: String,
        modelAttachments: List<PromptAttachment>,
        pendingAttachments: List<PromptAttachment>,
        pendingPreviews: List<android.graphics.Bitmap>,
        usesComposer: Boolean,
    ): Boolean {
        val state = _uiState.value
        val sessionId = state.sessionId?.takeIf { state.isRunning && sendBehavior.value == SendBehavior.STEER.key }
        val target = currentBackend as? RuntimeTarget
        if (sessionId == null || target == null) return false
        val request =
            PromptRequest(
                text = outgoingText,
                attachments = requestAttachments(modelAttachments, state.selectedProviderId, state.selectedModelId),
            )
        val steer = target.prepareSteer(sessionId, request) ?: return false
        val userMessage =
            ChatMessage(
                isUser = true,
                parts =
                    outgoingText.takeIf { it.isNotEmpty() }?.let {
                        listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = it))
                    }.orEmpty(),
                attachments = pendingAttachments,
                imagePreviews = pendingPreviews,
                steered = true,
            )
        _uiState.update {
            it.copy(
                messages = it.messages + userMessage,
                attachments = if (usesComposer) emptyList() else it.attachments,
                imagePreviews = if (usesComposer) emptyList() else it.imagePreviews,
            )
        }
        // Until the runtime reports the prompt, a transcript reload must not drop its bubble.
        undelivered.track(sessionId, userMessage.id)
        if (usesComposer) clearDraft(sessionId)
        viewModelScope.launch {
            runCatching { steer() }.onFailure { error ->
                if (error is CancellationException) throw error
                undelivered.forget(userMessage.id)
                // A steer refused (the turn ended as it arrived) must not lose what was typed: the
                // bubble goes, and the text and attachments go back into the composer - only this
                // chat's, so a prompt is never put where it could be sent to another chat.
                _uiState.update {
                    if (it.sessionId != sessionId) return@update it
                    val pending = it.editDraft.takeIf { _ -> it.editDraftJoinsInput }
                    it.copy(
                        messages = it.messages.filterNot { message -> message.id == userMessage.id },
                        error = error.message ?: error.toString(),
                        editDraft = listOfNotNull(pending, typedText.takeIf { text -> text.isNotEmpty() }).joinToString("\n\n"),
                        editDraftJoinsInput = true,
                        attachments = it.attachments + pendingAttachments,
                        imagePreviews = it.imagePreviews + pendingPreviews,
                    )
                }
            }
        }
        return true
    }

    /**
     * Sends a slash command or skill through the runtime's command handling.
     *
     * OpenCode expands the command's template server-side and runs it as a turn; Claude Code and
     * Antigravity receive `/name` as a prompt and interpret it themselves. The turn is completed and
     * polled exactly like [sendMessage], so the same completion signals drive the UI.
     */
    fun sendSlashCommand(
        command: String,
        arguments: String,
        sendNow: Boolean = false,
        /**
         * False for a held command going out once the turn it waited for ends. The composer may
         * hold the next message by then, and its stored draft is not this command's to clear.
         */
        usesComposer: Boolean = true,
    ) {
        if (_uiState.value.isRewinding || restorePoints.inFlight) return
        if (_uiState.value.isReadOnly) return
        // A send can come before the effect that looks at the selection over again after a catalogue
        // change: a model the catalogue no longer lists is not sent.
        validateCatalogueSelection()
        val currentBackend = backend
        if (currentBackend == null) {
            _uiState.update { it.copy(error = "OpenCode connection is not configured") }
            return
        }
        val displayText = "/$command${arguments.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}"
        val messageIdsBeforeSend = _uiState.value.messages.map { it.id }.toSet()

        if (!_uiState.value.isConnected) {
            heldPrompts.holdOffline(
                QueuedPrompt(displayText, emptyList(), emptyList(), _uiState.value.sessionId, _uiState.value.chatGeneration),
            )
            val userMessage =
                ChatMessage(
                    isUser = true,
                    parts = listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = displayText)),
                    queuedOffline = true,
                )
            restorePoints.markOffline(userMessage.id)
            _uiState.update {
                it.copy(
                    messages = rewind.keepRewind(it) + userMessage,
                    rewoundFrom = null,
                    fileRestore = null,
                    offlineQueue = it.offlineQueue + displayText,
                    isOfflineQueued = true,
                )
            }
            return
        }

        val userMessage =
            ChatMessage(
                isUser = true,
                parts = listOf(ChatPart.Text(id = UUID.randomUUID().toString(), text = displayText)),
            )

        val mustQueue = (currentBackend as? RuntimeTarget)?.capabilities?.forcesQueue == true
        if (heldPrompts.holdsForRunningTurn(queues = mustQueue, sendNow = sendNow)) {
            heldPrompts.hold(
                QueuedPrompt(
                    displayText,
                    emptyList(),
                    emptyList(),
                    _uiState.value.sessionId,
                    _uiState.value.chatGeneration,
                ),
            )
            return
        }
        val interrupting = _uiState.value.isRunning
        // A command is a turn like any message: without its own snapshot, the turn before it would
        // count the command's changes as its own.
        val turnAtSend = sentTurns()
        questions.forgetDismissals()
        val startedAt = now()

        _uiState.update {
            it.copy(
                messages = rewind.keepRewind(it) + userMessage,
                rewoundFrom = null,
                // A command changes files like any message: an Undo offered past it would undo its work.
                fileRestore = null,
                isRunning = true,
                processingStartedAt = startedAt,
                isThinking = true,
                retry = null,
                runActivity = null,
                partialText = "",
                error = null,
            )
        }
        val runGenerationAtSend = sentTurn.startTurn()
        // As in sendMessage: a command sent into a running turn may wait in the runtime's inbox.
        if (interrupting) _uiState.value.sessionId?.let { undelivered.track(it, userMessage.id) }

        // As in sendMessage - which chat asked, so a preset is not applied to a different one.
        val draftGeneration = _uiState.value.chatGeneration
        val draft = draftEffort
        val prefixSnapshot = transcriptPrefix
        val titleSnapshot = continuationTitle
        val sourceLabelSnapshot = continuationSourceLabel
        val continuationEpochSnapshot = continuationEpoch
        launchTurn {
            var capturedSessionId: String? = null
            runCatching {
                val existingSessionId = _uiState.value.sessionId
                val session =
                    if (existingSessionId == null) {
                        createTurnSession(
                            currentBackend,
                            title = titleSnapshot,
                            directory = newChatDirectory("$command $arguments", draftGeneration),
                            expectedContinuationEpoch = continuationEpochSnapshot,
                        ) ?: return@runCatching
                    } else {
                        null
                    }
                val targetSessionId = existingSessionId ?: requireNotNull(session).id
                capturedSessionId = targetSessionId
                if (session != null) {
                    adoptNewSession(session, draftGeneration, draft)
                    adoptContinuation(session.id, prefixSnapshot, sourceLabelSnapshot, draftGeneration)
                }

                if (interrupting) sentTurn.interruptRunningTurn(currentBackend, targetSessionId)
                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                restorePoints.recordTurnSnapshot(targetSessionId, turnAtSend, session?.directory)

                // Commands run through the runtime's command endpoint without a handoff prefix;
                // any pending context stays queued for the next plain prompt (the continuity record
                // remains undelivered until that send succeeds).
                // The command endpoint on OpenCode runs the whole turn before answering, so it is
                // fired in its own coroutine: the poll loop below (and the SSE stream) drive the UI
                // without waiting on an HTTP call that may outlive a long turn.
                launch {
                    runCatching {
                        currentBackend.executeCommand(
                            sessionId = targetSessionId,
                            command = command,
                            arguments = arguments,
                        )
                    }.onFailure { error ->
                        if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                        if (error is PromptStoppedException) {
                            returnStoppedPrompt(targetSessionId, userMessage, "/$command $arguments".trim(), null, runGenerationAtSend)
                        } else {
                            reportError(error)
                        }
                    }
                }

                if (continuationEpoch != continuationEpochSnapshot) return@runCatching
                sentTurn.refreshTitleAfterSend(currentBackend, targetSessionId)
                if (usesComposer) clearDraft(targetSessionId)
                sentTurn.followTurn(currentBackend, targetSessionId, messageIdsBeforeSend, runGenerationAtSend)
            }.onFailure { error ->
                undelivered.forget(userMessage.id)
                if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                sentTurn.failSend(error, capturedSessionId, draftGeneration)
            }
        }
    }

    fun respondToPermission(
        permissionId: String,
        response: PermissionResponse,
        remember: Boolean,
    ) = permissions.respondToPermission(permissionId, response, remember)

    /** Allows [permissionId] and every later call of a tool from the same MCP server. */
    fun allowMcpServer(permissionId: String) = permissions.allowMcpServer(permissionId)

    fun selectQuestionAnswer(
        questionId: String,
        questionIndex: Int,
        answer: String,
    ) = questions.selectQuestionAnswer(questionId, questionIndex, answer)

    fun submitQuestion(questionId: String) = questions.submitQuestion(questionId)

    /**
     * Hides the question card and leaves the turn alone, so the user can ignore the question and
     * just keep typing. The request stays open on the OpenCode side; this only affects what the
     * chat shows.
     */
    fun dismissQuestion(questionId: String) = questions.dismissQuestion(questionId)

    /**
     * Declines the question. OpenCode fails the waiting tool call with "the user dismissed this
     * question", which the agent can react to — unlike [dismissQuestion], which only clears the
     * card and leaves the request open.
     */
    fun cancelQuestion(questionId: String) = questions.cancelQuestion(questionId)

    /**
     * Closes the sticky todo bar for one `todowrite` update. Nothing server-side tracks this — the
     * agent has no "todo list closed" event, and deleting its scratch file on disk never reaches the
     * app either — so this is purely a local "stop showing me this" the user can always reach, even
     * when the agent never reports the list as finished.
     */
    fun dismissTodoBar(entryId: String) {
        _uiState.update { it.copy(dismissedTodoBarId = entryId) }
    }

    fun abort() {
        val currentBackend = backend ?: return
        val sessionId = _uiState.value.sessionId ?: return
        // Stopping by hand ends the turn outright, so the idle it produces is the one the chat is
        // waiting for rather than a leftover to skip past.
        turnEnd.closeInterruptWindow(sessionId)
        promptCompaction.onStop(sessionId)
        viewModelScope.launch {
            onSessionAborted(sessionId)
            runCatching { currentBackend.abortSession(sessionId) }
                .onSuccess {
                    _uiState.update {
                        it.copy(isRunning = false, isThinking = false)
                    }
                }
                .onFailure { error ->
                    _uiState.update { it.copy(error = error.safeMessage("OpenCode operation failed")) }
                }
        }
    }

    /**
     * Asks the runtime what became of a turn that has produced nothing for [STALL_THRESHOLD_MS]; the
     * stall card's button calls this. See [ChatRunWatch.checkForStall].
     */
    fun checkForStall() = runWatch.checkForStall()

    /** Whether [sessionId] is the open chat, or a subagent it started: progress there is the chat's progress. */
    private fun isOpenChatOrItsSubagent(
        sessionId: String?,
        activeSession: String,
    ): Boolean = sessionId != null && (sessionId == activeSession || lineage.isDescendantOf(sessionId, activeSession))

    // The complexity is as it was before side questions came to the on-device OpenCode, which only reads
    // one capability again on reconnect; DeepSource reports it again on the pull request.
    private fun handleEvent(event: OpenCodeEvent) { // skipcq: KT-R1006
        runWatch.noteStreamEvent()
        val activeSession = _uiState.value.sessionId
        if (activeSession != null && event.provesRunProgress() && isOpenChatOrItsSubagent(event.sessionIdOrNull(), activeSession)) {
            runWatch.recordProgress()
        }
        when (event) {
            OpenCodeEvent.ServerConnected -> {
                _uiState.update { state ->
                    // Reconnecting resolves connection errors, not session-scoped failures such as
                    // a local runtime restart interrupting an in-flight turn.
                    val keepError = state.error != null && state.error == stickySessionError
                    state.copy(isConnected = true, error = if (keepError) state.error else null, reconnectStalled = false)
                }
                runWatch.resyncOpenChat()
                // A runtime restarted by an update reports a new version.
                refreshBackendName()
                heldPrompts.drainOffline()
                // An agent says whether it answers side questions once it is up (on-device OpenCode
                // does, once it has said it can fork a chat), so that is read again here.
                val sideQuestionsNow = (backend as? RuntimeTarget)?.capabilities?.sideQuestions == true
                if (_uiState.value.sideQuestionsAvailable != sideQuestionsNow) {
                    _uiState.update {
                        it.copy(
                            sideQuestionsAvailable = sideQuestionsNow,
                        )
                    }
                }
            }
            is OpenCodeEvent.MessageUpdated -> {
                if (event.info.sessionId != activeSession) return
                streamCache.recordRole(event.info.id, event.info.role)
            }
            is OpenCodeEvent.MessagePartUpdated -> {
                val part = event.part
                if (part.sessionId != activeSession) return
                val messageId = part.messageId ?: part.id ?: return
                // The server echoes the user's own prompt back as parts too; rendering those
                // would duplicate the bubble the composer already added.
                if (streamCache.isUserMessage(messageId)) return
                val partId = part.id ?: messageId
                recordPartGrowth(event, partId)
                val chatParts = part.toChatParts(messageId)
                if (chatParts.isEmpty()) return
                // A part may stand for more than one thing: Code Mode's `execute` that messaged the
                // user shows the message before its card, each its own part.
                chatParts.forEachIndexed { index, chatPart ->
                    (chatPart as? ChatPart.Tool)?.subagent?.targetThreadId?.let { lineage.remember(it, activeSession) }
                    if (index == 0 && subagentView.showInlinePart(partId, chatPart)) return
                    streamCache.showPart(messageId, if (index == 0) partId else "$partId-${index + 1}", chatPart, event.settled)
                }
            }
            is OpenCodeEvent.MessagePartDelta -> {
                if (subagentView.isInline) return
                // OpenCode streams both text and reasoning deltas with field="text"; the Claude
                // bridge uses field="reasoning" for thinking deltas. Anything else carries no
                // displayable text.
                if (event.sessionId != activeSession || (event.field != "text" && event.field != "reasoning")) return
                streamsDeltas = true
                connectionMonitor.recordStreamText(event.delta)
                streamCache.showDelta(event)
            }
            is OpenCodeEvent.PermissionAsked -> permissions.onPermissionAsked(event, activeSession)
            is OpenCodeEvent.QuestionAsked -> questions.onQuestionAsked(event, activeSession)
            is OpenCodeEvent.QuestionReplied -> questions.onQuestionReplied(event, activeSession)
            is OpenCodeEvent.PermissionReplied -> permissions.onPermissionReplied(event, activeSession)
            is OpenCodeEvent.SessionStatusChanged -> {
                if (event.status == "idle" && promptCompaction.isCompacting(event.sessionId)) return
                if (event.status == "idle" && !turnEnd.isInterrupting(event.sessionId)) runningChats.remove(event.sessionId)
                // session.idle is deprecated in favour of session.status; treat idle the same way,
                // and let a busy status pick up a run that was started from another client.
                if (event.sessionId != activeSession) return
                when (event.status) {
                    "idle" -> turnEnd.settleIdle(event.sessionId)
                    "busy", "retry" -> {
                        turnEnd.closeInterruptWindow(event.sessionId)
                        if (!_uiState.value.isRunning) {
                            _uiState.update { it.copy(isRunning = true, processingStartedAt = now()) }
                        }
                        // Kept through the busy that starts each new attempt and only cleared by
                        // output or the end of the run, so the card does not flicker back to
                        // "Thinking" between failures.
                        event.retry?.let { retry -> _uiState.update { it.copy(retry = retry) } }
                    }
                }
            }
            is OpenCodeEvent.RunActivityChanged -> {
                if (event.sessionId != activeSession) return
                // Only while a turn runs: a late notice must not stick to an idle chat. The end of a
                // step (null) only ends compacting: a model switch holds for the rest of the run. A
                // new step also replaces a retry card left from before it, which only output clears.
                if (_uiState.value.isRunning) {
                    _uiState.update { state ->
                        state.copy(
                            runActivity = event.activity ?: state.runActivity.takeUnless { it == RunActivity.Compacting },
                            retry = if (event.activity != null) null else state.retry,
                        )
                    }
                }
            }
            is OpenCodeEvent.SessionIdle -> {
                // A compaction before a prompt ends with an idle of its own, but the send is not over.
                if (promptCompaction.isCompacting(event.sessionId)) return
                if (!turnEnd.isInterrupting(event.sessionId)) runningChats.remove(event.sessionId)
                if (event.sessionId != activeSession) return
                if (subagentView.holdParentIdle()) return
                turnEnd.settleIdle(event.sessionId)
            }
            is OpenCodeEvent.SessionError -> {
                // A background abort may be the only end signal. A foreground interrupt, however,
                // can be the acknowledgement of a turn already replaced.
                if (!event.isAbort || event.sessionId != activeSession) event.sessionId?.let(runningChats::remove)
                if (event.sessionId != null && event.sessionId != activeSession) return
                // Stopping a run on purpose - the stop button, or a replacement prompt sent
                // mid-turn - makes the runtime emit this same event carrying an abort error.
                // That is a decision, not a failure: painting it red left the card up forever,
                // outliving every later turn, and nothing the turn did next ever cleared it.
                // The abort paths settle their own state; there is nothing to report here.
                if (event.isAbort) return
                event.sessionId?.let(turnEnd::closeInterruptWindow)
                val message = event.message ?: "OpenCode session failed"
                // Errors the chat recovers from on its own must not outlive the reconnect.
                val transient = isSafeToAutoResume(message)
                stickySessionError = if (transient) null else message
                _uiState.update {
                    it.copy(
                        isRunning = false,
                        isThinking = false,
                        error = message,
                    )
                }
                val restarted = event.name == RuntimeActivityRepository.RUNTIME_RESTARTED_ERROR_NAME
                if (restarted && activeSession != null && event.sessionId == activeSession) {
                    // The restart took its questions and approvals with it; the app's own approvals stay, still answerable.
                    _uiState.value.pendingQuestions.forEach { onQuestionResolved(it.request.id) }
                    _uiState.update {
                        it.copy(
                            pendingQuestions = emptyList(),
                            permissions =
                                it.permissions.filter {
                                        request ->
                                    AppApprovals.isAppRaised(request.id)
                                },
                        )
                    }
                    turnEnd.settleAfterRestart(activeSession)
                    return
                }
                // The failed turn owned the queue's turn-end; without this drain the prompts
                // behind it sat stranded until some later turn happened to end with an idle.
                heldPrompts.drain()
                // A provider-fetch failure that arrives as session.error (e.g. issue #306:
                // "Cannot connect to API: Unable to connect...") left a static red card with
                // no recovery: only reinstall cleared it. Route transient ones - dropped
                // connections, but also provider overloads and gateway failures that the
                // repository resumes - through the same reconnect loop as send failures so the
                // chat clears its card instead of dying.
                if (transient) {
                    transientRecovery.scheduleTransientRecovery()
                }
            }
            // A new sub-chat is listed under its chat in the drawer, which reads the catalog.
            is OpenCodeEvent.SessionCreated -> if (lineage.remember(event.session.id, event.session.parentId)) onSessionCreated()
            is OpenCodeEvent.SessionUpdated -> {
                lineage.remember(event.session.id, event.session.parentId)
                // A rewind made permanent, or made or undone elsewhere (another device, the TUI).
                rewind.onSessionUpdated(event.session)
                // A title the runtime settles on after the first prompt reaches the header and the drawer.
                if (event.session.id == activeSession &&
                    event.session.title.isNotBlank() &&
                    event.session.title != _uiState.value.sessionTitle
                ) {
                    _uiState.update { it.copy(sessionTitle = event.session.title) }
                    onSessionCreated()
                }
            }
            is OpenCodeEvent.Unknown -> Unit
        }
    }

    fun setTTS(textToSpeech: TextToSpeech) = voice.setTTS(textToSpeech)

    fun startListening() = voice.startListening()

    fun updateSpeechPartial(text: String) = voice.updateSpeechPartial(text)

    fun showSpeechProcessing() = voice.showSpeechProcessing()

    fun reportSpeechError(message: String) = voice.reportSpeechError(message)

    fun stopListening() = voice.stopListening()

    fun stopSpeaking() = voice.stopSpeaking()

    fun copyMessageContent(messageId: String): String? {
        return _uiState.value.messages.firstOrNull { it.id == messageId }?.text
    }

    /**
     * Puts a just-created chat on screen, unless the user has left the new chat it was made for
     * while it was being made (its own worktree can take seconds): then the chat still gets its
     * first message, and the chat now on screen stays as it is. Leaving already dropped that new
     * chat's preset and held prompts, so there are none to carry over.
     */
    private fun adoptNewSession(
        session: OpenCodeSession,
        draftGeneration: Long,
        draft: DraftEffort,
    ) {
        // The effort picked in the chat this session was made for belongs to it, whether or not that
        // chat is still on screen.
        val state = _uiState.value
        val latest = if (state.chatGeneration == draftGeneration) state.effort else draft.onLeave
        latest?.let { saveEffort(session.id, it) }
        systemPrompt.applyDraftSystemPrompt(session.id, draftGeneration)
        if (_uiState.value.chatGeneration == draftGeneration) {
            _uiState.update {
                it.copy(
                    sessionId = session.id,
                    sessionTitle = session.title,
                    sessionDirectory = session.directory?.takeIf { dir -> dir.isNotBlank() } ?: it.selectedWorkspacePath,
                )
            }
        }
        heldPrompts.adopt(session.id, draftGeneration)
        onSessionCreated()
    }

    /** Drops a held prompt; it is not sent. */
    fun removeQueuedPrompt(id: String) = heldPrompts.remove(id)

    /** Takes a held prompt back into the composer to change it; see [ChatHeldPrompts.edit]. */
    fun editQueuedPrompt(id: String) = heldPrompts.edit(id)

    /**
     * Sends a held prompt at once, stopping the running turn as the "interrupt" send behaviour does.
     * Not for a runtime that cannot interrupt a turn, whose prompts always wait.
     */
    fun sendQueuedPromptNow(id: String) = heldPrompts.sendNow(id)

    /**
     * Drops this ViewModel's heavy state when the store will never call [onCleared] for it.
     *
     * [AndCodeApp] keys one ChatViewModel per runtime id, and the Activity's ViewModelStore keeps
     * every keyed instance - and its transcript, attachment previews (~4 MB a bitmap) and stream
     * caches - alive until the Activity itself dies. Switching runtimes therefore leaks the
     * instance being left. The scope is deliberately NOT cancelled here: the store can hand the
     * same instance back when the user switches back, and a cancelled viewModelScope would
     * permanently break it.
     */
    fun release() {
        streamCache.release()
        _uiState.update {
            it.copy(
                messages = emptyList(),
                attachments = emptyList(),
                imagePreviews = emptyList(),
                // The transcript may still be loading, and the release above drops a conversion
                // under way ([TranscriptBubbles.forget]): nothing is left to clear this, and the
                // chat would come back on its spinner for good.
                isLoadingHistory = false,
            )
        }
    }

    override fun onCleared() {
        // Preview bitmaps are deliberately not recycled here either: the composition that draws
        // them can outlive the ViewModel during teardown, and the GC reclaims them anyway.
        // The overlay registry is process-wide and outlives this view model; leaving this chat's
        // key behind would keep showing its card after the chat is gone.
        if (publishFloatingTodoOverlay) onFloatingTodoClear(floatingTodoKey)
        eventJob?.cancel()
        voice.shutDown()
        super.onCleared()
    }

    /**
     * Starts the reconnect loop again after it gave up ([ChatUiState.reconnectStalled]); the
     * error card's retry button calls this.
     */
    fun retryReconnect() = transientRecovery.retry()

    private fun reportError(throwable: Throwable) = transientRecovery.reportError(throwable)

    private fun reportError(message: String?) = transientRecovery.reportError(message)

    /**
     * Re-syncs the transcript after the runtime is healthy again. Returns false when the transcript
     * is not reachable yet, in which case the reconnecting card is left up and recovery retries.
     */
    private suspend fun restoreConnection(currentBackend: OpenCodeBackend): Boolean {
        val session = _uiState.value.sessionId
        val generation = _uiState.value.chatGeneration
        val refreshed =
            if (session != null) {
                streamCache.readTranscript(currentBackend, session)
                    .onSuccess { read ->
                        if (_uiState.value.chatGeneration != generation) return@onSuccess
                        val retainedIds = streamCache.streamedIds
                        // Recovery runs while a turn may still be streaming on the server;
                        // clearing the live cache here truncates the bubble exactly as the
                        // reconnect path above does. The retained ids keep the streamed-only
                        // content through the merge either way.
                        if (!_uiState.value.isRunning) streamCache.clearStreamed()
                        streamCache.nextTranscript()
                        val retainUserIds = undelivered.pendingIds(session)
                        val shownBefore = _uiState.value.messages
                        _uiState.update {
                            if (it.sessionId != session) return@update it
                            it.copy(
                                messages =
                                    mergeReloadedMessages(
                                        streamCache.shown(read),
                                        it.messages,
                                        retainIds = retainedIds,
                                        retainUserIds = retainUserIds,
                                        retainMissingAssistant = true,
                                    ),
                            )
                        }
                        // Output the runtime wrote while unreachable is progress, as on a resync.
                        if (_uiState.value.sessionId == session) runWatch.noteRefreshedOutput(shownBefore, _uiState.value.messages)
                    }
                    .isSuccess
            } else {
                true
            }
        if (refreshed) {
            _uiState.update {
                it.copy(error = null, isConnected = true, reconnectStalled = false, historyLoadFailed = false)
            }
            heldPrompts.drainOffline()
        }
        return refreshed
    }
}

/**
 * The `messageID` to send to OpenCode's fork endpoint so the fork keeps [messageId] itself.
 *
 * OpenCode copies only the messages strictly before the given boundary, so forking "at" a response
 * means passing the id of the message after it. Null (copy everything) when [messageId] is the last
 * message; [messageId] itself when it is not in [messages], which keeps the server's own behaviour.
 */
internal fun forkBoundaryAfter(
    messages: List<ChatMessage>,
    messageId: String,
): String? {
    if (messageId.isBlank()) return null
    val index = messages.indexOfFirst { it.id == messageId }
    if (index < 0) return messageId
    return messages.getOrNull(index + 1)?.id
}

private fun PromptAttachment.hasWorkspaceCopy(): Boolean = !workspacePath.isNullOrBlank()

/** True only when the model's catalogue entry says it cannot take a file of [mime] as input. */
private fun OpenCodeModel?.refuses(mime: String): Boolean {
    val normalized = mime.substringBefore(';').trim().lowercase()
    val kind =
        when {
            normalized == "application/pdf" -> "pdf"
            normalized.startsWith("image/") -> "image"
            else -> return false
        }
    return this?.acceptsInput(kind) == false
}
