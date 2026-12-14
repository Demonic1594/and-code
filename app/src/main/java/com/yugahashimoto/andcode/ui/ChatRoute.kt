package com.yugahashimoto.andcode.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.UrlLauncher
import com.yugahashimoto.andcode.data.settings.AppPreferences
import com.yugahashimoto.andcode.feature.activity.ActivityUiState
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.feature.chat.ChatHomeScreen
import com.yugahashimoto.andcode.feature.chat.ChatUiState
import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import com.yugahashimoto.andcode.feature.chat.ContextBreakdownActions
import com.yugahashimoto.andcode.feature.chat.FileMentionsUi
import com.yugahashimoto.andcode.feature.chat.LocalFileMentions
import com.yugahashimoto.andcode.feature.chat.LocalSupervisedProcesses
import com.yugahashimoto.andcode.feature.chat.QueuedPromptActions
import com.yugahashimoto.andcode.feature.chat.SessionToolsActions
import com.yugahashimoto.andcode.feature.chat.SessionToolsUiState
import com.yugahashimoto.andcode.feature.chat.SubagentInfo
import com.yugahashimoto.andcode.feature.chat.chatTranscriptMarkdown
import com.yugahashimoto.andcode.feature.chat.forkPromptLabels
import com.yugahashimoto.andcode.feature.chat.inlineTranscript
import com.yugahashimoto.andcode.feature.chat.transcriptLabels
import com.yugahashimoto.andcode.feature.chat.writeChatTranscript
import com.yugahashimoto.andcode.feature.git.GitClient
import com.yugahashimoto.andcode.feature.git.gitHubRepositoryUrl
import com.yugahashimoto.andcode.feature.settings.SettingsUiState
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspaceUiState
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.AntigravityControllerState
import com.yugahashimoto.andcode.startup.LOCAL_RUNTIME_ID
import com.yugahashimoto.andcode.ui.lock.LocalSendGate
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ANDROID_SETUP
import com.yugahashimoto.andcode.ui.navigation.ROUTE_REMOTE_CONNECTION
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_AGENT_CODEX
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_MCP_CLAUDE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_PROVIDERS
import com.yugahashimoto.andcode.ui.navigation.guestBrowserRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

// The chat screen's route: what it shows from the app's state, the effects that belong to it (a
// chat or handoff waiting to be opened, pull request badges kept fresh, the repository link) and
// where its actions lead. AndCodeApp keeps the state and hands it over on each composition.
@Composable
internal fun ChatRoute(
    deps: ChatRouteDeps,
    state: ChatRouteState,
    fallbackProviderId: String?,
    fallbackModelId: String?,
    waiting: ChatRouteWaiting,
    actions: ChatRouteActions,
    preview: ChatPreviewProps = ChatPreviewProps(),
    tools: ChatToolsProps = ChatToolsProps(),
) {
    val context = LocalContext.current
    val sendGate = LocalSendGate.current
    val app = deps.app
    val navController = deps.navController
    val chatViewModel = deps.chatViewModel
    val settingsViewModel = deps.settingsViewModel
    val workspaceViewModel = deps.workspaceViewModel
    val repositoryGit = deps.repositoryGit
    val chatState = state.chat
    val settingsState = state.settings
    val workspaceState = state.workspace
    val antigravityState = state.antigravity
    val activityState = state.activity
    val preferences = state.preferences
    val selectedRuntime = state.runtime
    val runtimeTargets = state.runtimeTargets
    // Keyed on the runtime too: a deep link that also switches the runtime must run
    // against the view model of the new runtime, not the previous one's. While no
    // runtime is selected yet (cold start) the chat backend does not exist and
    // openSession would silently no-op — wait for one instead of dropping the request.
    LaunchedEffect(waiting.session, selectedRuntime?.id) {
        val pending = waiting.session ?: return@LaunchedEffect
        if (selectedRuntime == null) return@LaunchedEffect
        // The folder the list already knows, so a Claude or Codex chat resumes in its own project
        // rather than whichever one the composer last picked.
        val knownDirectory =
            app.catalogRepository.allSessions.value
                .firstOrNull { it.session.id == pending.first }
                ?.session
                ?.directory
        chatViewModel.openSession(pending.first, pending.second, directory = knownDirectory)
        waiting.clearSession()
    }
    LaunchedEffect(waiting.handoffPrompt, selectedRuntime?.id, waiting.handoffReady) {
        val pending = waiting.handoffPrompt
        if (pending != null && waiting.handoffReady && selectedRuntime?.id == pending.first) {
            waiting.takeHandoff()
            // Consumed now, whatever the unlock does: a cancelled unlock drops the
            // handoff rather than leave it to fire into whichever chat is open the
            // next time the model sheet closes. Like any send, it asks for the
            // unlock when the settings say so.
            sendGate { chatViewModel.sendMessage(pending.second) }
        }
    }
    // A pull request is usually merged or closed on GitHub, not from here, so the
    // badges are refreshed while the chat is on screen. The repository decides what
    // is actually stale, so this only costs a request when something can change.
    // repeatOnLifecycle stops the loop the instant the app leaves STARTED (backed
    // out to another app, screen off) and restarts it fresh on return, rather than
    // polling GitHub for badges nobody can see.
    if (chatState.pullRequests.isNotEmpty()) {
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(lifecycleOwner) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(ChatRouteTiming.PULL_REQUEST_REFRESH_INTERVAL_MS)
                    chatViewModel.refreshPullRequests()
                }
            }
        }
    }
    // The chat's GitHub repository, for the ⋮ menu: only an on-device runtime has a
    // shell to read the origin through. An open chat uses only its own folder (until
    // that is known nothing shows, rather than another project's link); a new chat
    // the project it is about to start in. Read each time, so a remote changed in
    // the terminal shows up.
    val repositoryDirectory =
        (if (chatState.sessionId != null) chatState.sessionDirectory else chatState.selectedWorkspacePath)
            ?.takeIf { selectedRuntime?.kind == com.yugahashimoto.andcode.runtime.BackendKind.LOCAL }
    val repositoryUrl by produceState<String?>(null, selectedRuntime?.id, repositoryDirectory) {
        // produceState keeps its value across key changes: clear it first, so
        // the previous chat's link never shows while this one is looked up.
        value = null
        val directory = repositoryDirectory ?: return@produceState
        // Starting the shell can throw; a failure only hides the item.
        val origin =
            try {
                repositoryGit.originUrl(directory)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
        origin.onSuccess { remote -> value = gitHubRepositoryUrl(remote) }
    }
    // The subscription's usage limits, for the ring beside the composer. Fetched once when the
    // runtime has none yet; the ring's sheet refreshes on demand.
    val activeRateLimitFlow =
        remember(selectedRuntime?.id) {
            selectedRuntime?.rateLimits ?: MutableStateFlow(null)
        }
    val activeRateLimit by activeRateLimitFlow.collectAsState()
    var rateLimitsRefreshing by remember(selectedRuntime?.id) { mutableStateOf(false) }
    LaunchedEffect(selectedRuntime?.id) {
        val target = selectedRuntime ?: return@LaunchedEffect
        if (!target.canRefreshRateLimits || target.rateLimits.value != null) return@LaunchedEffect
        rateLimitsRefreshing = true
        try {
            target.refreshRateLimits()
        } finally {
            rateLimitsRefreshing = false
        }
    }
    val sendBehavior by chatViewModel.sendBehavior.collectAsState()
    val mentionFiles by chatViewModel.fileMentions.results.collectAsState()
    val supervised by app.processSupervisor.processes.collectAsState()
    CompositionLocalProvider(
        LocalFileMentions provides FileMentionsUi(mentionFiles, chatViewModel.fileMentions::query),
        LocalSupervisedProcesses provides supervised,
    ) {
        ChatHomeScreen(
            repositoryUrl = repositoryUrl,
            previewState = preview.state,
            previewsAvailable = preview.available,
            previewTargets = preview.targets,
            isForeground = preview.isForeground,
            previewWorkspaceDir = preview.workspaceDir,
            onPreviewRequested = preview.actions.onRequested,
            onPreviewMinimize = preview.actions.onMinimize,
            onPreviewRestore = preview.actions.onRestore,
            onExpandPreview = preview.actions.onExpand,
            onClosePreview = preview.actions.onClose,
            issueLookup = app.githubApi::getIssueThread,
            // No runtime given: the lifecycle looks the chat's owner up, so a runtime switched while
            // the dialog was open cannot pair this chat with another agent.
            onRenameChat = { id, title -> actions.onRenameChat(id, null, title) },
            onArchiveChat = actions.onArchiveChat,
            onDeleteChat = actions.onDeleteChat,
            onDismissSideQuestion = chatViewModel::dismissSideQuestion,
            findRequest = waiting.findRequest,
            onFindRequestConsumed = waiting.clearFindRequest,
            state = chatState,
            providers = settingsState.providers,
            agents = settingsState.agents,
            agentsLoading = settingsState.agentsLoading,
            selectedProviderId = chatState.selectedProviderId ?: fallbackProviderId,
            selectedModelId = chatState.selectedModelId ?: fallbackModelId,
            selectedAgentId = chatState.selectedAgentId ?: settingsState.agentId,
            runtimeTargets = runtimeTargets,
            selectedRuntimeId = selectedRuntime?.id,
            claudePermissionMode =
                workspaceState.claude
                    .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                    ?.permissionMode,
            supportsPermissions = selectedRuntime?.capabilities?.permissions != false,
            onSelectClaudePermissionMode = { mode ->
                workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
            },
            // Only Claude Code can carry one: its CLI takes --append-system-prompt,
            // while agy has no equivalent flag, so the chip stays off elsewhere
            // rather than offering a control that would do nothing.
            systemPromptPresets =
                workspaceState.claude
                    .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                    ?.systemPromptPresets
                    .orEmpty(),
            // The open chat's own preset, not the default new chats get: a session
            // keeps what it was created with, so naming the default here would show
            // a preset the send path is not going to use. Resolved off state rather
            // than by asking the backend, so a switch moves the chip on the tap
            // instead of on whatever recomposes next. A chat with no session yet
            // answers from its own draft, which is where its choice lives until the
            // first message creates the session to record it on.
            selectedSystemPromptId =
                workspaceState.claude
                    .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE }
                    ?.let { claude ->
                        // Presence of the draft decides, not its id: choosing None
                        // for this chat is a draft whose id is null, and an elvis
                        // here would read that as "no draft" and show the default
                        // while the first turn sent no prompt at all.
                        val draft = chatState.draftSystemPrompt
                        if (draft != null) draft.id else claude.systemPromptIdFor(chatState.sessionId)
                    },
            onSelectSystemPrompt = chatViewModel::selectSystemPrompt,
            // The mode settings shows, so the chip is not left naming whatever agent id
            // another runtime last remembered - see AntigravityTarget.listAgents.
            antigravityPermissionMode =
                antigravityState
                    .takeIf { selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.ANTIGRAVITY }
                    ?.permissionMode,
            onSelectAntigravityPermissionMode = { mode ->
                app.antigravityController.setPermissionMode(mode, chatState.sessionId)
            },
            onModelPickerClosed = waiting.markHandoffReady,
            onSelectRuntime = { id ->
                if (id != selectedRuntime?.id) {
                    if (chatState.messages.isNotEmpty()) {
                        actions.onHandoff(id)
                    } else {
                        app.selectRuntime(id)
                    }
                } else if (id == LOCAL_RUNTIME_ID) {
                    // A stopped local server is started again by choosing it.
                    app.selectRuntime(id)
                }
            },
            onOpenProviderSettings = {
                // OpenCode's provider list cannot connect Codex: its sign-in lives on
                // Codex's own settings screen.
                val codexSelected = selectedRuntime?.agent == com.yugahashimoto.andcode.runtime.LocalAgent.CODEX
                navController.navigate(if (codexSelected) ROUTE_SETTINGS_AGENT_CODEX else ROUTE_SETTINGS_PROVIDERS)
            },
            onSelectModel = settingsViewModel::selectModel,
            onSelectAgent = settingsViewModel::selectAgent,
            onRefreshAgents = app.catalogRepository::refreshAgents,
            selectedVariant = chatState.selectedVariant,
            onSelectVariant = chatViewModel::selectVariant,
            onToggleFastMode = chatViewModel::setFastMode,
            onToggleUltracode = chatViewModel::setUltracode,
            onToggleWorktree = chatViewModel::setWorktreeEnabled,
            onAttach = actions.onAttach,
            // The transcript goes the way a picked file does: a copy in the chat's workspace on this
            // phone, text for a remote runtime. Built and written off the main thread: with every
            // tool result in it, a long chat runs to megabytes.
            onGiveTranscript = { title, messages ->
                actions.importScope.launch {
                    val local = selectedRuntime?.kind == com.yugahashimoto.andcode.runtime.BackendKind.LOCAL
                    runCatching {
                        val uri =
                            withContext(Dispatchers.IO) {
                                val markdown = chatTranscriptMarkdown(title, messages, transcriptLabels(context))
                                val sent =
                                    if (local) {
                                        markdown
                                    } else {
                                        inlineTranscript(
                                            markdown,
                                            context.getString(com.yugahashimoto.andcode.R.string.transcript_start_left_out),
                                        )
                                    }
                                writeChatTranscript(context, title, sent)
                            }
                        importComposerAttachments(
                            context = context,
                            uris = listOf(uri),
                            workspacePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                            localRuntime = local,
                            agent = selectedRuntime?.agent,
                        )
                    }.onSuccess { outcome ->
                        outcome.ready.forEach { chatViewModel.addAttachment(it.attachment) }
                        val said =
                            if (outcome.ready.isEmpty()) {
                                com.yugahashimoto.andcode.R.string.attachment_load_failed
                            } else {
                                com.yugahashimoto.andcode.R.string.chat_transcript_attached
                            }
                        android.widget.Toast.makeText(context, said, android.widget.Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        android.widget.Toast.makeText(
                            context,
                            com.yugahashimoto.andcode.R.string.attachment_load_failed,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onRemoveAttachment = chatViewModel::removeAttachment,
            onImageAttachment = { bitmap ->
                actions.importScope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val importer = com.yugahashimoto.andcode.runtime.local.AttachmentImporter(context)
                            val attachment = importer.import(bitmap)
                            // Gallery, camera and pasted images land in the workspace too, like
                            // picked files, so the agent can open them by path and a text-only
                            // model still gets them (upstream #659).
                            val runtimeWorkspaceRoot = java.io.File(context.filesDir, "runtime/workspace")
                            val directory =
                                if (selectedRuntime?.kind == com.yugahashimoto.andcode.runtime.BackendKind.LOCAL) {
                                    com.yugahashimoto.andcode.runtime.local.AttachmentSupport.localAttachmentDirectory(
                                        chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                                        runtimeWorkspaceRoot,
                                    )
                                } else {
                                    null
                                }
                            val guestPath =
                                directory
                                    ?.let { runCatching { importer.writeToWorkspace(attachment, it, runtimeWorkspaceRoot) }.getOrNull() }
                                    ?.let {
                                        com.yugahashimoto.andcode.runtime.local.AttachmentSupport
                                            .guestWorkspacePath(it, runtimeWorkspaceRoot)
                                    }
                            attachment.copy(workspacePath = guestPath)
                        }
                    }.onSuccess { attachment ->
                        chatViewModel.addImageAttachment(
                            attachment,
                            com.yugahashimoto.andcode.feature.chat.composerPreviewOf(bitmap),
                        )
                    }
                }
            },
            favoriteModelKeys = settingsState.favoriteModelKeys,
            recentModelKeys = settingsState.recentModelKeys,
            hiddenModelKeys =
                settingsState.hiddenModelKeys.takeIf {
                    selectedRuntime?.capabilities?.providerModelList == true
                }.orEmpty(),
            onToggleFavorite = settingsViewModel::toggleFavoriteModel,
            onSelectQuestionAnswer = chatViewModel::selectQuestionAnswer,
            onSubmitQuestion = chatViewModel::submitQuestion,
            onCancelQuestion = chatViewModel::cancelQuestion,
            onDismissQuestion = chatViewModel::dismissQuestion,
            onDismissTodoBar = chatViewModel::dismissTodoBar,
            onDismissPullRequest = chatViewModel::dismissPullRequest,
            autoAcceptPermissions = settingsState.autoAcceptPermissions,
            onToggleAutoAccept = settingsViewModel::setAutoAcceptPermissions,
            sendBehavior = sendBehavior,
            forcesQueue = selectedRuntime?.capabilities?.forcesQueue == true,
            supportsSteering = selectedRuntime?.capabilities?.supportsSteering == true,
            enterToSend = preferences.enterToSend,
            autoExpandReasoning = preferences.autoExpandReasoning,
            onSendMessage = { text ->
                // A dictation still running would type into the composer the send just cleared.
                actions.onStopVoice()
                chatViewModel.sendMessage(text)
            },
            onSendReview = { review, sent ->
                sendGate {
                    chatViewModel.sendReview(review)
                    sent()
                }
            },
            canEditMessages = selectedRuntime?.capabilities?.editMessages == true,
            canRewind = selectedRuntime?.capabilities?.checkpoints == true,
            onRewind = chatViewModel::rewindTo,
            onUndoRewind = chatViewModel::undoRewind,
            canRestoreFiles = chatViewModel::canRestoreFiles,
            onRestoreFiles = chatViewModel::restoreFilesTo,
            // A retry sends a message, so it asks for the same unlock as the composer.
            onRetryReply = { promptId, restoreFilesFirst ->
                sendGate { chatViewModel.retryReply(promptId, restoreFilesFirst) }
            },
            onUndoFileRestore = chatViewModel::undoFileRestore,
            onDismissFileRestore = chatViewModel::dismissFileRestore,
            onEditLastMessage = {
                // The edit hands the old prompt to the composer, which a running dictation would
                // overwrite.
                actions.onStopVoice()
                chatViewModel.editLastUserMessage()
            },
            canForkSessions = selectedRuntime != null,
            onForkSession = { messageId ->
                actions.onStopVoice()
                chatViewModel.forkSessionAt(messageId, forkPromptLabels(context))
            },
            onEditDraftConsumed = chatViewModel::consumeEditDraft,
            queueActions =
                QueuedPromptActions(
                    onSendNow = chatViewModel::sendQueuedPromptNow,
                    onEdit = chatViewModel::editQueuedPrompt,
                    onRemove = chatViewModel::removeQueuedPrompt,
                ),
            contextActions =
                ContextBreakdownActions(
                    onOpen = chatViewModel::showContextBreakdown,
                    onDismiss = chatViewModel::hideContextBreakdown,
                    onCompact = chatViewModel::compactContext,
                    onManageMcp = {
                        chatViewModel.hideContextBreakdown()
                        navController.navigate(ROUTE_SETTINGS_MCP_CLAUDE)
                    },
                ),
            onPermission = chatViewModel::respondToPermission,
            onAllowMcpServer = chatViewModel::allowMcpServer,
            onAbort = chatViewModel::abort,
            onRecheckStall = chatViewModel::checkForStall,
            onRetryReconnect = chatViewModel::retryReconnect,
            onRetryHistoryLoad = chatViewModel::retryHistoryLoad,
            rateLimit = activeRateLimit,
            supportsRateLimits = selectedRuntime?.supportsRateLimits == true,
            canRefreshRateLimits = selectedRuntime?.canRefreshRateLimits == true,
            rateLimitsRefreshing = rateLimitsRefreshing,
            onRefreshRateLimits = {
                val target = selectedRuntime
                if (target != null && target.canRefreshRateLimits && !rateLimitsRefreshing) {
                    actions.importScope.launch {
                        rateLimitsRefreshing = true
                        try {
                            target.refreshRateLimits()
                        } finally {
                            rateLimitsRefreshing = false
                        }
                    }
                }
            },
            workspaces = workspaceState.workspaces,
            onSelectWorkspace = chatViewModel::selectWorkspace,
            onMic = actions.onMic,
            onNewChat = {
                waiting.clearSession()
                chatViewModel.newSession()
            },
            onOpenLocalSetup = {
                navController.navigate(ROUTE_ANDROID_SETUP) { launchSingleTop = true }
            },
            onOpenRemoteSetup = {
                navController.navigate(ROUTE_REMOTE_CONNECTION) { launchSingleTop = true }
            },
            onRefreshCatalog = app.catalogRepository::refreshProvidersOnly,
            onOpenDrawer = {
                app.catalogRepository.refreshSessionsOnly()
                actions.onOpenDrawer()
            },
            subagents = state.subagents,
            onSubagentClick = { childSessionId ->
                val childSession = activityState.sessions.firstOrNull { it.id == childSessionId }
                app.activityRepository.markSessionRead(childSessionId)
                // The chat this was opened from is the way back, so open the child
                // directly instead of routing through the waiting session, which would drop
                // the parent.
                waiting.clearSession()
                chatViewModel.openSubagentSession(
                    childSessionId,
                    childSession?.title ?: childSessionId,
                    directory = childSession?.directory,
                )
            },
            onOpenSubagent = { meta ->
                waiting.clearSession()
                chatViewModel.openSubagent(meta)
            },
            onReturnToParentSession = {
                waiting.clearSession()
                chatViewModel.openParentSession()
            },
            onOpenUrl = { url ->
                UrlLauncher.openUrl(context, url)
            },
            onOpenPatchDiff = chatViewModel::openPatchDiff,
            onDismissPatchDiff = chatViewModel::dismissPatchDiff,
            onOpenArtifact = chatViewModel::openArtifact,
            onDismissArtifact = chatViewModel::dismissArtifact,
            onOpenLocalUrl = { url -> navController.navigate(guestBrowserRoute(url)) { launchSingleTop = true } },
            onLoadDraft = { sessionId -> chatViewModel.loadDraft(sessionId)?.text },
            onSaveDraft = { sessionId, text -> chatViewModel.saveDraft(sessionId, text) },
            savedPrompts = preferences.savedPrompts,
            onRefreshRepoPrompts = chatViewModel::refreshRepoPrompts,
            sessionTools = tools.state,
            sessionToolsActions = tools.actions,
        )
    }
}

/** The live preview pinned in the chat: where it is, what can be reopened, and what its controls do. */
internal class ChatPreviewProps(
    val state: PreviewUiState = PreviewUiState.None,
    /** Whether pages on this device can be previewed: only a runtime on this phone serves them. */
    val available: Boolean = true,
    val targets: List<PreviewTarget> = emptyList(),
    val isForeground: Boolean = true,
    val workspaceDir: File? = null,
    val actions: ChatPreviewActions = ChatPreviewActions(),
)

/** What the preview's controls do. */
internal class ChatPreviewActions(
    val onRequested: (PreviewTarget) -> Unit = {},
    val onMinimize: () -> Unit = {},
    val onRestore: () -> Unit = {},
    val onExpand: (PreviewTarget) -> Unit = {},
    val onClose: () -> Unit = {},
)

/** The session tools panel: what it lists for the open chat and what its rows do. */
internal class ChatToolsProps(
    val state: SessionToolsUiState = SessionToolsUiState(),
    val actions: SessionToolsActions = SessionToolsActions(),
)

/** The app objects the chat route works with. */
internal class ChatRouteDeps(
    val app: AndCodeApplication,
    val navController: NavController,
    val chatViewModel: ChatViewModel,
    val settingsViewModel: SettingsViewModel,
    val workspaceViewModel: WorkspaceViewModel,
    val repositoryGit: GitClient,
)

/** The app's state the chat route reads, as of this composition. */
internal class ChatRouteState(
    val chat: ChatUiState,
    val settings: SettingsUiState,
    val workspace: WorkspaceUiState,
    val antigravity: AntigravityControllerState,
    val activity: ActivityUiState,
    val preferences: AppPreferences,
    val runtime: RuntimeTarget?,
    val runtimeTargets: List<RuntimeTarget>,
    val subagents: List<SubagentInfo>,
)

/**
 * What waits for the chat screen (a chat to open, a handoff prompt to send once the model sheet
 * closes, text to find) and how the route marks each one done.
 */
internal class ChatRouteWaiting(
    val session: Pair<String, String>?,
    val handoffPrompt: Pair<String, String>?,
    val handoffReady: Boolean,
    val findRequest: Pair<String, String>?,
    val clearSession: () -> Unit,
    /** The handoff is consumed: neither it nor the readiness that sent it stays behind. */
    val takeHandoff: () -> Unit,
    val markHandoffReady: () -> Unit,
    val clearFindRequest: () -> Unit,
)

/** The chat route's actions that stay in AndCodeApp, which holds their launchers and the drawer. */
internal class ChatRouteActions(
    val onHandoff: (String) -> Unit,
    val onAttach: () -> Unit,
    val onMic: () -> Unit,
    val onOpenDrawer: () -> Unit,
    /** Outlives the route, so an image being imported is not dropped when the chat is left. */
    val importScope: CoroutineScope,
    /** Session id, the runtime that owns it, and the new name. */
    val onRenameChat: (String, String?, String) -> Unit = { _, _, _ -> },
    /** Archives the open chat from its ⋮ menu, by session id, and leaves it once that worked. */
    val onArchiveChat: (String) -> Unit = {},
    /** Deletes the open chat from its ⋮ menu (already confirmed), by session id, and leaves it. */
    val onDeleteChat: (String) -> Unit = {},
    /** Ends a dictation in progress, before something else writes to the composer. */
    val onStopVoice: () -> Unit = {},
)

private object ChatRouteTiming {
    /** How often the open chat asks GitHub whether its pull requests have moved on. */
    const val PULL_REQUEST_REFRESH_INTERVAL_MS = 30_000L
}
