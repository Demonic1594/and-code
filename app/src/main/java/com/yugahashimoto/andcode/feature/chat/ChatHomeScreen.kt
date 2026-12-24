package com.yugahashimoto.andcode.feature.chat

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.orderThinkingLevels
import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import com.yugahashimoto.andcode.data.settings.SessionEffort
import com.yugahashimoto.andcode.feature.assistant.SpeechTranscriptAccumulator
import com.yugahashimoto.andcode.feature.browser.AgentBrowsingBanner
import com.yugahashimoto.andcode.feature.browser.LocalAgentBrowsing
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
import com.yugahashimoto.andcode.runtime.local.SystemPromptPreset
import com.yugahashimoto.andcode.ui.components.HapticEvent
import com.yugahashimoto.andcode.ui.components.StatusChip
import com.yugahashimoto.andcode.ui.components.rememberHaptics
import com.yugahashimoto.andcode.ui.lock.LocalSendGate
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * What the long-press action sheet offers for one message: its id, its text to copy, and which of
 * "Edit & resend", "Delete from here", rewind and file restore apply.
 */
private data class MessageActionTarget(
    val id: String,
    val text: String,
    val canEdit: Boolean,
    val canDelete: Boolean = false,
    val canRewind: Boolean = false,
    val canRestoreFiles: Boolean = false,
)

private const val DRAFT_SAVE_DEBOUNCE_MS = 400L

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChatHomeScreen(
    state: ChatUiState,
    providers: List<OpenCodeProvider>,
    agents: List<OpenCodeAgent>,
    selectedProviderId: String?,
    selectedModelId: String?,
    selectedAgentId: String?,
    runtimeTargets: List<RuntimeTarget>,
    selectedRuntimeId: String?,
    onSelectRuntime: (String) -> Unit,
    onSelectModel: (String, String) -> Unit,
    onSelectAgent: (String) -> Unit,
    /** Asks the runtime for its agents again; the mode chip calls it when its list is empty. */
    onRefreshAgents: () -> Unit = {},
    agentsLoading: Boolean = false,
    selectedVariant: String? = null,
    onSelectVariant: (String?) -> Unit = {},
    /**
     * Turns Codex's fast service tier on or off. The chip for it shows only while
     * [ChatUiState.fastModeAvailable], i.e. for a Codex model that lists the tier.
     */
    onToggleFastMode: (Boolean) -> Unit = {},
    /** Turns Claude Code's ultracode on or off; offered only while [ChatUiState.ultracodeAvailable]. */
    onToggleUltracode: (Boolean) -> Unit = {},
    /** Starts the new chat in its own worktree or not; offered only while [ChatUiState.worktreeAvailable]. */
    onToggleWorktree: (Boolean) -> Unit = {},
    attachments: List<PromptAttachment> = emptyList(),
    onAttach: () -> Unit = {},
    /** Gives the agent the transcript of the chat: attached, or saved for it to read itself. */
    transcriptToAgent: TranscriptToAgent = TranscriptToAgent(),
    onRemoveAttachment: (Int) -> Unit = {},
    favoriteModelKeys: Set<String> = emptySet(),
    recentModelKeys: List<String> = emptyList(),
    hiddenModelKeys: Set<String> = emptySet(),
    onToggleFavorite: (String, String) -> Unit = { _, _ -> },
    /** Non-null only for runtimes that decide tool permissions per session, i.e. Claude Code. */
    claudePermissionMode: ClaudePermissionMode? = null,
    onSelectClaudePermissionMode: (ClaudePermissionMode) -> Unit = {},
    /**
     * System-prompt presets to switch between, empty for runtimes that cannot carry one.
     *
     * Switching is a per-task choice - Coding for one turn, Debug for the next - so it belongs on
     * the composer next to the thinking chip rather than only in settings.
     */
    systemPromptPresets: List<SystemPromptPreset> = emptyList(),
    selectedSystemPromptId: String? = null,
    onSelectSystemPrompt: (String?) -> Unit = {},
    /** The same, for Antigravity: non-null only while that runtime is the selected one. */
    antigravityPermissionMode: AntigravityPermissionMode? = null,
    onSelectAntigravityPermissionMode: (AntigravityPermissionMode) -> Unit = {},
    onSelectQuestionAnswer: (String, Int, String) -> Unit,
    onSubmitQuestion: (String) -> Unit,
    onCancelQuestion: (String) -> Unit = {},
    onDismissQuestion: (String) -> Unit = {},
    onDismissTodoBar: (String) -> Unit = {},
    /** Hides one pull request badge above the composer, by its ref key. */
    onDismissPullRequest: (String) -> Unit = {},
    autoAcceptPermissions: Boolean = false,
    /** False for a runtime that never raises permission prompts, so the auto-accept chip is hidden. */
    supportsPermissions: Boolean = true,
    onToggleAutoAccept: (Boolean) -> Unit = {},
    sendBehavior: String = "interrupt",
    /**
     * True for a runtime that always queues a send behind a running turn instead of interrupting it
     * (Antigravity), so the composer offers send-while-running the same way the "queue" setting
     * does rather than hiding the send action behind the stop button.
     */
    forcesQueue: Boolean = false,
    supportsSteering: Boolean = false,
    enterToSend: Boolean = false,
    /** Whether reasoning/thinking cards should start expanded when the activity sheet opens. */
    autoExpandReasoning: Boolean = false,
    onSendMessage: (String) -> Unit,
    /** Sends the diff review's comments without the composer's draft or attachments. */
    onSendReview: (review: String, sent: () -> Unit) -> Unit = { _, _ -> },
    /** Sends an [AsyncQuestionCard]'s answers to the chat (session id, text); false when it cannot. */
    onSendAsyncReply: ((String, String) -> Boolean)? = null,
    /**
     * False for a runtime that cannot delete a message server-side, so "Edit & resend" and
     * "Delete from here" are hidden.
     */
    canEditMessages: Boolean = false,
    /** Removes the last user message (and its reply) and hands its text back via [state]'s edit draft. */
    onEditLastMessage: () -> Unit = {},
    /** Removes the tapped user message and everything after it from the chat and the model's context. */
    onDeleteMessagesFrom: (String) -> Unit = {},
    onAnswerCompactionQuestion: (Boolean) -> Unit = {},
    onDismissCompactionQuestion: () -> Unit = {},
    /** True when an active runtime is selected so the "Fork session" action is offered. */
    canForkSessions: Boolean = false,
    /** Forks the active session at the tapped message id into a new chat. */
    onForkSession: (String) -> Unit = {},
    onEditDraftConsumed: () -> Unit = {},
    /** False for a runtime with no checkpoints, so "Rewind to here" is hidden. */
    canRewind: Boolean = false,
    /** Rewinds the chat, files included, to just before the given message of the user's. */
    onRewind: (String) -> Unit = {},
    onUndoRewind: () -> Unit = {},
    /** Whether the files can be put back to before a user message, from a snapshot; see TurnSnapshots. */
    canRestoreFiles: (String) -> Boolean = { false },
    onRestoreFiles: (String) -> Unit = {},
    /** Sends the latest reply's prompt again, first putting the files back when asked to. */
    onRetryReply: (promptMessageId: String, restoreFilesFirst: Boolean) -> Unit = { _, _ -> },
    onUndoFileRestore: () -> Unit = {},
    onDismissFileRestore: () -> Unit = {},
    onPermission: (String, PermissionResponse, Boolean) -> Unit,
    onAbort: () -> Unit,
    /** Probes the quiet run again now, rather than waiting for the next scheduled check. */
    onRecheckStall: () -> Unit = {},
    quietDurationMs: (String?) -> Long? = { null },
    /** Starts reconnecting again after the automatic attempts gave up. */
    onRetryReconnect: () -> Unit = {},
    /** Re-runs the history load after it failed or timed out, instead of leaving the spinner (#652). */
    onRetryHistoryLoad: () -> Unit = {},
    onMic: () -> Unit,
    onNewChat: () -> Unit,
    onOpenLocalSetup: () -> Unit,
    onOpenRemoteSetup: () -> Unit,
    onRefreshCatalog: () -> Unit = {},
    onOpenProviderSettings: (() -> Unit)? = null,
    onOpenDrawer: () -> Unit,
    subagents: List<SubagentInfo> = emptyList(),
    onSubagentClick: (String) -> Unit = {},
    /** Opens a subagent's thread from its card in the transcript, as a read-only chat. */
    onOpenSubagent: (SubagentMeta) -> Unit = {},
    onReturnToParentSession: () -> Unit = {},
    /** Reads a GitHub issue linked in the draft, to offer it as a chip; null where GitHub is not used. */
    issueLookup: (suspend (IssueRef) -> IssueThread?)? = null,
    onOpenUrl: (String) -> Unit = {},
    /** The chat's repository on GitHub, when its folder was cloned from there; offered in the ⋮ menu. */
    repositoryUrl: String? = null,
    /** Where the preview is: gone, the full card, or collapsed to a floating button. */
    previewState: PreviewUiState = PreviewUiState.None,
    /** Whether pages on this device can be previewed: only a runtime on this phone serves them. */
    previewsAvailable: Boolean = true,
    /** Reopenable targets: the last one, a detected static site, and loopback links in the chat. */
    previewTargets: List<PreviewTarget> = emptyList(),
    /** False while backgrounded, so the preview pauses and stops reloading. */
    isForeground: Boolean = true,
    /** Host-side workspace directory watched for live reload; null on remote runtimes. */
    previewWorkspaceDir: File? = null,
    onPreviewRequested: (PreviewTarget) -> Unit = {},
    onPreviewMinimize: () -> Unit = {},
    onPreviewRestore: () -> Unit = {},
    onExpandPreview: (PreviewTarget) -> Unit = {},
    onClosePreview: () -> Unit = {},
    /** What the right-side Tools panel shows: running previews, the project's actions and usage. */
    sessionTools: SessionToolsUiState = SessionToolsUiState(),
    sessionToolsActions: SessionToolsActions = SessionToolsActions(),
    onImageAttachment: (Bitmap) -> Unit = {},
    /** Fetches and opens the diff dialog for a tapped [ChatPart.Patch] card. */
    onOpenPatchDiff: (ChatPart.Patch) -> Unit = {},
    onDismissPatchDiff: () -> Unit = {},
    /** Opens a page, drawing, document or picture the agent wrote in the artifact preview. */
    onOpenArtifact: (Artifact.File) -> Unit = {},
    onDismissArtifact: () -> Unit = {},
    /** Opens a server on this device (a dev server the agent started) in the in-app browser. */
    onOpenLocalUrl: ((String) -> Unit)? = null,
    /** Reads the unsent text kept for a session, for restoring after the app was closed. */
    onLoadDraft: (String) -> String? = { null },
    /** Keeps the composer's unsent text for a session; blank text clears it. */
    onSaveDraft: (String, String) -> Unit = { _, _ -> },
    /** The user's saved prompts, offered in the slash popup next to the built-in commands. */
    savedPrompts: List<SavedPrompt> = emptyList(),
    /** Reads the open project's prompt files again; called as the slash popup opens, so edits show up. */
    onRefreshRepoPrompts: () -> Unit = {},
    /**
     * Opens the find bar on a chat with this text, e.g. from a search result in another screen,
     * as (session id, query); then [onFindRequestConsumed].
     */
    findRequest: Pair<String, String>? = null,
    onFindRequestConsumed: () -> Unit = {},
    /** Send now, edit and remove for the prompts held for the running turn ([ChatUiState.queuedPrompts]). */
    queueActions: QueuedPromptActions = QueuedPromptActions(),
    /** Allows a call and every later one from the same MCP server; offered on an MCP tool's approval. */
    onAllowMcpServer: (String) -> Unit = {},
    /** Open, close and "manage MCP servers" for the context window sheet the meter opens. */
    contextActions: ContextBreakdownActions = ContextBreakdownActions(),
    /** Closes the side question's sheet ([ChatUiState.sideQuestion]). */
    onDismissSideQuestion: () -> Unit = {},
    /** Gives a chat a new name, from the ⋮ menu: session id, then the name. */
    onRenameChat: (String, String) -> Unit = { _, _ -> },
    /** Archives a chat from the ⋮ menu, by session id; the caller leaves it once that worked. */
    onArchiveChat: (String) -> Unit = {},
    /** Deletes a chat from the ⋮ menu, by session id, once the user confirmed; the caller leaves it. */
    onDeleteChat: (String) -> Unit = {},
    /** The projects a new chat can start in, for the switcher under the title. */
    workspaces: List<WorkspaceRef> = emptyList(),
    onSelectWorkspace: (String) -> Unit = {},
    /** Subscription quota snapshot for the selected runtime, or null when unknown/unsupported. */
    rateLimit: SubscriptionRateLimit? = null,
    supportsRateLimits: Boolean = false,
    canRefreshRateLimits: Boolean = false,
    rateLimitsRefreshing: Boolean = false,
    onRefreshRateLimits: () -> Unit = {},
) {
    // The project's own prompts (its RepoPrompts folder) first; they win a name clash with the device's.
    val offeredPrompts = remember(savedPrompts, state.repoPrompts) { RepoPrompts.merge(savedPrompts, state.repoPrompts) }
    ContextBreakdownSheet(
        state = state.contextBreakdown,
        agentName = state.backendName,
        actions =
            contextActions.copy(
                // Offered only where the agent compacts on request, and not while a turn runs.
                onCompact = contextActions.onCompact.takeIf { state.compactAvailable && !state.isRunning },
            ),
    )
    SideQuestionSheet(
        sideQuestion = state.sideQuestion?.takeIf { it.sessionId == state.sessionId },
        agentName = state.backendName,
        onDismiss = onDismissSideQuestion,
    )
    // Saved state, not plain remember: the Activity is recreated on rotation and other
    // configuration changes, and a remembered field would come back empty. The TextFieldValue
    // saver also keeps the cursor and selection, not just the string (issue #355).
    var inputValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    val input = inputValue.text
    val linkedIssues = rememberLinkedIssues(input, issueLookup)
    val listState = rememberLazyListState()
    val view = LocalView.current
    val selectionReset =
        remember(view) {
            ChatSelectionReset {
                view.dismissComposerSelection()
                val selection = inputValue.selection
                if (!selection.collapsed) {
                    inputValue = inputValue.copy(selection = TextRange(selection.max))
                }
            }
        }
    var showModelPicker by remember { mutableStateOf(false) }
    val errorKind = classifyChatError(state.error)
    val runtimeNotReady = errorKind == ChatErrorKind.RUNTIME_NOT_READY && state.messages.isEmpty()
    val isAtBottom = remember { mutableStateOf(true) }
    var scrollAnchor by remember { mutableStateOf(ChatScrollAnchor()) }
    val runningNow by rememberUpdatedState(state.isRunning)
    var programmaticScroll by remember { mutableStateOf(false) }
    LaunchedEffect(state.sessionId) { scrollAnchor = ChatScrollAnchor() }
    var showActionSheet by remember { mutableStateOf<MessageActionTarget?>(null) }
    var deleteFromTarget by remember { mutableStateOf<MessageActionTarget?>(null) }
    var showTranscriptEditor by remember { mutableStateOf(false) }
    var transcriptDraft by remember { mutableStateOf<TranscriptDraft?>(null) }
    // The chat the editor was opened on, and its messages then: every load, save and rebuild is
    // for that chat, whichever one is on screen when the answer comes back.
    var editorChat by remember { mutableStateOf<TranscriptChat?>(null) }
    var editorMessages by remember { mutableStateOf<List<ChatMessage>>(emptyList()) }
    val latestSessionId by rememberUpdatedState(state.sessionId)
    LaunchedEffect(state.sessionId) {
        showTranscriptEditor = false
        transcriptDraft = null
        editorChat = null
        // A delete-from-here confirmation names a message of the chat it was opened in.
        deleteFromTarget = null
    }
    var rewindTarget by remember { mutableStateOf<MessageActionTarget?>(null) }
    var restoreTarget by remember { mutableStateOf<MessageActionTarget?>(null) }
    var showArtifacts by remember { mutableStateOf(false) }
    var activityGroupId by remember { mutableStateOf<String?>(null) }
    var selectedImage by remember { mutableStateOf<ChatImageSource?>(null) }
    // A rewound chat shows only what comes before the point it was rewound to.
    val shownMessages = state.visibleMessages
    // Regroups only the turn a streamed token lands in, not the whole chat.
    val timelineGrouper = remember(state.sessionId) { TimelineGrouper() }
    val timelineEntries =
        remember(shownMessages, timelineGrouper, state.isRunning) { timelineGrouper.group(shownMessages, state.isRunning) }
    // A long chat shows its newest rows and loads older ones as the list nears the top. While the
    // user reads further up, the window is pinned to the row it starts at, so new output arriving at
    // the bottom does not slide what they are reading away; back at the bottom it follows again.
    var windowPinnedId by rememberSaveable(state.sessionId) { mutableStateOf<String?>(null) }
    val windowStart = remember(timelineEntries, windowPinnedId) { transcriptWindowStart(timelineEntries, windowPinnedId) }
    val windowEntries =
        remember(timelineEntries, windowStart) {
            if (windowStart == 0) timelineEntries else timelineEntries.subList(windowStart, timelineEntries.size)
        }
    // The list items ahead of the first shown row: the Show earlier row, while there is anything earlier.
    val rowsOffset = if (windowStart > 0) 1 else 0
    // Retry is offered on this reply only: the latest, with no newer prompt waiting.
    val latestReplyId = remember(timelineEntries) { latestReplyFooterId(timelineEntries) }
    var replyDetailsShown by remember { mutableStateOf<List<ReplyDetail>?>(null) }
    var retryAsking by remember { mutableStateOf<ReplyContent?>(null) }
    // Find in chat: which rows match, and which of them is the current one. A new query starts at
    // the newest match, since the chat itself sits at the bottom.
    var findActive by rememberSaveable { mutableStateOf(false) }
    var findQuery by rememberSaveable { mutableStateOf("") }
    var findIndex by remember { mutableStateOf(-1) }
    // The chat the find bar belongs to: switching to another chat closes it.
    var findSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    val findMatches =
        remember(timelineEntries, findQuery, findActive) {
            if (findActive) chatFindMatches(timelineEntries, findQuery) else emptyList()
        }
    // Resolved on every read rather than corrected in an effect: a longer query often matches the
    // very same rows, an equal list that would never re-run such an effect.
    val currentFindIndex = resolveFindIndex(findIndex, findMatches.size)
    val currentMatchRow = findMatches.getOrNull(currentFindIndex)

    // The pre-Q save flow goes through the system file picker; holding the pending image as plain
    // strings (the bitmap-bearing source is not saveable) survives the activity recreation the
    // picker can cause, instead of silently no-oping the save afterwards.
    var pendingSaveUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSaveMime by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingSaveFilename by rememberSaveable { mutableStateOf<String?>(null) }
    val clipboardManager = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()
    var showSlashCommands by remember { mutableStateOf(false) }
    var showSlashHelp by remember { mutableStateOf(false) }
    LaunchedEffect(showSlashCommands) {
        if (showSlashCommands) onRefreshRepoPrompts()
    }
    var showSidePanel by remember { mutableStateOf(false) }
    var showRateLimitSheet by remember { mutableStateOf(false) }
    var showChatMenu by remember { mutableStateOf(false) }
    // The chat and name the dialog opened on, held so a chat switched or renamed meanwhile is not
    // the one the typed name lands on.
    var renaming by remember { mutableStateOf<Pair<String, String>?>(null) }
    // The chat the ⋮ menu's Delete is asking about.
    var confirmingDelete by remember { mutableStateOf<String?>(null) }
    // Scanned only while the menu or the sheet is open, not on every streamed token.
    val supervised = LocalSupervisedProcesses.current
    // The window the composer's ring and the Tools panel's bar measure against: the agent's own
    // report when it gives one, else the model's listed limit.
    val contextLimit =
        state.contextWindow.takeIf { it > 0L }
            ?: providers
                .firstOrNull { it.id == selectedProviderId }
                ?.models
                ?.get(selectedModelId)
                ?.limit
                ?.context ?: 0L
    val artifacts =
        remember(shownMessages, supervised, showChatMenu || showArtifacts) {
            if (showChatMenu || showArtifacts) withSupervised(collectArtifacts(shownMessages), supervised) else emptyList()
        }
    // The Tools panel counts them once as it opens: it stays open while a turn streams, and the
    // menu's rule holds there too, no scan per token.
    val panelArtifactCount =
        remember(showSidePanel, state.sessionId, supervised) {
            if (showSidePanel) withSupervised(collectArtifacts(shownMessages), supervised).size else 0
        }
    val haptics = rememberHaptics()
    val sendGate = LocalSendGate.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val transcriptChat = { TranscriptChat(state.sessionTitle.ifBlank { context.getString(R.string.chat_home_title) }, state.sessionId) }
    val replySpeaker =
        rememberReplySpeaker(onUnavailable = { Toast.makeText(context, R.string.reply_speech_unavailable, Toast.LENGTH_LONG).show() })
    // A reply being read belongs to the chat it is in.
    LaunchedEffect(state.sessionId) { replySpeaker.stop() }
    val codeOmitted = stringResource(R.string.reply_speech_code_omitted)
    val replyTitle = state.sessionTitle.ifBlank { stringResource(R.string.chat_home_title) }
    val imageSaveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/*")) { uri ->
            val source =
                pendingSaveUrl?.let { url ->
                    ChatImageSource(url = url, mime = pendingSaveMime ?: "image/*", filename = pendingSaveFilename)
                }
            pendingSaveUrl = null
            pendingSaveMime = null
            pendingSaveFilename = null
            if (uri != null && source != null) {
                coroutineScope.launch {
                    val saved = saveChatImageToUri(context, source, uri)
                    android.widget.Toast.makeText(
                        context,
                        if (saved) R.string.image_saved else R.string.image_save_failed,
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

    val cameraLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.TakePicturePreview(),
        ) { bitmap ->
            if (bitmap != null) {
                onImageAttachment(bitmap)
            }
        }
    val cameraPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                cameraLauncher.launch(null)
            }
        }
    val showAttachFailure = {
        android.widget.Toast.makeText(
            context,
            R.string.attachment_load_failed,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
    val attachImageUris: suspend (List<Uri>) -> Unit = { uris ->
        uris.forEach { uri ->
            val bitmap = decodeImageUri(context, uri)
            if (bitmap != null) onImageAttachment(bitmap) else showAttachFailure()
        }
    }

    /**
     * Attaches an image the keyboard itself delivered. [permissionAnchor] is the delivery's
     * platform payload, carried but never read: the platform revokes the keyboard's URI grant
     * once that payload is garbage-collected, so it stays reachable for the whole asynchronous
     * read — without it, a collection between delivery and read turns into an attach failure.
     */
    suspend fun attachDeliveredImages(
        clip: android.content.ClipData,
        permissionAnchor: Any?,
    ) {
        val uris = clip.imageUris(context.contentResolver)
        if (uris.isEmpty()) showAttachFailure() else attachImageUris(uris)
        // A virtual call R8 cannot remove, keeping the payload — and its URI grant — reachable
        // until the reads are done; the practical reachability fence for minSdk 26.
        permissionAnchor?.hashCode()
    }
    val galleryLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(),
        ) { uris -> coroutineScope.launch { attachImageUris(uris) } }

    // Shows the next page of older rows, keeping the row the user is looking at where it is. The Show
    // earlier row stays first in the list, and the list would otherwise keep its place on that row and
    // jump to the oldest of the new rows.
    val showEarlierRows: () -> Unit = {
        val start = earlierWindowStart(timelineEntries, windowStart)
        if (start < windowStart) {
            val anchor = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != EARLIER_ROWS_KEY }
            scrollAnchor = scrollAnchor.copy(stickToBottom = false)
            windowPinnedId = timelineEntries[start].id
            if (anchor != null) {
                earlierWindowScrollTarget(
                    windowStart = windowStart,
                    newStart = start,
                    rowsOffset = rowsOffset,
                    anchorIndex = anchor.index,
                    anchorOffset = anchor.offset,
                    totalEntries = timelineEntries.size,
                )?.let { (newIndex, scrollOffset) ->
                    listState.requestScrollToItem(newIndex, scrollOffset)
                }
            }
        }
    }
    val latestShowEarlierRows by rememberUpdatedState(showEarlierRows)
    val latestWindowFirstId by rememberUpdatedState(windowEntries.firstOrNull()?.id)
    LaunchedEffect(listState, windowStart > 0) {
        if (windowStart == 0) return@LaunchedEffect
        // Only once the user has scrolled up: a chat that opens on its newest rows starts at the top
        // for a moment, before it is taken to the bottom.
        snapshotFlow { listState.firstVisibleItemIndex < TRANSCRIPT_PREFETCH_ROWS && !scrollAnchor.stickToBottom }
            .distinctUntilChanged()
            .filter { it }
            .collect { latestShowEarlierRows() }
    }

    // Keeps the transcript pinned to the bottom across new messages and the keyboard opening, so the
    // latest bubble is never left clipped under the composer, without fighting a scroll upward.
    LaunchedEffect(listState) {
        snapshotFlow {
            // The last row's size is in the key: a streaming reply grows while the row count and
            // the at-bottom flag both stay the same, and following it needs a new emission.
            val info = listState.layoutInfo
            ChatScrollSnapshot(
                viewport = info.toChatListViewport(),
                lastVisibleSizePx = info.visibleItemsInfo.lastOrNull()?.size,
                viewportHeightPx = info.viewportSize.height,
                scrolling = listState.isScrollInProgress,
                programmatic = programmaticScroll,
                running = runningNow,
            )
        }.collect { snapshot ->
            if (snapshot.programmatic) return@collect
            val atBottom = snapshot.viewport.isAtBottom()
            val userScrolling = snapshot.scrolling
            isAtBottom.value = atBottom
            val afterScroll = scrollAnchor.onUserScrollChanged(isUserScrolling = userScrolling, isAtBottom = atBottom)
            val decision =
                afterScroll.onLayoutChanged(
                    viewportHeightPx = snapshot.viewportHeightPx,
                    totalItemsCount = snapshot.viewport.totalItemsCount,
                    isAtBottom = atBottom,
                    isRunning = snapshot.running,
                )
            scrollAnchor = decision.anchor
            // Reading further up pins the window where it starts; back at the bottom it follows the
            // newest rows again, and drops the older ones it had loaded.
            if (!decision.anchor.stickToBottom && windowPinnedId == null) {
                windowPinnedId = latestWindowFirstId
            } else if (decision.anchor.stickToBottom && atBottom && windowPinnedId != null) {
                windowPinnedId = null
            }
            if (decision.shouldScroll && !userScrolling) {
                programmaticScroll = true
                try {
                    listState.scrollToBottomOfList(animate = decision.animate)
                } catch (_: CancellationException) {
                    // A touch interrupts the scroll through its mutex, with a CancellationException
                    // of its own: rethrow only if this collector itself was cancelled, and otherwise
                    // keep following scrolls and keyboard resizes.
                    currentCoroutineContext().ensureActive()
                } finally {
                    programmaticScroll = false
                }
            }
        }
    }

    // Declared before the request effect, so a request for a chat that is still loading is not
    // closed by this check on the same frame.
    LaunchedEffect(state.sessionId) {
        if (findActive && findSessionId != state.sessionId) findActive = false
    }
    LaunchedEffect(findRequest) {
        val (sessionId, query) = findRequest ?: return@LaunchedEffect
        findActive = true
        findSessionId = sessionId
        findQuery = query
        findIndex = -1
        onFindRequestConsumed()
    }
    // Keyed on the row, not the list, so a reply streaming in does not yank the view. Once shown,
    // the position is pinned, so a new match arriving later does not move it either.
    LaunchedEffect(currentMatchRow, findQuery) {
        val row = currentMatchRow ?: return@LaunchedEffect
        findIndex = currentFindIndex
        isAtBottom.value = false
        // A match is a place to stay: the transcript stops following new output until scrolled back down.
        scrollAnchor = scrollAnchor.copy(stickToBottom = false)
        if (row >= windowStart) {
            listState.animateScrollToItem(row - windowStart + rowsOffset)
        } else {
            // An older match than the chat shows: show from its turn on, and go straight to it, since
            // the rows between are not laid out yet.
            val start = transcriptWindowStartShowing(timelineEntries, row)
            windowPinnedId = timelineEntries[start].id
            listState.requestScrollToItem(row - start + (if (start > 0) 1 else 0))
        }
    }

    // Dictation adds to what is already in the box (typed, or dictated before the microphone was
    // stopped and started again) instead of replacing it. The base is saveable and captured only
    // when dictation starts: leaving the screen and coming back must not take the transcript it
    // already wrote into the field as the base and append the same speech again.
    val dictating = state.isListening || state.isSpeechProcessing
    var textBeforeDictation by rememberSaveable { mutableStateOf("") }
    var dictationCaptured by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(dictating, state.partialText) {
        val capture =
            DictationComposerState(textBeforeDictation, dictationCaptured)
                .afterDictationChanged(dictating, inputValue.text)
        textBeforeDictation = capture.textBeforeDictation
        dictationCaptured = capture.captured
        if (dictating && state.partialText.isNotBlank()) {
            val text = SpeechTranscriptAccumulator.joinSpeech(capture.textBeforeDictation, state.partialText)
            inputValue = TextFieldValue(text, TextRange(text.length))
        }
    }

    // Keeps the unsent text beyond this composition: the saved state above survives rotation and
    // the system reclaiming the process, while the stored draft also survives the user closing the
    // app and gives each chat its own text. A draft restored on first show only fills an empty
    // field, so it never overwrites what is being typed or text carried over from before a
    // configuration change; moving to another chat swaps the field for that chat's draft instead
    // of leaking the previous chat's text into it. A chat without a session yet has nothing to
    // key a draft on and relies on the saved state alone.
    val draftSessionId = state.sessionId
    var lastDraftSessionId by remember { mutableStateOf(draftSessionId) }
    LaunchedEffect(draftSessionId) {
        val switched =
            lastDraftSessionId != null && draftSessionId != null && lastDraftSessionId != draftSessionId
        lastDraftSessionId = draftSessionId
        if (draftSessionId != null && (switched || inputValue.text.isEmpty())) {
            val draft = onLoadDraft(draftSessionId)?.takeIf { it.isNotEmpty() }.orEmpty()
            if (switched || draft.isNotEmpty()) {
                inputValue = TextFieldValue(draft, TextRange(draft.length))
            }
        }
    }
    LaunchedEffect(draftSessionId, input) {
        if (draftSessionId != null) {
            // Debounced so a burst of typing is one write; sending clears the stored draft itself.
            delay(DRAFT_SAVE_DEBOUNCE_MS)
            onSaveDraft(draftSessionId, input)
        }
    }

    // One-shot handoff from ChatViewModel.editLastUserMessage: it drops the message (and its
    // reply) from the transcript optimistically and deletes them server-side in the background,
    // handing its text back here so the composer opens on it ready to correct and resend rather
    // than the user having to retype it.
    LaunchedEffect(state.editDraft) {
        state.editDraft?.let { draft ->
            // A rewind hands its message back as a convenience; it must not overwrite something
            // the user was already typing. An edit always fills it: its message is gone otherwise.
            // A held prompt taken back from the queue joins what is being typed.
            inputValue = editedInput(inputValue, draft, joins = state.editDraftJoinsInput, rewound = state.rewoundFrom != null)
            onEditDraftConsumed()
        }
    }

    // A subagent session is a detour, not a destination: the system back gesture returns to the
    // main agent instead of leaving the chat, matching the in-chat return banner.
    BackHandler(enabled = state.parentSession != null && !findActive) { onReturnToParentSession() }
    BackHandler(enabled = findActive) { findActive = false }
    BackHandler(enabled = showSidePanel) { showSidePanel = false }
    LaunchedEffect(showSidePanel) {
        if (showSidePanel) {
            sessionToolsActions.onRefreshPreviewAvailability()
            sessionToolsActions.onRefreshProjectActions()
            sessionToolsActions.onRefreshGit()
        }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .pointerInput(showSidePanel) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val onRightEdge = down.position.x > size.width - 80f || showSidePanel
                        if (!onRightEdge) return@awaitEachGesture
                        awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                        } ?: return@awaitEachGesture
                        var offset = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val dragAmount = change.positionChange().x
                            if (dragAmount == 0f) continue
                            change.consume()
                            offset += dragAmount
                            if (offset < -100f) {
                                showSidePanel = true
                                break
                            }
                            if (offset > 100f && showSidePanel) {
                                showSidePanel = false
                                break
                            }
                        }
                    }
                },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
        ) {
            if (findActive) {
                ChatFindBar(
                    query = findQuery,
                    onQueryChange = {
                        findQuery = it
                        findIndex = -1
                    },
                    current = currentFindIndex,
                    total = findMatches.size,
                    onOlder = { if (findMatches.isNotEmpty()) findIndex = (currentFindIndex - 1 + findMatches.size) % findMatches.size },
                    onNewer = { if (findMatches.isNotEmpty()) findIndex = (currentFindIndex + 1) % findMatches.size },
                    onClose = { findActive = false },
                )
            } else {
                val projectLabel =
                    remember(state.sessionId, state.sessionDirectory, state.selectedWorkspacePath, workspaces) {
                        resolveChatProjectLabel(state, workspaces)
                    }
                TopAppBar(
                    // Title over a quiet status line, the way desktop agent apps head a session: what
                    // this chat is about, then which agent runs it and whether it is working right
                    // now - so a glance at the top says if the run you left is still going.
                    title = {
                        ChatTopBarTitle(
                            title = state.sessionTitle.ifBlank { stringResource(R.string.chat_home_title) },
                            backendName = state.backendName,
                            status = chatHeaderStatus(state),
                            projectLabel = projectLabel,
                            workspaces = workspaces,
                            selectedWorkspacePath = state.selectedWorkspacePath,
                            canSwitchProject = state.sessionId == null && workspaces.size > 1,
                            onSelectWorkspace = onSelectWorkspace,
                            isWorktree = isWorktreeChat(state),
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onOpenDrawer) {
                            Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.menu_description))
                        }
                    },
                    actions = {
                        // Left to right: a new chat, find in this one, the tools panel, then the menu. Find and the
                        // menu need messages to act on, so they come and go together around the tools button.
                        val hasMessages = state.messages.isNotEmpty()
                        IconButton(onClick = onNewChat) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.new_chat))
                        }
                        if (hasMessages) {
                            IconButton(onClick = {
                                findActive = true
                                findSessionId = state.sessionId
                                findIndex = -1
                            }) {
                                Icon(Icons.Default.Search, contentDescription = stringResource(R.string.chat_find_open))
                            }
                        }
                        IconButton(onClick = { showSidePanel = true }) {
                            Icon(Icons.Default.Tune, contentDescription = stringResource(R.string.side_panel_tools_title))
                        }
                        if (hasMessages) {
                            Box {
                                IconButton(onClick = { showChatMenu = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.chat_menu_more))
                                }
                                ChatOverflowMenu(
                                    expanded = showChatMenu,
                                    onDismiss = { showChatMenu = false },
                                    usage = state.sessionUsage,
                                    artifactCount = artifacts.size,
                                    repositoryUrl = repositoryUrl,
                                    onOpenRepository = { url ->
                                        showChatMenu = false
                                        onOpenUrl(url)
                                    },
                                    onArtifacts = {
                                        showChatMenu = false
                                        showArtifacts = true
                                    },
                                    manage =
                                        state.manageableChatId?.let { id ->
                                            ChatMenuManageActions(
                                                onRename = {
                                                    showChatMenu = false
                                                    renaming = id to state.sessionTitle
                                                },
                                                onArchive = {
                                                    showChatMenu = false
                                                    onArchiveChat(id)
                                                },
                                                onDelete = {
                                                    showChatMenu = false
                                                    confirmingDelete = id
                                                },
                                            )
                                        } ?: ChatMenuManageActions(),
                                    onShare = {
                                        showChatMenu = false
                                        val title = state.sessionTitle.ifBlank { context.getString(R.string.chat_home_title) }
                                        val labels = transcriptLabels(context)
                                        val sessionId = state.sessionId
                                        val messages = shownMessages
                                        coroutineScope.launch {
                                            val markdown =
                                                withContext(Dispatchers.IO) {
                                                    transcriptToAgent.editedText(sessionId)
                                                        ?: chatTranscriptMarkdown(title, messages, labels, sessionId = sessionId)
                                                }
                                            shareChatTranscript(
                                                context = context,
                                                title = title,
                                                markdown = markdown,
                                                chooserTitle = context.getString(R.string.chat_menu_share),
                                            )
                                        }
                                    },
                                    onCopy = {
                                        showChatMenu = false
                                        val title = state.sessionTitle.ifBlank { context.getString(R.string.chat_home_title) }
                                        val labels = transcriptLabels(context)
                                        val sessionId = state.sessionId
                                        val messages = shownMessages
                                        coroutineScope.launch {
                                            val markdown =
                                                withContext(Dispatchers.IO) {
                                                    transcriptToAgent.editedText(sessionId)
                                                        ?: chatTranscriptMarkdown(title, messages, labels, sessionId = sessionId)
                                                }
                                            val copied =
                                                markdown.length <= MAX_CLIPBOARD_TRANSCRIPT_CHARS &&
                                                    runCatching { clipboardManager.setText(AnnotatedString(markdown)) }.isSuccess
                                            if (copied) {
                                                haptics.perform(HapticEvent.CONFIRM)
                                            } else {
                                                // Too big for the clipboard: hand it over as a file instead.
                                                haptics.perform(HapticEvent.REJECT)
                                                Toast.makeText(context, R.string.chat_copy_too_long, Toast.LENGTH_LONG).show()
                                                shareChatTranscript(context, title, markdown, context.getString(R.string.chat_menu_share))
                                            }
                                        }
                                    },
                                    // A copy the agent reads: it can look through the conversation,
                                    // and nothing it does to the file changes the chat itself.
                                    toAgent =
                                        TranscriptMenuToAgent(
                                            attach = {
                                                showChatMenu = false
                                                transcriptToAgent.attach(
                                                    TranscriptChat(
                                                        state.sessionTitle.ifBlank { context.getString(R.string.chat_home_title) },
                                                        state.sessionId,
                                                    ),
                                                    shownMessages,
                                                )
                                            },
                                            // The prompt goes into the composer rather than out on its
                                            // own, so the question about the chat can go with it.
                                            read =
                                                transcriptToAgent.agentReads?.let { reads ->
                                                    {
                                                        showChatMenu = false
                                                        val askedIn = state.sessionId
                                                        reads(
                                                            TranscriptChat(
                                                                state.sessionTitle.ifBlank { context.getString(R.string.chat_home_title) },
                                                                askedIn,
                                                            ),
                                                            shownMessages,
                                                        ) { prompt ->
                                                            // Only into the composer of the chat it is about: the
                                                            // user may have moved to another while it was written.
                                                            val stillHere = latestSessionId == askedIn
                                                            if (stillHere) {
                                                                val text = withStarter(inputValue.text, prompt)
                                                                inputValue = TextFieldValue(text, TextRange(text.length))
                                                            }
                                                            stillHere
                                                        }
                                                    }
                                                },
                                        ).takeIf { shownMessages.isNotEmpty() && !state.isReadOnly },
                                )
                            }
                        }
                    },
                    colors =
                        TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                            navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                            actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                        ),
                )
            }

            state.parentSession?.let { parent ->
                SubagentSessionBanner(
                    parentTitle = parent.title,
                    onReturn = onReturnToParentSession,
                )
            }
            // An agent browsing out of sight, in the hidden browser: the user can look, or close it.
            LocalAgentBrowsing.current?.let { AgentBrowsingBanner(it) }

            val showsWelcome = !state.isLoadingHistory && !runtimeNotReady && showsChatWelcome(state)
            // The transcript is gone while the welcome shows, so its scroll position no longer
            // updates: without this, a chat left scrolled up would keep its "scroll down" button.
            LaunchedEffect(showsWelcome) {
                if (showsWelcome) {
                    isAtBottom.value = true
                    scrollAnchor = ChatScrollAnchor()
                }
            }
            // A minimized preview floats over the transcript's bottom corner (below): the content leaves
            // room under it, so the last card's buttons can always be scrolled clear of the pill.
            val previewMinimized = previewState is PreviewUiState.Collapsed
            val underPill = if (previewMinimized) 60.dp else 0.dp
            Box(modifier = Modifier.weight(1f).fillMaxWidth().clearChatSelectionOnTap(selectionReset)) {
                when {
                    state.isLoadingHistory -> LoadingState()
                    runtimeNotReady ->
                        RuntimeSetupRequiredState(
                            onOpenLocalSetup = onOpenLocalSetup,
                            onOpenRemoteSetup = onOpenRemoteSetup,
                        )
                    showsWelcome ->
                        ChatWelcome(
                            agent = LocalAgent.entries.firstOrNull { it.targetId == selectedRuntimeId },
                            onSuggestion = { prompt ->
                                // Added to what is already typed rather than replacing it, so a
                                // draft (or a message being edited) is never lost to a tap.
                                val text = withStarter(inputValue.text, prompt)
                                inputValue = TextFieldValue(text, TextRange(text.length))
                            },
                            modifier = Modifier.padding(bottom = underPill),
                        )
                    else -> {
                        CompositionLocalProvider(LocalChatSelectionReset provides selectionReset) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 12.dp + underPill),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                // "Edit & resend" is offered only on the conversation's very last user
                                // message: editing an earlier one would also discard every turn after
                                // it, which is a bigger, riskier action than this affordance is meant
                                // for (see issue #269).
                                val lastUserMessageId = shownMessages.lastOrNull { it.isUser }?.id
                                if (windowStart > 0) {
                                    item(key = EARLIER_ROWS_KEY) { ShowEarlierRows(onClick = showEarlierRows) }
                                }
                                itemsIndexed(windowEntries, key = { _, entry -> entry.id }) { windowIndex, entry ->
                                    val index = windowStart + windowIndex
                                    val asyncSessionId = state.sessionId?.takeUnless { state.isReadOnly }
                                    val asyncBody = (entry as? TimelineEntry.Body)?.part?.takeIf { it.asyncQuestions.isNotEmpty() }
                                    if (asyncBody != null && asyncSessionId != null && onSendAsyncReply != null) {
                                        AsyncQuestionCard(asyncSessionId, asyncBody, state.isConnected) { reply ->
                                            onSendAsyncReply(asyncSessionId, reply)
                                        }
                                        return@itemsIndexed
                                    }
                                    val copyable =
                                        when (entry) {
                                            is TimelineEntry.UserMessage -> {
                                                val carried = isCarriedMessageId(entry.message.id)
                                                MessageActionTarget(
                                                    id = entry.message.id,
                                                    text = entry.message.text,
                                                    canEdit =
                                                        canEditMessages && !state.isRunning && state.rewoundFrom == null && !carried &&
                                                            entry.message.id == lastUserMessageId,
                                                    canRewind = canRewind && !state.isRunning && !state.isRewinding && !carried,
                                                    canDelete =
                                                        canEditMessages && !state.isRunning && !state.isRewinding &&
                                                            state.rewoundFrom == null && !carried,
                                                    canRestoreFiles =
                                                        !canRewind && !state.isRunning && !state.isRestoringFiles &&
                                                            canRestoreFiles(entry.message.id),
                                                )
                                            }
                                            is TimelineEntry.Body ->
                                                MessageActionTarget(entry.messageId, entry.part.text, canEdit = false)
                                            is TimelineEntry.Image -> null
                                            is TimelineEntry.Activity -> null
                                            is TimelineEntry.Subagent -> null
                                            is TimelineEntry.Todo -> null
                                            is TimelineEntry.Changes -> null
                                            is TimelineEntry.Error -> null
                                            is TimelineEntry.Footer -> null
                                        }
                                    val findTint =
                                        when {
                                            index == currentMatchRow -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                            index in findMatches -> MaterialTheme.colorScheme.primary.copy(alpha = 0.06f)
                                            else -> Color.Transparent
                                        }
                                    Box(modifier = Modifier.background(findTint, RoundedCornerShape(12.dp))) {
                                        MessageActions(
                                            selectable = entry is TimelineEntry.Body,
                                            // "Add to chat" on selected reply text quotes just that text in the composer.
                                            onQuote =
                                                if (state.isReadOnly) {
                                                    null
                                                } else {
                                                    { selected ->
                                                        inputValue =
                                                            editedInput(
                                                                inputValue,
                                                                replyQuote(listOf(selected)),
                                                                joins = true,
                                                                rewound = false,
                                                            )
                                                        selectionReset.reset()
                                                    }
                                                },
                                            clearSelection = selectionReset::reset,
                                            onOpen = copyable?.let { target -> { showActionSheet = target } },
                                        ) {
                                            TimelineEntryRow(
                                                entry,
                                                onOpenActivity = { activityGroupId = it },
                                                onOpenSubagent = onOpenSubagent,
                                                onImageClick = { selectedImage = it },
                                                // 127.0.0.1 is this phone: a remote runtime's dev server is not there.
                                                onPreviewRequested =
                                                    {
                                                            url: String ->
                                                        onPreviewRequested(PreviewTarget.Url(url))
                                                    }.takeIf { previewsAvailable },
                                                onOpenProviderSettings = onOpenProviderSettings,
                                                onOpenChanges = onOpenPatchDiff,
                                                onPreviewArtifact = onOpenArtifact,
                                                replyActions = { footer ->
                                                    val reply = footer.reply
                                                    val isLatest = footer.id == latestReplyId
                                                    if (reply != null && showsReplyActions(footer, isLatest, state.isRunning)) {
                                                        val copyText = { text: String ->
                                                            val copied =
                                                                copyReplyText(
                                                                    context,
                                                                    text,
                                                                    replyTitle,
                                                                ) { clipboardManager.setText(AnnotatedString(it)) }
                                                            haptics.perform(if (copied) HapticEvent.CONFIRM else HapticEvent.REJECT)
                                                        }
                                                        ReplyActionRow(
                                                            speaking = replySpeaker.speakingKey == footer.id,
                                                            onCopy = { copyText(replyPlainText(reply.texts)) },
                                                            onCopyMarkdown = { copyText(replyMarkdown(reply.texts)) },
                                                            onRetry =
                                                                if (
                                                                    showsRetry(
                                                                        reply,
                                                                        isLatest,
                                                                        state.isRunning,
                                                                        isBusy = state.isRewinding || state.isRestoringFiles,
                                                                    )
                                                                ) {
                                                                    {
                                                                        // Restoring drops the reply's changes, so it is
                                                                        // asked, never assumed.
                                                                        reply.promptMessageId?.let { promptId ->
                                                                            if (reply.changedFiles && !canRewind &&
                                                                                canRestoreFiles(
                                                                                    promptId,
                                                                                )
                                                                            ) {
                                                                                retryAsking = reply
                                                                            } else {
                                                                                onRetryReply(promptId, false)
                                                                            }
                                                                        }
                                                                    }
                                                                } else {
                                                                    null
                                                                },
                                                            onToggleSpeech = {
                                                                replySpeaker.toggle(
                                                                    footer.id,
                                                                    replySpeechText(reply.texts, codeOmitted),
                                                                )
                                                            },
                                                            onShare = { shareReplyText(context, replyPlainText(reply.texts), replyTitle) },
                                                            onQuote = {
                                                                inputValue =
                                                                    editedInput(
                                                                        inputValue,
                                                                        replyQuote(reply.texts),
                                                                        joins = true,
                                                                        rewound = false,
                                                                    )
                                                            },
                                                            onDetails = { replyDetailsShown = replyDetails(reply, footer.durationMs) },
                                                            onUndoChanges =
                                                                reply.promptMessageId?.takeIf { promptId ->
                                                                    showsUndoChanges(
                                                                        reply,
                                                                        isLatest,
                                                                        state.isRunning,
                                                                        isBusy = state.isRewinding || state.isRestoringFiles,
                                                                        canUndo =
                                                                            state.fileRestore == null && state.rewoundFrom == null &&
                                                                                canRestoreFiles(promptId),
                                                                    )
                                                                }?.let { promptId -> { onRestoreFiles(promptId) } },
                                                        )
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                // A diagnosis or provider retry takes precedence over the running timers.
                                if (state.isRunning && state.stall != null) {
                                    item(key = "stall") {
                                        ChatStallCard(
                                            stall = state.stall,
                                            onRecheck = onRecheckStall,
                                            onStop = onAbort,
                                        )
                                    }
                                } else if (state.isRunning && state.retry != null) {
                                    // The runtime is waiting out a provider failure. Saying so beats a
                                    // "Processing" label that reads the same as a model that is just slow.
                                    item(key = "retry") { ChatRetryCard(retry = state.retry) }
                                } else if (state.isRunning && state.runActivity != null) {
                                    item(key = "run-activity") { ChatRunActivityCard(activity = state.runActivity) }
                                } else if (state.isRunning && timelineEntries.isNotEmpty()) {
                                    item(key = "processing") {
                                        val timedRun = state.takeIf { it.hasIndependentRunClock() }
                                        ChatProcessingIndicator(
                                            sessionId = timedRun?.sessionId,
                                            start = timedRun?.processingStartTime(),
                                            quietDurationMs = quietDurationMs,
                                        )
                                    }
                                }
                                items(state.permissions, key = { "permission-${it.id}" }) { permission ->
                                    PermissionCard(
                                        permission,
                                        onAllowServer = { id ->
                                            haptics.perform(HapticEvent.CONFIRM)
                                            onAllowMcpServer(id)
                                        },
                                    ) { id, response, always ->
                                        haptics.perform(
                                            if (response == PermissionResponse.REJECT) HapticEvent.REJECT else HapticEvent.CONFIRM,
                                        )
                                        onPermission(id, response, always)
                                    }
                                }
                                items(state.pendingQuestions, key = { "question-${it.request.id}" }) { question ->
                                    QuestionCard(
                                        question = question,
                                        onAnswerSelected = onSelectQuestionAnswer,
                                        onSubmit = onSubmitQuestion,
                                        onCancel = onCancelQuestion,
                                        onDismiss = onDismissQuestion,
                                    )
                                }
                                // Not while a stall is up: a turn that has produced nothing never
                                // cleared this flag, so the warning would sit directly above a chip
                                // cheerfully reporting that the same turn is thinking.
                                if (state.showsThinkingChip()) {
                                    item { StatusChip(text = stringResource(R.string.thinking), active = true) }
                                }
                                state.error?.let { error ->
                                    item {
                                        ChatErrorCard(
                                            error = error,
                                            kind = errorKind ?: ChatErrorKind.GENERIC,
                                            reconnectStalled = state.reconnectStalled,
                                            onRetryReconnect = onRetryReconnect,
                                            historyLoadFailed = state.historyLoadFailed,
                                            onRetryHistoryLoad = onRetryHistoryLoad,
                                            onOpenLocalSetup = onOpenLocalSetup,
                                            onOpenRemoteSetup = onOpenRemoteSetup,
                                            onOpenProviderSettings = onOpenProviderSettings,
                                            onSwitchAgent =
                                                if (errorKind == ChatErrorKind.RATE_LIMITED ||
                                                    errorKind == ChatErrorKind.MODEL_REGION_LOCKED ||
                                                    errorKind == ChatErrorKind.AUTH_ERROR
                                                ) {
                                                    {
                                                        onRefreshCatalog()
                                                        showModelPicker = true
                                                    }
                                                } else {
                                                    null
                                                },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Stacked in one column, so the scroll button sits above the pill at any font size.
                Column(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = if (previewMinimized) 10.dp else 16.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!isAtBottom.value) {
                        SmallFloatingActionButton(
                            onClick = {
                                scrollAnchor = scrollAnchor.copy(stickToBottom = true)
                                isAtBottom.value = true
                                coroutineScope.launch {
                                    programmaticScroll = true
                                    try {
                                        listState.scrollToBottomOfList(animate = true)
                                        // The reply may have grown while the jump was animating.
                                        listState.scrollToBottomOfList(animate = false)
                                    } finally {
                                        programmaticScroll = false
                                    }
                                }
                            },
                        ) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = stringResource(R.string.cd_scroll_to_bottom))
                        }
                    }
                    if (previewMinimized) {
                        FloatingPreviewButton(onClick = onPreviewRestore)
                    }
                }
            }

            SubagentsTrack(subagents = subagents, onSubagentClick = onSubagentClick)

            val latestTodoEntry =
                remember(timelineEntries) { timelineEntries.lastOrNull { it is TimelineEntry.Todo } as? TimelineEntry.Todo }
            val activeTodos =
                latestTodoEntry
                    // A file the agent deletes off its own disk, or a task list it never marks
                    // complete, never sends this app an update - so a manual dismissal, kept keyed
                    // to this specific update, is the only reliable way to close the bar.
                    ?.takeIf { it.id != state.dismissedTodoBarId }
                    ?.todos
                    ?.takeIf { list -> list.any { it.status != "completed" } }
            // Active todos come from the latest entry, so there is one to dismiss whenever they show.
            if (activeTodos != null) {
                StickyTodoBar(
                    todos = activeTodos,
                    onDismiss = { onDismissTodoBar(latestTodoEntry.id) },
                )
            }

            val hiddenCount = state.messages.size - shownMessages.size
            if (state.rewoundFrom != null && hiddenCount > 0) {
                RewindBanner(
                    hiddenCount = hiddenCount,
                    busy = state.isRewinding,
                    onUndo = onUndoRewind,
                )
            }
            if (state.fileRestore != null) {
                FileRestoreBanner(
                    busy = state.isRestoringFiles,
                    onUndo = onUndoFileRestore,
                    onDismiss = onDismissFileRestore,
                )
            }

            // The page the agent or a link pinned in the conversation, above the message field.
            when (val preview = previewState) {
                is PreviewUiState.Active ->
                    key(preview.target.key) {
                        ChatPreviewCard(
                            target = preview.target,
                            isForeground = isForeground,
                            workspaceDir = previewWorkspaceDir,
                            onMinimize = onPreviewMinimize,
                            onExpand = onExpandPreview,
                            onClose = onClosePreview,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                PreviewUiState.None ->
                    if (previewTargets.isNotEmpty()) {
                        PreviewReopenBar(
                            targets = previewTargets,
                            onSelect = onPreviewRequested,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                // Floats over the transcript's bottom-right corner instead (above).
                is PreviewUiState.Collapsed -> Unit
            }

            if (!runtimeNotReady && state.isReadOnly) {
                // A subagent's thread is its own record, not a chat to continue: nothing to send.
                SubagentReadOnlyBar()
            } else if (!runtimeNotReady) {
                val fileMentions = LocalFileMentions.current
                QueuedPromptsBar(
                    prompts = state.queuedPrompts,
                    canSendNow = state.canSendQueuedNow,
                    actions = queueActions,
                    modifier = Modifier.padding(horizontal = 10.dp),
                )
                // Keyed to the chat, so one opened from elsewhere (a notification) starts with the
                // composer's own state fresh: its full-screen editor closed.
                key(state.sessionId) {
                    ChatComposer(
                        inputValue = inputValue,
                        onInputValueChange = {
                            inputValue = it
                            showSlashCommands = it.text.startsWith("/")
                            fileMentions?.onQuery(FileMentions.queryAt(it)?.query)
                        },
                        isRunning = state.isRunning,
                        onSend = {
                            // Held while a rewind or file restore lands: what the new message follows is not settled yet.
                            val settled = !state.isRewinding && !state.isRestoringFiles
                            if (settled && (input.isNotBlank() || state.attachments.isNotEmpty())) {
                                haptics.perform(HapticEvent.CONFIRM)
                                val text = SlashCommandRegistry.expandSavedPrompt(input, offeredPrompts)
                                // The composer clears only once the message actually goes out, so a
                                // cancelled unlock leaves the text where it was.
                                sendGate {
                                    onSendMessage(text)
                                    inputValue = TextFieldValue("")
                                    showSlashCommands = false
                                    fileMentions?.onQuery(null)
                                }
                            }
                        },
                        onAbort = onAbort,
                        onMic = onMic,
                        isListening = state.isListening,
                        isSpeechProcessing = state.isSpeechProcessing,
                        modelLabel =
                            providers
                                .firstOrNull { it.id == selectedProviderId }
                                ?.models?.get(selectedModelId)
                                ?.name
                                ?: selectedModelId
                                ?: stringResource(R.string.chat_model_short_default),
                        onModelChipClick = {
                            onRefreshCatalog()
                            showModelPicker = true
                        },
                        agents = agents,
                        selectedAgentId = selectedAgentId,
                        onSelectAgent = onSelectAgent,
                        onRefreshAgents = onRefreshAgents,
                        agentsLoading = agentsLoading,
                        // Codex has one fixed agent, and names the effort a model runs at by default.
                        isCodex = selectedRuntimeId == LocalAgent.CODEX.targetId,
                        defaultEffort =
                            providers
                                .firstOrNull { it.id == selectedProviderId }
                                ?.models?.get(selectedModelId)
                                ?.codexDefaultEffort,
                        // On one scale for every agent, weakest first, whatever order the server listed.
                        thinkingOptions =
                            orderThinkingLevels(
                                providers
                                    .firstOrNull { it.id == selectedProviderId }
                                    ?.models?.get(selectedModelId)
                                    ?.variants?.keys.orEmpty(),
                            ),
                        selectedVariant = state.selectedVariant,
                        onSelectVariant = onSelectVariant,
                        fastModeAvailable = state.fastModeAvailable,
                        fastModeEnabled = state.fastModeEnabled,
                        fastModeDescription = state.fastModeDescription,
                        onToggleFastMode = onToggleFastMode,
                        ultracodeAvailable = state.ultracodeAvailable,
                        ultracodeEnabled = state.ultracodeEnabled,
                        onToggleUltracode = onToggleUltracode,
                        worktreeAvailable = state.worktreeAvailable && state.sessionId == null,
                        worktreeEnabled = state.worktreeEnabled,
                        worktreeOnServer = state.worktreeOnServer,
                        onToggleWorktree = onToggleWorktree,
                        attachments = state.attachments,
                        onAttach = onAttach,
                        onRemoveAttachment = onRemoveAttachment,
                        autoAcceptPermissions = autoAcceptPermissions,
                        supportsPermissions = supportsPermissions,
                        claudePermissionMode = claudePermissionMode,
                        onSelectClaudePermissionMode = onSelectClaudePermissionMode,
                        antigravityPermissionMode = antigravityPermissionMode,
                        onSelectAntigravityPermissionMode = onSelectAntigravityPermissionMode,
                        systemPromptPresets = systemPromptPresets,
                        selectedSystemPromptId = selectedSystemPromptId,
                        onSelectSystemPrompt = onSelectSystemPrompt,
                        onToggleAutoAccept = onToggleAutoAccept,
                        sendBehavior = sendBehavior,
                        forcesQueue = forcesQueue,
                        supportsSteering = supportsSteering,
                        enterToSend = enterToSend,
                        contextTokensUsed = state.contextTokensUsed,
                        contextLimit = contextLimit,
                        tokensPerSecond = state.connectionQuality?.tokensPerSecond ?: 0.0,
                        onOpenContextBreakdown = contextActions.onOpen.takeIf { state.contextBreakdownAvailable },
                        showSlashCommands = showSlashCommands,
                        slashCommands = state.slashCommands,
                        slashSkills = state.slashSkills,
                        savedPrompts = offeredPrompts,
                        sideQuestions =
                            ChatSideQuestions.offered(
                                available = state.sideQuestionsAvailable && state.sessionId != null,
                                backendCommands = state.slashCommands,
                                savedPrompts = offeredPrompts,
                            ),
                        onSlashCommandSelect = select@{ suggestion ->
                            val appAction = (suggestion as? SlashSuggestion.App)?.command?.action
                            if (appAction != null && appAction != SlashAction.SIDE_QUESTION) {
                                showSlashCommands = false
                                inputValue = TextFieldValue("")
                                when (appAction) {
                                    SlashAction.NEW_CHAT, SlashAction.CLEAR -> onNewChat()
                                    SlashAction.MODEL -> {
                                        onRefreshCatalog()
                                        showModelPicker = true
                                    }
                                    SlashAction.HELP -> showSlashHelp = true
                                    // The composer opens these pickers itself.
                                    SlashAction.AGENT, SlashAction.ATTACH, SlashAction.SIDE_QUESTION -> Unit
                                }
                                return@select
                            }
                            // A saved prompt expands to its text, left in the composer to send or tweak.
                            // One that takes arguments ($ARGUMENTS, $1...) completes to its command instead,
                            // so the user types the arguments and sending fills them in. Everything else
                            // completes to its command name for the send path to route.
                            val completed =
                                when {
                                    suggestion is SlashSuggestion.Saved && !SlashCommandRegistry.hasPlaceholders(suggestion.prompt.text) ->
                                        suggestion.prompt.text
                                    else -> suggestion.name + " "
                                }
                            inputValue = TextFieldValue(completed, TextRange(completed.length))
                            showSlashCommands = false
                        },
                        linkedIssues = linkedIssues,
                        onUseIssue = { thread ->
                            val prompt = IssuePrompt.build(thread, issuePromptLabels(context))
                            val replaced = IssuePrompt.replaceLink(inputValue.text, thread.ref, prompt)
                            inputValue = TextFieldValue(replaced, TextRange(replaced.length))
                        },
                        pullRequests = state.pullRequests,
                        onOpenUrl = onOpenUrl,
                        onDismissPullRequest = onDismissPullRequest,
                        // The composer thumbnails render the ViewModel's previews directly: a local
                        // copy of the list drifted out of step with the attachments it stood for, so a
                        // removal could drop the wrong image or leave a thumbnail with nothing behind it.
                        attachedImages = state.imagePreviews,
                        onRemoveImage = { previewIndex ->
                            attachmentIndexForPreview(state.attachments, previewIndex)?.let(onRemoveAttachment)
                        },
                        onCameraLaunch = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED
                            ) {
                                cameraLauncher.launch(null)
                            } else {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        onGalleryLaunch = {
                            galleryLauncher.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        },
                        onPasteImage = {
                            val clip = context.primaryClipOrNull()
                            coroutineScope.launch {
                                val uris = clip?.imageUris(context.contentResolver).orEmpty()
                                if (uris.isEmpty()) showAttachFailure() else attachImageUris(uris)
                            }
                        },
                        onReceiveImageContent = { clip, permissionAnchor ->
                            // The keyboard delivered the image itself; the same import path as a
                            // clipboard paste, only the clip's origin differs.
                            coroutineScope.launch {
                                attachDeliveredImages(clip, permissionAnchor)
                            }
                        },
                        rateLimit = rateLimit,
                        selectedModelId = selectedModelId,
                        supportsRateLimits = supportsRateLimits,
                        rateLimitsRefreshing = rateLimitsRefreshing,
                        onRateLimitClick = { showRateLimitSheet = true },
                    )
                }
            }
        }

        if (showSidePanel) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.32f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { showSidePanel = false },
            )
        }

        AnimatedVisibility(
            visible = showSidePanel,
            enter = slideInHorizontally(initialOffsetX = { it }),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            SessionToolsPanel(
                state =
                    sessionTools.copy(
                        usage = state.sessionUsage,
                        processes = supervised,
                        context = SessionContextFill.of(state.contextTokensUsed, contextLimit),
                        artifactCount = panelArtifactCount,
                    ),
                actions = sessionToolsActions,
                onClose = { showSidePanel = false },
                chatActions =
                    SessionToolsChatActions(
                        onOpenContextBreakdown = contextActions.onOpen.takeIf { state.contextBreakdownAvailable },
                        // Like the context sheet: only where the agent compacts on request, and not mid-turn.
                        onCompact = contextActions.onCompact.takeIf { state.compactAvailable && !state.isRunning },
                        onOpenArtifacts = { showArtifacts = true },
                        onOpenTranscript =
                            transcriptToAgent.editing?.takeIf { state.sessionId != null && shownMessages.isNotEmpty() }?.let { editing ->
                                {
                                    val chat = transcriptChat()
                                    transcriptDraft = null
                                    editorChat = chat
                                    editorMessages = shownMessages
                                    showTranscriptEditor = true
                                    editing.load(chat, shownMessages) { draft ->
                                        if (editorChat != chat || latestSessionId != chat.sessionId) return@load
                                        if (draft == null) showTranscriptEditor = false else transcriptDraft = draft
                                    }
                                }
                            },
                    ),
            )
        }
    }

    if (showRateLimitSheet) {
        RateLimitDetailSheet(
            backendName = state.backendName,
            rateLimit = rateLimit,
            selectedModelId = selectedModelId,
            canRefresh = canRefreshRateLimits,
            refreshing = rateLimitsRefreshing,
            onRefresh = onRefreshRateLimits,
            onDismiss = { showRateLimitSheet = false },
        )
    }

    if (showSlashHelp) {
        SlashHelpDialog(onDismiss = { showSlashHelp = false })
    }
    if (showModelPicker) {
        ModelAndRuntimePickerSheet(
            runtimeTargets = runtimeTargets,
            selectedRuntimeId = selectedRuntimeId,
            onSelectRuntime = onSelectRuntime,
            providers = providers,
            selectedProviderId = selectedProviderId,
            selectedModelId = selectedModelId,
            onSelectModel = { providerId, modelId ->
                onSelectModel(providerId, modelId)
                showModelPicker = false
            },
            favoriteModelKeys = favoriteModelKeys,
            recentModelKeys = recentModelKeys,
            hiddenModelKeys = hiddenModelKeys,
            onToggleFavorite = onToggleFavorite,
            midConversation = state.messages.isNotEmpty(),
            onConnectProvider =
                onOpenProviderSettings?.let { open ->
                    {
                        showModelPicker = false
                        open()
                    }
                },
            onDismiss = { showModelPicker = false },
        )
    }

    activityGroupId?.let { groupId ->
        val parts = activityParts(timelineEntries, groupId)
        if (parts.isNotEmpty()) {
            AssistantActivitySheet(
                parts = parts,
                autoExpandReasoning = autoExpandReasoning,
                onDismiss = { activityGroupId = null },
                onOpenDiff = onOpenPatchDiff,
                onOpenSubagent = { meta ->
                    activityGroupId = null
                    onOpenSubagent(meta)
                },
            )
        }
    }

    state.patchDiff?.let { patchDiff ->
        ChatDiffDialog(state = patchDiff, onDismiss = onDismissPatchDiff, onSendReview = onSendReview)
    }

    if (showArtifacts) {
        ArtifactsSheet(
            artifacts = artifacts,
            onOpenFile = { artifact ->
                showArtifacts = false
                onOpenArtifact(artifact)
            },
            onOpenServer = { url ->
                showArtifacts = false
                onOpenLocalUrl?.invoke(url)
            },
            onDismiss = { showArtifacts = false },
        )
    }

    state.artifactPreview?.let { preview ->
        ArtifactPreviewDialog(state = preview, onDismiss = onDismissArtifact)
    }

    renaming?.let { (sessionId, title) ->
        RenameChatDialog(
            currentTitle = title,
            onDismiss = { renaming = null },
            onRename = { newTitle ->
                renaming = null
                onRenameChat(sessionId, newTitle)
            },
        )
    }

    confirmingDelete?.let { sessionId ->
        AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text(stringResource(R.string.delete_session_title)) },
            text = { Text(stringResource(R.string.chat_delete_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingDelete = null
                        onDeleteChat(sessionId)
                    },
                    modifier = Modifier.testTag("chat-delete-confirm"),
                ) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDelete = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    restoreTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            icon = { Icon(Icons.Default.History, contentDescription = null) },
            title = { Text(stringResource(R.string.restore_files_confirm_title)) },
            text = { Text(stringResource(R.string.restore_files_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onRestoreFiles(target.id)
                    restoreTarget = null
                }) { Text(stringResource(R.string.restore_files_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { restoreTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    rewindTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { rewindTarget = null },
            icon = { Icon(Icons.Default.History, contentDescription = null) },
            title = { Text(stringResource(R.string.rewind_confirm_title)) },
            text = { Text(stringResource(R.string.rewind_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onRewind(target.id)
                    rewindTarget = null
                }) { Text(stringResource(R.string.rewind_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { rewindTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    replyDetailsShown?.let { details ->
        ReplyDetailsSheet(details = details, onDismiss = { replyDetailsShown = null })
    }

    retryAsking?.let { reply ->
        val promptId = reply.promptMessageId
        RetryRestoreDialog(
            onRestoreAndRetry = {
                retryAsking = null
                promptId?.let { onRetryReply(it, true) }
            },
            onRetryAsIs = {
                retryAsking = null
                promptId?.let { onRetryReply(it, false) }
            },
            onDismiss = { retryAsking = null },
        )
    }

    showActionSheet?.let { target ->
        val forkAllowed = canForkSessions && !state.isReadOnly
        val forkIdle = forkAllowed && !state.isRunning
        val forkCarried = isCarriedMessageId(target.id)
        ModalBottomSheet(onDismissRequest = { showActionSheet = null }) {
            Column(modifier = Modifier.padding(bottom = 32.dp)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy)) },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(target.text))
                        showActionSheet = null
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_copy_markdown)) },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(target.text))
                        showActionSheet = null
                    },
                )
                if (forkIdle && !forkCarried) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_fork_session)) },
                        onClick = {
                            onForkSession(target.id)
                            haptics.perform(HapticEvent.TICK)
                            showActionSheet = null
                        },
                    )
                }
                if (target.canEdit && !state.isReadOnly) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_edit_message)) },
                        onClick = {
                            onEditLastMessage()
                            showActionSheet = null
                        },
                    )
                }
                if (target.canRewind) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_rewind)) },
                        leadingIcon = { Icon(Icons.Default.History, contentDescription = null) },
                        onClick = {
                            rewindTarget = target
                            showActionSheet = null
                        },
                    )
                }
                if (target.canRestoreFiles) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_restore_files)) },
                        leadingIcon = { Icon(Icons.Default.History, contentDescription = null) },
                        onClick = {
                            restoreTarget = target
                            showActionSheet = null
                        },
                    )
                }
                if (target.canDelete && !state.isReadOnly) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.action_delete_from_here),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            deleteFromTarget = target
                            showActionSheet = null
                        },
                    )
                }
            }
        }
    }

    if (state.compactionQuestion != null) {
        AlertDialog(
            onDismissRequest = onDismissCompactionQuestion,
            title = { Text(stringResource(R.string.compaction_question_title)) },
            text = { Text(stringResource(R.string.compaction_question_body)) },
            confirmButton = {
                TextButton(onClick = { onAnswerCompactionQuestion(true) }) {
                    Text(stringResource(R.string.compaction_question_compact))
                }
            },
            dismissButton = {
                TextButton(onClick = { onAnswerCompactionQuestion(false) }) {
                    Text(stringResource(R.string.compaction_question_send))
                }
            },
        )
    }

    deleteFromTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteFromTarget = null },
            title = { Text(stringResource(R.string.delete_message_from_here_title)) },
            text = { Text(stringResource(R.string.delete_message_from_here_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteMessagesFrom(target.id)
                        deleteFromTarget = null
                    },
                ) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFromTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    val openEditorChat = editorChat
    if (showTranscriptEditor && openEditorChat != null) {
        val editing = transcriptToAgent.editing
        val stillOpen = { editorChat == openEditorChat && latestSessionId == openEditorChat.sessionId }
        TranscriptEditorDialog(
            draft = transcriptDraft,
            onSave = { text ->
                editing?.save(openEditorChat, text) { saved ->
                    // Shown as saved only once it is: a failed write keeps the edit unsaved.
                    if (saved && stillOpen()) transcriptDraft = TranscriptDraft(text, edited = true)
                }
            },
            onReset = {
                val previous = transcriptDraft
                transcriptDraft = null
                editing?.reset(openEditorChat, editorMessages) { draft ->
                    if (stillOpen()) transcriptDraft = draft ?: previous
                }
            },
            onDismiss = {
                showTranscriptEditor = false
                editorChat = null
            },
        )
    }

    selectedImage?.let { source ->
        ChatImageViewerDialog(
            source = source,
            onDismiss = { selectedImage = null },
            onDownload = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    coroutineScope.launch {
                        val saved = saveChatImageToPictures(context, it)
                        android.widget.Toast.makeText(
                            context,
                            if (saved) R.string.image_saved else R.string.image_save_failed,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    pendingSaveUrl = it.url
                    pendingSaveMime = it.mime
                    pendingSaveFilename = it.filename
                    imageSaveLauncher.launch(safeImageFilename(it))
                }
            },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun ChatHomeScreenEmptyPreview() {
    AndCodeTheme {
        ChatHomeScreen(
            state = ChatUiState(backendName = "OpenCode · 1.0.0", isConnected = true),
            providers = emptyList(),
            agents = emptyList(),
            selectedProviderId = null,
            selectedModelId = null,
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            onSelectRuntime = {},
            onSelectModel = { _, _ -> },
            onSelectAgent = {},
            onSelectQuestionAnswer = { _, _, _ -> },
            onSubmitQuestion = {},
            onSendMessage = {},
            onPermission = { _, _, _ -> },
            onAbort = {},
            onMic = {},
            onNewChat = {},
            onOpenLocalSetup = {},
            onOpenRemoteSetup = {},
            onOpenDrawer = {},
        )
    }
}

// The model and level the Codex previews show, named once: DeepSource reports a string literal that
// occurs three times in one file.
private const val PREVIEW_CODEX_PROVIDER = "openai"
private const val PREVIEW_CODEX_MODEL = "gpt-6-astra"
private const val PREVIEW_CODEX_LEVEL = "ultra"

/**
 * A Codex model with the full effort range and its fast tier switched on, at phone width, to check
 * that the effort and Fast chips sit side by side and the row still fits.
 */
@Preview(showBackground = true, widthDp = 360)
@Composable
private fun ChatHomeScreenCodexFastPreview() {
    val efforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
    AndCodeTheme {
        ChatHomeScreen(
            state =
                ChatUiState(
                    backendName = "Codex",
                    isConnected = true,
                    selectedProviderId = PREVIEW_CODEX_PROVIDER,
                    selectedModelId = PREVIEW_CODEX_MODEL,
                    selectedVariant = PREVIEW_CODEX_LEVEL,
                    effort = SessionEffort(PREVIEW_CODEX_PROVIDER, PREVIEW_CODEX_MODEL, PREVIEW_CODEX_LEVEL),
                    fastModeAvailable = true,
                    fastModeEnabled = true,
                    fastModeDescription = "1.5x speed, increased usage",
                ),
            providers =
                listOf(
                    OpenCodeProvider(
                        id = PREVIEW_CODEX_PROVIDER,
                        name = "OpenAI (Codex)",
                        models =
                            mapOf(
                                PREVIEW_CODEX_MODEL to
                                    OpenCodeModel(
                                        id = PREVIEW_CODEX_MODEL,
                                        providerId = PREVIEW_CODEX_PROVIDER,
                                        name = "GPT-6-Astra",
                                        variants = efforts.associateWith { JsonPrimitive(it) },
                                    ),
                            ),
                    ),
                ),
            agents = emptyList(),
            selectedProviderId = PREVIEW_CODEX_PROVIDER,
            selectedModelId = PREVIEW_CODEX_MODEL,
            selectedAgentId = null,
            runtimeTargets = emptyList(),
            selectedRuntimeId = null,
            onSelectRuntime = {},
            onSelectModel = { _, _ -> },
            onSelectAgent = {},
            onSelectQuestionAnswer = { _, _, _ -> },
            onSubmitQuestion = {},
            onSendMessage = {},
            onPermission = { _, _, _ -> },
            onAbort = {},
            onMic = {},
            onNewChat = {},
            onOpenLocalSetup = {},
            onOpenRemoteSetup = {},
            onOpenDrawer = {},
        )
    }
}

/** "Thinking" only while nothing more specific explains the wait: a stall, a retry, or a run activity. */
private fun ChatUiState.showsThinkingChip(): Boolean = isThinking && stall == null && retry == null && runActivity == null

/** The composer's text once an edit draft is handed back; see the editDraft effect in [ChatHomeScreen]. */
internal fun editedInput(
    input: TextFieldValue,
    draft: String,
    joins: Boolean,
    rewound: Boolean,
): TextFieldValue {
    val text =
        when {
            input.text.isBlank() -> draft
            joins -> input.text.trimEnd() + "\n\n" + draft
            rewound -> return input
            else -> draft
        }
    return TextFieldValue(text, TextRange(text.length))
}
