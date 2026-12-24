package com.yugahashimoto.andcode.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.LocalServerUrlOpener
import com.yugahashimoto.andcode.core.UrlLauncher
import com.yugahashimoto.andcode.core.diagnostics.CrashLog
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.core.storage.DeviceStorage
import com.yugahashimoto.andcode.data.settings.AgentChatAccess
import com.yugahashimoto.andcode.data.settings.AgentChatGrantCodec
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.data.settings.BuiltInMcpOptInCatalog
import com.yugahashimoto.andcode.data.settings.DraftRepository
import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.feature.actions.ProjectActionsOverlay
import com.yugahashimoto.andcode.feature.actions.ProjectActionsViewModel
import com.yugahashimoto.andcode.feature.activity.ActivityViewModel
import com.yugahashimoto.andcode.feature.agentchat.AgentChatLimits
import com.yugahashimoto.andcode.feature.androidcontrol.rememberAndroidControlStatus
import com.yugahashimoto.andcode.feature.androidcontrol.shouldShowAndroidControlSetup
import com.yugahashimoto.andcode.feature.assistant.SpeechPermissions
import com.yugahashimoto.andcode.feature.assistant.SpeechRecognizerManager
import com.yugahashimoto.andcode.feature.browser.AgentBrowsingBannerState
import com.yugahashimoto.andcode.feature.browser.BrowserHandoff
import com.yugahashimoto.andcode.feature.browser.LocalAgentBrowsing
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.browser.PreviewUiState
import com.yugahashimoto.andcode.feature.browser.VisibleBrowserRequest
import com.yugahashimoto.andcode.feature.browser.activeWorkspaceHostDirectory
import com.yugahashimoto.andcode.feature.browser.findPreviewEntry
import com.yugahashimoto.andcode.feature.chat.ChatContinuation
import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import com.yugahashimoto.andcode.feature.chat.SessionToolsActions
import com.yugahashimoto.andcode.feature.chat.SessionToolsUiState
import com.yugahashimoto.andcode.feature.chat.SubagentInfo
import com.yugahashimoto.andcode.feature.chat.loopbackPreviewTargets
import com.yugahashimoto.andcode.feature.chat.manageableChatId
import com.yugahashimoto.andcode.feature.chat.reopenablePreviewTargets
import com.yugahashimoto.andcode.feature.chat.runningSessionPreviewTargets
import com.yugahashimoto.andcode.feature.chat.runtimeModelCatalogue
import com.yugahashimoto.andcode.feature.git.GitClient
import com.yugahashimoto.andcode.feature.inbox.InboxViewModel
import com.yugahashimoto.andcode.feature.onboarding.AndroidSetupScreen
import com.yugahashimoto.andcode.feature.onboarding.OnboardingChoiceScreen
import com.yugahashimoto.andcode.feature.schedule.AgentScheduleNotifications
import com.yugahashimoto.andcode.feature.schedule.ScheduleViewModel
import com.yugahashimoto.andcode.feature.settings.AndroidControlSetupSheet
import com.yugahashimoto.andcode.feature.settings.CodexSignInActions
import com.yugahashimoto.andcode.feature.settings.CodexSignInViewModel
import com.yugahashimoto.andcode.feature.settings.DiagnosticsSheet
import com.yugahashimoto.andcode.feature.settings.ProjectInstructions
import com.yugahashimoto.andcode.feature.settings.ProjectPromptFiles
import com.yugahashimoto.andcode.feature.settings.ProjectPromptsState
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.wakeword.WakeWordService
import com.yugahashimoto.andcode.feature.wakeword.WakeWordSettingsPolicy
import com.yugahashimoto.andcode.feature.workspace.ServerChatWorktrees
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeOperationResult
import com.yugahashimoto.andcode.runtime.local.LoopbackDevServerProbe
import com.yugahashimoto.andcode.runtime.local.singleOtherImportedProject
import com.yugahashimoto.andcode.runtime.local.summarizeImportedProjects
import com.yugahashimoto.andcode.startup.LOCAL_RUNTIME_ID
import com.yugahashimoto.andcode.ui.components.LocalHapticsEnabled
import com.yugahashimoto.andcode.ui.navigation.ADB_SETTINGS_ROUTE
import com.yugahashimoto.andcode.ui.navigation.ClaudeSettingsActions
import com.yugahashimoto.andcode.ui.navigation.DRAWER_ROOT_ROUTES
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ANDROID_SETUP
import com.yugahashimoto.andcode.ui.navigation.ROUTE_CHAT
import com.yugahashimoto.andcode.ui.navigation.ROUTE_GIT
import com.yugahashimoto.andcode.ui.navigation.ROUTE_GUEST_BROWSER_AGENT_PAGE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_INBOX
import com.yugahashimoto.andcode.ui.navigation.ROUTE_ONBOARDING
import com.yugahashimoto.andcode.ui.navigation.ROUTE_REMOTE_CONNECTION
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SCHEDULES
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SEARCH
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_PROCESSES
import com.yugahashimoto.andcode.ui.navigation.ROUTE_SETTINGS_PROVIDERS
import com.yugahashimoto.andcode.ui.navigation.ROUTE_USAGE
import com.yugahashimoto.andcode.ui.navigation.ROUTE_WORKSPACES
import com.yugahashimoto.andcode.ui.navigation.WORKSPACE_DETAIL_ROUTE
import com.yugahashimoto.andcode.ui.navigation.activityNavGraph
import com.yugahashimoto.andcode.ui.navigation.codeViewerRoute
import com.yugahashimoto.andcode.ui.navigation.guestBrowserRoute
import com.yugahashimoto.andcode.ui.navigation.scheduleDetailRoute
import com.yugahashimoto.andcode.ui.navigation.scheduleNavGraph
import com.yugahashimoto.andcode.ui.navigation.settingsNavGraph
import com.yugahashimoto.andcode.ui.navigation.terminalRoute
import com.yugahashimoto.andcode.ui.navigation.workspaceNavGraph
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import com.yugahashimoto.andcode.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val NAV_FADE_MS = 180

/** A conversation waiting for the view model keyed to [targetRuntimeId] to pick it up. */
private data class PendingContinuation(
    val targetRuntimeId: String,
    val continuation: ChatContinuation,
)

// The complexity is as it was before this change, which only edits two effects inside; DeepSource
// reports it again on the pull request.
@Composable
fun AndCodeApp( // skipcq: KT-R1006
    onOpenAssistantSettings: () -> Unit,
    assistantActive: Boolean = false,
    appTheme: AppTheme = AppTheme.DARK,
    uiFontSize: Int = 16,
    chatDeepLink: ChatDeepLink? = null,
    onChatDeepLinkConsumed: () -> Unit = {},
    shortcutLink: ShortcutLink? = null,
    onShortcutLinkConsumed: () -> Unit = {},
    /** The activity's snackbar host, for delete/archive confirmations with Undo. */
    snackbarHostState: SnackbarHostState? = null,
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val app = context.applicationContext as AndCodeApplication
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    var pendingSession by remember { mutableStateOf<Pair<String, String>?>(null) }
    // Search across chats: the query the search screen opens with, and the (chat, text) the chat's
    // find bar opens with after a result is tapped.
    var pendingSearchQuery by remember { mutableStateOf("") }
    var pendingFindRequest by remember { mutableStateOf<Pair<String, String>?>(null) }
    // A chat that moves to another agent mid-session hands its transcript to the target runtime's
    // single chat view model through this one-shot seed, which is applied by [ChatViewModel.continueFrom].
    var pendingContinuation by remember { mutableStateOf<PendingContinuation?>(null) }
    val continuityStore = app.sessionContinuity
    var selectedWorkspace by remember { mutableStateOf<WorkspaceRef?>(null) }
    var notificationsEnabled by remember { mutableStateOf(true) }
    var showCloneDialog by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    // The chat preview: gone, the full card, or collapsed to a floating button. The last target is
    // kept after Cancel so the "Preview" chip can restart it without asking the agent again.
    var previewState by remember { mutableStateOf<PreviewUiState>(PreviewUiState.None) }
    var lastPreviewTarget by remember { mutableStateOf<PreviewTarget?>(null) }

    val selectedRuntime by app.runtimeRegistry.selected.collectAsState()
    val turnSnapshots = app.turnSnapshots
    val repositoryGit =
        remember {
            GitClient { command, timeout, window -> app.commandRunner.runShell(command, timeout, window.maxCharacters, window.keepStart) }
        }
    val chatToolsGit = rememberChatToolsGit(repositoryGit)
    val runtimeTargets by app.runtimeRegistry.targets.collectAsState()
    val preferences by app.preferences.state.collectAsState()
    // The and-code-android MCP toggle flips from the settings screen or the built-in opt-in
    // dialog; either way the user just said yes to device control, so that is the moment to walk
    // them through the OS permissions Android only lets them grant themselves.
    var showAndroidControlSetup by rememberSaveable { mutableStateOf(false) }
    var androidControlWasEnabled by remember { mutableStateOf(preferences.androidDeviceControlEnabled) }
    LaunchedEffect(preferences.androidDeviceControlEnabled) {
        val enabled = preferences.androidDeviceControlEnabled
        if (shouldShowAndroidControlSetup(enabled = enabled, wasEnabled = androidControlWasEnabled)) {
            showAndroidControlSetup = true
        }
        androidControlWasEnabled = enabled
    }
    val antigravityState by app.antigravityController.state.collectAsState()
    val codexState by app.codexController.state.collectAsState()
    val codexSignInViewModel: CodexSignInViewModel =
        androidx.lifecycle.viewmodel.compose.viewModel(
            key = "setup-codex-sign-in",
            factory = ViewModelFactory { CodexSignInViewModel(app.codexTarget, onSignedIn = app.codexController::refresh) },
        )
    val codexSignInDialog by codexSignInViewModel.dialog.collectAsState()

    var collapsedSections by remember { mutableStateOf(setOf<String>()) }

    val workspaceViewModel: WorkspaceViewModel =
        viewModel(
            key = "workspaces",
            factory =
                ViewModelFactory {
                    WorkspaceViewModel(
                        app.runtimeRegistry,
                        app.catalogRepository,
                        app.localRuntimeManager,
                        app.localRuntimeController,
                        app.settings,
                        java.io.File(context.filesDir, "runtime/workspace"),
                        incompleteConnectionMessage = context.getString(R.string.connection_info_incomplete),
                        claudeCode = app.claudeCodeController,
                    )
                },
        )
    val workspaceState by workspaceViewModel.state.collectAsState()

    val activityViewModel: ActivityViewModel =
        viewModel(
            key = "activity",
            factory =
                ViewModelFactory {
                    ActivityViewModel(
                        catalog = app.catalogRepository,
                        activity = app.activityRepository,
                    )
                },
        )
    val activityState by activityViewModel.state.collectAsState()

    // App-wide rather than per screen: the drawer shows its counts on every route.
    val inboxViewModel: InboxViewModel =
        viewModel(
            key = "inbox",
            factory =
                ViewModelFactory {
                    InboxViewModel(
                        catalog = app.catalogRepository,
                        activity = app.activityRepository,
                        registry = app.runtimeRegistry,
                        pendingDeletion = app.chatLifecycle.pendingDeletion,
                        onStopped = app.notifications::cancelStalled,
                        // An approval the app raised for a message to another chat is answered by the service behind it.
                        appApprovals = app.appApprovals,
                    )
                },
        )
    val inboxState by inboxViewModel.state.collectAsState()

    val settingsViewModel: SettingsViewModel =
        viewModel(
            key = "settings",
            factory =
                ViewModelFactory {
                    SettingsViewModel(
                        catalog = app.catalogRepository,
                        preferences = app.preferences,
                        credentials = app.providerCredentials,
                        customProviders = app.customProviders,
                        settings = app.settings,
                        registry = app.runtimeRegistry,
                        voskModels = app.voskModels,
                        providerDisconnectRejectedMessage = context.getString(R.string.provider_disconnect_rejected),
                        githubTokenRejectedMessage = context.getString(R.string.github_token_rejected),
                        githubUnreachableMessage = context.getString(R.string.github_unreachable),
                        customProviderInvalidMessage = context.getString(R.string.provider_custom_invalid),
                        customProviderFetchNeedsBaseUrlMessage = context.getString(R.string.provider_custom_fetch_needs_base_url),
                        customProviderFetchEmptyMessage = context.getString(R.string.provider_custom_fetch_empty),
                        customProviderFetchFailedMessage = context.getString(R.string.provider_custom_fetch_failed),
                        providerApiKeyTimeoutMessage = context.getString(R.string.provider_api_key_save_timeout),
                        providerApiKeyRuntimeUnavailableMessage = context.getString(R.string.provider_api_key_runtime_unavailable),
                        awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
                    )
                },
        )
    val settingsState by settingsViewModel.state.collectAsState()

    val scheduleViewModel: ScheduleViewModel =
        viewModel(
            key = "schedules",
            factory =
                ViewModelFactory {
                    ScheduleViewModel(app.scheduleRepository, app.scheduleManager) { scheduleId ->
                        AgentScheduleNotifications.cancel(app, scheduleId)
                    }
                },
        )

    // A crash the user hit while away from a computer is only recoverable from here. Copying is
    // what discards the record; closing the dialog only hides it, and the diagnostics sheet still
    // has it until it has been copied or a later crash replaces it.
    var lastCrash by remember { mutableStateOf(CrashLog.read(context)) }
    lastCrash?.let { report ->
        CrashReportDialog(
            report = report,
            onCopied = {
                CrashLog.clear(context)
                lastCrash = null
            },
            onDismiss = { lastCrash = null },
        )
    }

    // Which chat the user is actually looking at. A run that finishes while they are elsewhere has
    // to stay unread, so this is tracked separately from the chat view model's own session.
    val visibleChatSessionId = remember { mutableStateOf<String?>(null) }

    // A retained chat can drain its queue after the user has selected another runtime.
    val chatRuntimeId = selectedRuntime?.id
    val chatViewModel: ChatViewModel =
        viewModel(
            key = "chat-${selectedRuntime?.id ?: "none"}",
            factory =
                ViewModelFactory {
                    ChatViewModel(
                        backend = selectedRuntime,
                        // A chat's transcript is converted beside the main thread, which a long one froze.
                        // Same wiring as the module in di/ViewModelModule.kt; keep the two in step.
                        transcriptDispatcher = Dispatchers.Default,
                        // Snapshots stand in for checkpoints on an on-device runtime that has none
                        // of its own; legacy OpenCode rewinds through its server instead.
                        turnSnapshots =
                            turnSnapshots.takeIf {
                                selectedRuntime?.kind == BackendKind.LOCAL &&
                                    selectedRuntime?.capabilities?.checkpoints != true
                            },
                        // The app runs git in the guest for a chat on this device; a remote OpenCode
                        // server makes the worktree through its own API instead.
                        worktrees =
                            when (selectedRuntime?.kind) {
                                BackendKind.LOCAL -> app.chatWorktrees
                                BackendKind.REMOTE -> selectedRuntime?.let(::ServerChatWorktrees)
                                null -> null
                            },
                        // Read from the application, not this screen's activity, which the view
                        // model outlives; in the language the app is set to at the time.
                        worktreeFailedMessage = { reason -> AppLanguage.current(app).getString(R.string.chat_worktree_failed, reason) },
                        restoreFailedMessage = context.getString(R.string.restore_files_failed),
                        restoreRefusedMessage = { path ->
                            path?.let { context.getString(R.string.restore_files_refused, it) }
                                ?: context.getString(R.string.restore_files_refused_unknown)
                        },
                        // The toggle owns the whole estimate feature, the chat menu's line included.
                        priceCatalog = {
                            app.priceCatalogRepository.catalog.value.takeIf {
                                app.preferences.state.value.estimateAtListPrices
                            }
                        },
                        continuityStore = continuityStore,
                        effortStore = app.sessionEffort,
                        eventFlow = app.activityRepository.events.forRuntime(chatRuntimeId),
                        shouldAutoAccept = { app.preferences.state.value.autoAcceptPermissions },
                        pendingPermissions = { id -> app.activityRepository.state.value.permissionsFor(chatRuntimeId, id) },
                        onPermissionResolved = app.activityRepository::resolvePermission,
                        // Approvals the app raises itself (an agent asking to message another chat) are
                        // not the runtime's to answer. Keep in step with di/ViewModelModule.kt.
                        appApprovals = app.appApprovals,
                        onQuestionResolved = app.notifications::cancelQuestion,
                        onSessionCreated = app.catalogRepository::refreshSessionsOnly,
                        // Only Claude Code carries a system prompt, so the chat view model holds
                        // the choice and hands it here rather than reaching for that agent itself.
                        onApplySystemPrompt = { sessionId, presetId ->
                            app.claudeCodeController.selectSystemPrompt(presetId, sessionId)
                        },
                        onCodexFastModeChanged = app.preferences::setCodexFastMode,
                        initialCodexFastMode = app.settings.codexFastMode,
                        onClaudeUltracodeChanged = app.preferences::setClaudeUltracode,
                        initialClaudeUltracode = app.settings.claudeUltracode,
                        onThinkingLevelChanged = app.preferences::setThinkingLevel,
                        initialThinkingLevels = app.preferences.state.value.thinkingLevelsByModel,
                        initialSendBehavior = app.preferences.state.value.sendBehavior,
                        // Read live: a history load can finish before the runtime's catalogue has
                        // settled, and null then means "cannot confirm ownership, leave it alone".
                        // Keep in step with di/ViewModelModule.kt.
                        runtimeCatalogue = {
                            runtimeModelCatalogue(
                                catalog = app.catalogRepository.state.value,
                                selectedRuntimeId = app.runtimeRegistry.selected.value?.id,
                                preferences = app.preferences.state.value,
                            )?.let { catalogue ->
                                // What the chat and the picker see of a provider's connection is to agree,
                                // even before the server reports a sign-in or a disconnect of its own.
                                catalogue.copy(
                                    providers = settingsViewModel.chatProviders(catalogue.runtimeId, catalogue.providers),
                                    disconnectedProviderIds = settingsViewModel.disconnectedProviderIds(catalogue.runtimeId),
                                )
                            }
                        },
                        // A chat opened while its run is still in flight must look running, or the
                        // next send is treated as idle and interrupts (kills) that run.
                        isSessionRunning = { id -> id in app.activityRepository.state.value.activeSessionIds },
                        onSessionAborted = { sessionId ->
                            app.activityRepository.markSessionAborted(sessionId)
                            // Stopping the run answers the "this run has gone quiet" notice.
                            app.notifications.cancelStalled(sessionId)
                        },
                        onRunStateChanged = { sessionId, running ->
                            if (running) {
                                app.activityRepository.markSessionRunning(sessionId, chatRuntimeId)
                            } else {
                                // A chat the user is not currently looking at stays unread; the one
                                // on screen has just been read by definition.
                                app.activityRepository.markSessionFinished(
                                    sessionId = sessionId,
                                    unread = visibleChatSessionId.value != sessionId,
                                )
                            }
                        },
                        draftRepo = DraftRepository(context.applicationContext),
                        monitorConnectionQuality = true,
                        resolvedPermissionFlow = app.activityRepository.resolvedPermissions,
                        resolvedQuestionFlow = app.activityRepository.resolvedQuestions,
                        pullRequestStatuses = app.pullRequestStatusRepository,
                        monitorStalls = true,
                        // Every activity event updates this state, so only real transitions of the
                        // stream's own health are forwarded.
                        streamErrorFlow =
                            app.activityRepository.state
                                .map { it.streamError }
                                .distinctUntilChanged(),
                        // Parks the connection probe and stall watchdog while the app is
                        // backgrounded - neither loop's result is visible to anyone until it is
                        // foreground again.
                        awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
                        foreground = app.appForeground.foreground,
                        // Kept in step with di/ViewModelModule.kt.
                        publishFloatingTodoOverlay = true,
                        onFloatingTodoSnapshot = app.floatingTodoOverlay::publish,
                        onFloatingTodoClear = app.floatingTodoOverlay::clear,
                        floatingTodoOverlayEnabledFlow =
                            app.preferences.state.map { it.floatingTodoOverlayEnabled }.distinctUntilChanged(),
                        floatingTodoDismissals = app.floatingTodoOverlay.dismissals,
                        isMeteredNetwork = { com.yugahashimoto.andcode.core.util.isActiveNetworkMetered(app) },
                        videoNotSupportedMessage = context.getString(R.string.error_video_not_supported),
                        historyLoadTimeoutMessage = context.getString(R.string.chat_history_load_timeout),
                        subagentDefaultTitle = context.getString(R.string.subagent_default_type),
                        rewindNothingMessage = context.getString(R.string.rewind_nothing),
                        workspaceAttachmentNoteTemplate = context.getString(R.string.chat_workspace_attachment_note),
                        // Read when shown: a language change recreates this screen but keeps the view model.
                        compactionPolicy = app.preferences::compactionPolicy,
                        compactFailedMessage = AppLanguage.stringResolver(context, R.string.chat_compact_failed),
                        permissionNotAppliedMessage = AppLanguage.stringResolver(context, R.string.permission_response_not_applied),
                        questionAnswerRequiredMessage = AppLanguage.stringResolver(context, R.string.question_answer_required),
                        questionFailedMessage = AppLanguage.stringResolver(context, R.string.question_failed),
                    )
                },
        )
    // The store keeps every per-runtime instance until the Activity dies, so the one being left
    // behind on a runtime switch must drop its transcript and bitmaps by hand - see
    // [ChatViewModel.release]. A remembered previous instance releases only when a DIFFERENT
    // view model has actually taken over: a plain onDispose here would also fire on activity
    // recreation (rotation, dark mode, locale), wiping the chat that is still on screen while
    // its ViewModel survives in the retained store.
    val previousChatViewModel = remember { mutableStateOf<ChatViewModel?>(null) }
    LaunchedEffect(chatViewModel) {
        val previous = previousChatViewModel.value
        if (previous != null && previous !== chatViewModel) previous.release()
        previousChatViewModel.value = chatViewModel
    }
    val chatState by chatViewModel.uiState.collectAsState()
    val sendBehavior by chatViewModel.sendBehavior.collectAsState()
    // The setting is read once as the ViewModel starts, so a change made in Settings while the chat
    // is alive has to be pushed in rather than waiting for the ViewModel to be recreated.
    LaunchedEffect(chatViewModel, preferences.sendBehavior) {
        chatViewModel.setSendBehavior(preferences.sendBehavior)
    }
    // The target runtime already owns its chat view model (or just created a blank one). Hand the
    // carried conversation to it in place, then clear the seed so later selections do not replay it.
    LaunchedEffect(selectedRuntime?.id, pendingContinuation) {
        val pending = pendingContinuation ?: return@LaunchedEffect
        if (pending.targetRuntimeId != selectedRuntime?.id) return@LaunchedEffect
        chatViewModel.continueFrom(pending.continuation)
        pendingContinuation = null
    }

    // Not keyed on the runtime: actions exist only for the local one, and a run in progress must not
    // lose its output sheet because the user glanced at another runtime.
    val projectActionsViewModel: ProjectActionsViewModel =
        viewModel(
            key = "project-actions",
            factory =
                ViewModelFactory {
                    ProjectActionsViewModel(
                        readProjectFile = app.projectActionsFiles::read,
                        globalActionsJson = { app.preferences.state.value.globalProjectActions },
                        trustStore = app.settings,
                        executor = { command, directory, onOutput -> app.projectActionRunner.run(command, directory, onOutput) },
                        runtimeWork = app.runtimeWork,
                    )
                },
        )
    val projectActionsState by projectActionsViewModel.state.collectAsState()
    val appForeground by app.appForeground.foreground.collectAsState()

    // Where the live-reload watcher and the static preview read files from. Null on remote runtimes,
    // which have no host-side files on this phone.
    val previewWorkspaceDir =
        remember(chatState.sessionDirectory, chatState.selectedWorkspacePath, selectedRuntime?.id) {
            activeWorkspaceHostDirectory(
                workspacePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                agent = selectedRuntime?.agent,
                runtimeDirectory = java.io.File(context.filesDir, "runtime"),
                deviceStorage = DeviceStorage.mounts(),
            )
        }
    var staticPreviewTarget by remember { mutableStateOf<PreviewTarget.Static?>(null) }
    // Scanned again as each turn starts and ends: the agent may have just written the page.
    LaunchedEffect(previewWorkspaceDir, chatState.isRunning) {
        staticPreviewTarget =
            withContext(Dispatchers.IO) {
                previewWorkspaceDir?.let { directory ->
                    findPreviewEntry(directory)?.let { entry -> PreviewTarget.Static(directory.path, entry) }
                }
            }
    }
    val sessionPreviewTargets =
        remember(chatState.sessionId, chatState.messages, lastPreviewTarget, staticPreviewTarget) {
            buildList {
                lastPreviewTarget?.let(::add)
                staticPreviewTarget?.let(::add)
                addAll(loopbackPreviewTargets(chatState.messages))
            }.distinctBy { target -> target.key }
        }
    // The Tools panel offers only the pages whose dev server is answering right now; probed again
    // each time the panel opens, since a server can start or stop between turns.
    val devServerProbe = remember { LoopbackDevServerProbe() }
    var runningPreviewTargets by remember { mutableStateOf<List<PreviewTarget.Url>>(emptyList()) }
    var previewProbeNonce by remember { mutableIntStateOf(0) }
    // Also as each turn starts and ends, so a server the agent stopped stops being offered.
    LaunchedEffect(sessionPreviewTargets, selectedRuntime?.kind, appForeground, previewProbeNonce, chatState.isRunning) {
        if (selectedRuntime?.kind != BackendKind.LOCAL || sessionPreviewTargets.isEmpty()) {
            runningPreviewTargets = emptyList()
            return@LaunchedEffect
        }
        if (!appForeground) return@LaunchedEffect
        runningPreviewTargets = runningSessionPreviewTargets(sessionPreviewTargets, devServerProbe::isListening)
    }
    // The reopen chip above the composer: only this chat's pages that can still be shown.
    val reopenPreviewTargets =
        remember(lastPreviewTarget, staticPreviewTarget, runningPreviewTargets, chatState.messages) {
            reopenablePreviewTargets(lastPreviewTarget, staticPreviewTarget, runningPreviewTargets, chatState.messages)
        }
    var previewSessionInitialized by remember { mutableStateOf(false) }
    // The project too: a draft in one project and a draft in another both have no session id yet.
    LaunchedEffect(chatState.sessionId, chatState.selectedWorkspacePath) {
        // Switching chats or projects closes the old one's preview, but the first composition must not
        // clear a preview the agent may have just requested before the session id settled.
        if (previewSessionInitialized) {
            BrowserHandoff.dismiss()
            previewState = PreviewUiState.None
            lastPreviewTarget = null
            runningPreviewTargets = emptyList()
        }
        previewSessionInitialized = true
    }

    fun showPreview(target: PreviewTarget) {
        lastPreviewTarget = target
        previewState = PreviewUiState.Active(target)
    }

    fun collapseActivePreview() {
        (previewState as? PreviewUiState.Active)?.let {
            previewState = PreviewUiState.Collapsed(it.target)
        }
    }

    // The page handed over last, in the Guest Browser. Only one of the app's WebViews is alive beside
    // the page the agent drives.
    fun showAgentPage() {
        collapseActivePreview()
        navController.navigate(ROUTE_GUEST_BROWSER_AGENT_PAGE) { launchSingleTop = true }
    }

    // View: the hidden page, if one is open, goes to the Guest Browser as it is, in place of any page
    // handed over before.
    fun viewAgentPage() {
        app.agentBrowser.handOver()
        showAgentPage()
    }

    val speechManager = remember { SpeechRecognizerManager(context.applicationContext) }
    val voiceScope = rememberCoroutineScope()

    // Says what a delete, archive, restore or rename could not do, and why, instead of letting the chat
    // quietly stay or come back. Successes are announced where they start (with Undo); a restore
    // has no other confirmation, so it gets one here.
    LaunchedEffect(snackbarHostState) {
        val host = snackbarHostState ?: return@LaunchedEffect
        app.chatLifecycle.reports.collect { report ->
            val message = chatActionMessage(context, report) ?: return@collect
            launch { host.showSnackbar(message) }
        }
    }
    settingsViewModel.onProviderAuthCompleted = {
        navController.navigate(ROUTE_SETTINGS_PROVIDERS) {
            launchSingleTop = true
        }
    }
    settingsViewModel.onLocalRuntimeRestartNeeded = {
        workspaceViewModel.restartLocalRuntime()
    }
    var voiceJob by remember { mutableStateOf<Job?>(null) }
    var startVoiceAfterPermission by remember { mutableStateOf(false) }
    var startWakeWordAfterPermission by remember { mutableStateOf(false) }
    // Assigned after microphonePermissionLauncher exists below; startOrStopVoiceInput is declared
    // above it and reaches the handler through this holder instead of the launcher directly.
    var speechPermissionErrorHandler: (() -> Unit)? = null

    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun stopVoiceInput() {
        voiceJob?.cancel()
        voiceJob = null
        chatViewModel.stopListening()
    }

    fun startOrStopVoiceInput() {
        if (voiceJob?.isActive == true) {
            stopVoiceInput()
            return
        }
        chatViewModel.startListening()
        voiceJob =
            voiceScope.launch {
                runVoiceDictation(speechManager, { speechLocaleTag(context) }, chatViewModel) { code, message ->
                    SpeechPermissions.reportDictationError(
                        context = context,
                        code = code,
                        fallbackMessage = message,
                        boundRecognitionPackage = speechManager.boundRecognitionPackage,
                        onReportError = chatViewModel::reportSpeechError,
                        permissionErrorHandler = speechPermissionErrorHandler,
                    )
                }
            }
    }

    // Showing another chat replaces the composer's transcript, so a dictation captured for the
    // previous chat must not keep writing into it. A send does not change the generation, and
    // merely navigating away from the screen and back does not either. Each runtime has its own
    // view model counting generations from zero, so switching runtime is keyed on the model too.
    LaunchedEffect(chatViewModel, chatState.chatGeneration) {
        if (voiceJob?.isActive == true) stopVoiceInput()
    }

    val microphonePermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted && startVoiceAfterPermission) {
                startVoiceAfterPermission = false
                startOrStopVoiceInput()
            } else if (granted && startWakeWordAfterPermission) {
                startWakeWordAfterPermission = false
                if (WakeWordSettingsPolicy.canEnable(microphonePermission = true, assistantActive = assistantActive)) {
                    settingsViewModel.setWakeWordEnabled(true)
                    val started =
                        WakeWordService.start(
                            context,
                            settingsState.wakeWordModelLanguage,
                        )
                    if (!started) {
                        settingsViewModel.setWakeWordEnabled(false)
                        android.widget.Toast.makeText(
                            context,
                            R.string.wake_word_start_failed,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    android.widget.Toast.makeText(
                        context,
                        R.string.wake_word_requires_assistant,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onOpenAssistantSettings()
                }
            } else if (!granted) {
                startVoiceAfterPermission = false
                startWakeWordAfterPermission = false
                SpeechPermissions.reportDeniedPermission(context, chatViewModel::reportSpeechError)
            }
        }

    speechPermissionErrorHandler = {
        SpeechPermissions.reportPermissionError(
            context = context,
            boundRecognitionPackage = speechManager.boundRecognitionPackage,
            onReportError = chatViewModel::reportSpeechError,
            onRequestPermission = {
                startVoiceAfterPermission = true
                microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
        )
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { /* optional */ }

    val workspaceImportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            voiceScope.launch {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    val imported =
                        withContext(Dispatchers.IO) {
                            com.yugahashimoto.andcode.runtime.local.SafWorkspaceImporter(context).importTree(uri)
                        }
                    val existing = app.settings.safWorkspaceUris.toMutableList()
                    if (uri.toString() !in existing) {
                        existing += uri.toString()
                        app.settings.safWorkspaceUris = existing
                    }
                    settingsViewModel.setAssistantWorkspacePath(imported.absolutePath)
                    workspaceViewModel.addProject("/workspace/${imported.name}")
                    workspaceViewModel.refresh()
                    chatViewModel.selectWorkspace("/workspace/${imported.name}")
                }
            }
        }

    val attachmentLauncher =
        rememberLauncherForActivityResult(
            // Several documents can be picked at once and each becomes its own attachment (#660).
            ActivityResultContracts.GetMultipleContents(),
        ) { uris ->
            if (uris.isEmpty()) return@rememberLauncherForActivityResult
            voiceScope.launch {
                runCatching {
                    importComposerAttachments(
                        context = context,
                        uris = uris,
                        workspacePath = chatState.sessionDirectory ?: chatState.selectedWorkspacePath,
                        localRuntime = selectedRuntime?.kind == BackendKind.LOCAL,
                        agent = selectedRuntime?.agent,
                    )
                }.onSuccess { outcome ->
                    outcome.ready.forEach { prepared ->
                        if (prepared.preview != null) {
                            chatViewModel.addImageAttachment(prepared.attachment, prepared.preview)
                        } else {
                            chatViewModel.addAttachment(prepared.attachment)
                        }
                    }
                    if (outcome.failedCount > 0) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(R.string.attachment_load_failed),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    if (outcome.droppedFilenames.isNotEmpty()) {
                        android.widget.Toast.makeText(
                            context,
                            context.getString(R.string.attachment_binary_not_readable, outcome.droppedFilenames.joinToString(", ")),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }.onFailure { error ->
                    android.util.Log.w("AndCodeApp", "Failed to attach file", error)
                    android.widget.Toast.makeText(
                        context,
                        context.getString(R.string.attachment_load_failed),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val granted =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(preferences.wakeWordEnabled, settingsState.wakeWordModelLanguage, assistantActive) {
        if (preferences.wakeWordEnabled && hasMicrophonePermission() && assistantActive) {
            val started =
                WakeWordService.start(
                    context,
                    language = settingsState.wakeWordModelLanguage,
                )
            if (!started) settingsViewModel.setWakeWordEnabled(false)
        } else {
            WakeWordService.stop(context)
            if (preferences.wakeWordEnabled) settingsViewModel.setWakeWordEnabled(false)
        }
    }

    DisposableEffect(speechManager) {
        onDispose {
            voiceJob?.cancel()
            speechManager.destroy()
        }
    }

    val requestVoiceInput: () -> Unit = {
        if (hasMicrophonePermission()) {
            startOrStopVoiceInput()
        } else {
            startVoiceAfterPermission = true
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val runtimeCatalogState by app.catalogRepository.state.collectAsState()

    // The saved preference, applied again whenever the catalogue settles. Provider, model and agent
    // are all remembered globally, so a selection made against one runtime survives a switch to
    // another that has never heard of it; each is only passed on once that runtime's catalogue
    // confirms it (see configureChatModel). A chat that brought back its own model with its effort
    // keeps it: the preference is not to replace that, only to stand by for the next chat.
    LaunchedEffect(
        chatViewModel,
        runtimeCatalogState.runtime?.id,
        preferences.providerId,
        preferences.modelId,
        preferences.agentId,
        settingsState.providers,
        settingsState.agents,
    ) {
        // The catalogue of another runtime says nothing about this chat's models.
        if (runtimeCatalogState.runtime?.id != chatRuntimeId) return@LaunchedEffect
        configureChatModel(
            chatViewModel,
            preferences.providerId,
            preferences.modelId,
            fromPreferences = true,
            providers = settingsState.providers,
            agentId = preferences.agentId,
            agents = settingsState.agents,
        )
    }

    // The transcript's model can be older than the runtime's catalogue (the provider removed it).
    // Re-check whenever either side changes: a history load may finish before the catalogue does,
    // and the chat then needs the same fallback the saved-preference effect above uses. A provider
    // the user just signed in to or disconnected counts as a change of the catalogue too.
    LaunchedEffect(
        chatViewModel,
        runtimeCatalogState.runtime?.id,
        runtimeCatalogState.isRefreshing,
        runtimeCatalogState.providers,
        settingsState.providers,
        chatState.selectedProviderId,
        chatState.selectedModelId,
    ) {
        if (runtimeCatalogState.runtime?.id != chatRuntimeId) return@LaunchedEffect
        chatViewModel.revalidateModelSelection()
    }

    // What the composer falls back to before the chat has a selection of its own.
    //
    // The global preference is not usable as-is: it belongs to whichever runtime the user last
    // picked a model on, so after switching agent it names a model this runtime has never heard of.
    // selectConfiguration above already drops such a value from the chat state - and the composer
    // then fell straight back to the same stale preference, which is why the chip still read
    // Claude's "sonnet" under OpenCode. Validated against the active runtime's own catalogue, with
    // its default as the last resort.
    val activeProvider = settingsState.providers.firstOrNull { it.id == preferences.providerId }
    val fallbackProviderId =
        preferences.providerId?.takeIf { activeProvider != null }
            ?: settingsState.providers.firstOrNull()?.id
    val fallbackModelId =
        preferences.modelId?.takeIf { activeProvider?.models?.containsKey(it) == true }
            ?: settingsState.providers.firstOrNull { it.id == fallbackProviderId }?.models?.keys?.firstOrNull()

    LaunchedEffect(
        selectedRuntime?.id,
        workspaceState.workspaces,
        chatState.sessionId,
        chatState.selectedWorkspacePath,
    ) {
        if (chatState.sessionId != null) return@LaunchedEffect
        val currentPath = chatState.selectedWorkspacePath
        val available = workspaceState.workspaces
        if (currentPath == null && available.isNotEmpty()) {
            chatViewModel.selectWorkspace(available.first().path)
        }
    }

    // A notification tap. The chat may belong to another agent than the selected one, so move to
    // its runtime first — opening it against the wrong backend only loads an error. The effect is
    // keyed on the whole link (token included), so tapping twice for the same session still works,
    // and consuming resets the state so a stale link never navigates again.
    LaunchedEffect(chatDeepLink) {
        val link = chatDeepLink ?: return@LaunchedEffect
        onChatDeepLinkConsumed()
        // An approval that has no chat to show in (a new chat an agent asked for, from a chat the
        // app could not name) lives in the Inbox: there is no chat to open.
        if (link.sessionId == AgentChatLimits.NO_CHAT) {
            navController.navigate(ROUTE_INBOX) { launchSingleTop = true }
            return@LaunchedEffect
        }
        val knownSession = app.catalogRepository.allSessions.value.firstOrNull { it.session.id == link.sessionId }
        val runtimeId = link.runtimeId ?: knownSession?.runtimeId
        if (runtimeId != null && (runtimeId != selectedRuntime?.id || runtimeId == LOCAL_RUNTIME_ID)) {
            app.selectRuntime(runtimeId)
        }
        app.activityRepository.markSessionRead(link.sessionId)
        val title = knownSession?.session?.title?.takeIf(String::isNotBlank) ?: link.sessionId
        pendingSession = link.sessionId to title
        navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
    }

    // A launcher shortcut. Ignored until onboarding is done: there is no chat or workspace to land
    // on yet, and skipping past setup would leave the user on an empty screen.
    LaunchedEffect(shortcutLink) {
        val link = shortcutLink ?: return@LaunchedEffect
        onShortcutLinkConsumed()
        if (!app.settings.onboardingCompleted) return@LaunchedEffect
        when (link.destination) {
            ShortcutDestination.NEW_CHAT -> {
                pendingSession = null
                chatViewModel.newSession()
                navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
            }
            ShortcutDestination.WORKSPACES -> navController.navigate(ROUTE_WORKSPACES) { launchSingleTop = true }
            ShortcutDestination.AGENT_BROWSER -> viewAgentPage()
            ShortcutDestination.SCHEDULES -> {
                navController.navigate(ROUTE_SCHEDULES) { launchSingleTop = true }
                // An agent's schedule-change notification opens the schedule itself, over the list so
                // Back lands there; one deleted since drops back to the list on its own.
                link.scheduleId?.let { navController.navigate(scheduleDetailRoute(it)) { launchSingleTop = true } }
            }
        }
    }

    // A page the agent opened off screen while the user was away goes to the Guest Browser as it is once
    // this screen is up again (started, and past the app lock): handed over here, where it is shown at
    // once, and never while no screen could take it. A state, so no other request can take its place.
    // Before the requests below, so a View or handoff asked for in the same moment is the one shown.
    // Keyed by the page, so each page opened off screen is shown, also one that follows the last at once.
    val agentBrowserState by app.agentBrowser.state.collectAsStateWithLifecycle()
    val offScreenTarget = agentBrowserState.offScreen?.targetId
    LaunchedEffect(offScreenTarget) {
        if (offScreenTarget != null && app.agentBrowser.showOffScreenPage()) showAgentPage()
    }

    // An in-guest agent asked for something on the user's screen: the Guest Browser at an address or
    // with the hidden page it was working in, a page of this device pinned in the chat, or a handoff.
    // The app reads its commands (HiddenAgentBrowser) and holds these until the app is on screen.
    // Taken only while the app is on screen: a request read in the background waits here for the user.
    val agentBrowserRequest by app.agentBrowser.visibleRequests.collectAsStateWithLifecycle()
    LaunchedEffect(agentBrowserRequest) {
        val request = agentBrowserRequest ?: return@LaunchedEffect
        app.agentBrowser.consumeVisibleRequest(request)
        when (request) {
            is VisibleBrowserRequest.OpenUrl -> {
                // Tear down any inline preview WebView before opening the full-screen browser, so the
                // preview is never alive beside the page the agent drives.
                collapseActivePreview()
                navController.navigate(guestBrowserRoute(request.url)) { launchSingleTop = true }
            }
            VisibleBrowserRequest.ShowHiddenPage -> viewAgentPage()
            is VisibleBrowserRequest.Preview -> showPreview(PreviewTarget.Url(request.url))
            is VisibleBrowserRequest.Handoff -> {
                // A handoff in the hidden browser first brings its page on screen, as View does; one in
                // the Guest Browser never navigates: `launchSingleTop` would reuse the same entry and
                // the WebView only loads its first URL, so a "navigate" here would be a no-op at best
                // and a reload of the sign-in the user just completed at worst.
                if (request.showHiddenPage) viewAgentPage()
                BrowserHandoff.begin(request.rootfs, request.requestId)
            }
        }
    }
    // A hidden browser belongs to the chat it was opened in: leaving that chat closes it.
    var agentBrowserChat by remember { mutableStateOf(chatState.sessionId) }
    LaunchedEffect(chatState.sessionId) {
        app.agentBrowser.onChatChanged(agentBrowserChat, chatState.sessionId)
        agentBrowserChat = chatState.sessionId
    }
    val agentBrowsingHost = agentBrowserState.browsingNotice(foreground = true)?.host
    val agentBrowsing =
        remember(agentBrowsingHost) {
            agentBrowsingHost?.let { host ->
                AgentBrowsingBannerState(
                    host = host,
                    onView = ::viewAgentPage,
                    onClose = app.agentBrowser::closeByUser,
                )
            }
        }

    // Choosing another agent in the chat keeps the conversation on screen: the target runtime's chat
    // view model picks it up (see pendingContinuation) and the next prompt carries it as context.
    val switchChatRuntime: (String) -> Unit = { id ->
        if (chatState.messages.isNotEmpty()) {
            if (chatState.isRunning) chatViewModel.abort()
            val sourceLabel =
                selectedRuntime?.let { target ->
                    target.agent?.let { agent -> context.getString(agent.displayNameRes) } ?: target.displayName
                }.orEmpty()
            val target = runtimeTargets.firstOrNull { it.id == id }
            // Local agents share the Android workspace paths, so carrying the folder keeps the same
            // project. A remote runtime may use different paths, so it falls back to its own catalogue.
            val carriedDirectory =
                if (selectedRuntime?.kind == BackendKind.LOCAL && target?.kind == BackendKind.LOCAL) {
                    chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                } else {
                    null
                }
            pendingContinuation =
                PendingContinuation(
                    targetRuntimeId = id,
                    continuation =
                        ChatContinuation(
                            messages = chatState.messages,
                            sourceLabel = sourceLabel,
                            title = chatState.sessionTitle,
                            directory = carriedDirectory,
                        ),
                )
        } else {
            pendingContinuation = null
        }
        app.selectRuntime(id)
    }

    val startDestination = remember { if (app.settings.onboardingCompleted) ROUTE_CHAT else ROUTE_ONBOARDING }
    val completeOnboardingAndGoToChat: () -> Unit = {
        app.settings.onboardingCompleted = true
        navController.navigate(ROUTE_CHAT) {
            popUpTo(navController.graph.findStartDestination().id) { inclusive = true }
            launchSingleTop = true
        }
    }

    val appVersion =
        remember {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull().orEmpty()
        }

    // Every runtime's chats; see drawerRecentSessions.
    val allSessions by app.catalogRepository.allSessions.collectAsState()

    // One path for both places a chat is renamed (the drawer and the chat's ⋮ menu). The drawer
    // reloads through the lifecycle's change callback; the open chat's header is told here, since an
    // on-device runtime sends no event for a rename. A failure is said by the reports collector.
    val renameChat: (String, String?, String) -> Unit = { sessionId, runtimeId, title ->
        voiceScope.launch {
            if (sessionId in app.chatLifecycle.rename(sessionId, runtimeId, title).succeeded) {
                chatViewModel.showRenamedTitle(sessionId, title.trim())
            }
        }
    }
    // Archive and delete from the open chat's ⋮ menu: the drawer's actions, with its Undo, plus
    // leaving the chat for a new one in the same project. A failure is said by the reports collector.
    val openChatActions =
        remember(chatViewModel) {
            OpenChatActions(
                ownerOf = { id -> app.catalogRepository.allSessions.value.firstOrNull { it.session.id == id }?.runtimeId },
                openChatId = { chatViewModel.uiState.value.sessionId },
                leaveChat = {
                    pendingSession = null
                    chatViewModel.newSession()
                },
                archiveChats = { owners -> app.chatLifecycle.archive(owners).succeeded },
                scheduleDelete = app.chatLifecycle::scheduleDelete,
            )
        }
    val archiveOpenChat: (String) -> Unit = { sessionId ->
        voiceScope.launch {
            val owners = openChatActions.archive(sessionId) ?: return@launch
            val host = snackbarHostState ?: return@launch
            offerUndoArchive(host, context, owners.size) { app.chatLifecycle.restore(owners) }
        }
    }
    val deleteOpenChat: (String) -> Unit = { sessionId ->
        val sessionIds = openChatActions.delete(sessionId)
        if (sessionIds.isNotEmpty()) {
            snackbarHostState?.let { host ->
                voiceScope.launch {
                    offerUndoDelete(host, context, sessionIds.size) { app.chatLifecycle.undoDelete(sessionIds) }
                }
            }
        }
    }
    val pendingDeletion by app.chatLifecycle.pendingDeletion.collectAsState()
    val sessionPullRequests by app.pullRequestStatusRepository.sessionStatuses.collectAsState()
    val recentSessions =
        remember(allSessions, activityState.activeSessionIds, activityState.completedSessionIds, pendingDeletion, sessionPullRequests) {
            drawerRecentSessions(
                allSessions = allSessions,
                activeSessionIds = activityState.activeSessionIds,
                completedSessionIds = activityState.completedSessionIds,
                pendingDeletion = pendingDeletion,
                pullRequestStatuses = sessionPullRequests,
                timeLabel = { epochMillis -> relativeTimeLabel(context, epochMillis) },
            )
        }

    // The chats the drawer is about to show. Their transcripts are scanned so a badge does not
    // depend on the chat having been opened at least once. Keyed by identity and revision rather
    // than by the list itself: a badge arriving rebuilds the list but must not restart the scan.
    val discoverySessions =
        remember(allSessions, recentSessions) {
            val visibleIds = recentSessions.mapTo(HashSet()) { it.id }
            allSessions.filter { it.session.id in visibleIds }
        }
    val discoveryKey =
        remember(discoverySessions) {
            discoverySessions.map { ref ->
                "${ref.runtimeId}:${ref.session.id}:${ref.session.time.updated ?: ref.session.time.created}"
            }
        }

    // Launcher shortcuts, re-published when the pinned chats or their titles change. Done here rather
    // than once at startup because only here are the chats' titles known.
    val pinnedShortcuts = pinnedChatShortcuts(recentSessions, preferences.pinnedSessionIds)
    // The Activity's context, not the Application's: an in-app language switch only recreates the
    // Activity, so only its resources carry the new locale for the fixed shortcuts' labels.
    val shortcutContext = LocalContext.current
    LaunchedEffect(pinnedShortcuts) {
        withContext(Dispatchers.Default) { AppShortcuts.publish(shortcutContext, pinnedShortcuts) }
    }

    // Observed, not read once: a local agent's target connects asynchronously after launch (Codex
    // checks its binary in the background), and reading `state.value` here left the drawer on the
    // state it had at first composition - an installed Codex stayed hidden until something else
    // happened to recompose it.
    val targetStates by
        remember(runtimeTargets) {
            combine(runtimeTargets.map { target -> target.state.map { state -> target.id to state } }) { pairs -> pairs.toMap() }
        }.collectAsState(initial = emptyMap())
    val drawerAgents = offeredDrawerAgents(runtimeTargets, targetStates)

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    val currentRoute = backStackEntry?.destination?.route

    LaunchedEffect(currentRoute, chatState.sessionId) {
        visibleChatSessionId.value = chatState.sessionId?.takeIf { currentRoute == ROUTE_CHAT }
    }

    // Only a chat actually on screen while the app is in front counts as being seen; a run
    // finishing behind a backgrounded app still belongs in the inbox.
    LaunchedEffect(visibleChatSessionId.value, appForeground) {
        inboxViewModel.setVisibleSession(visibleChatSessionId.value.takeIf { appForeground })
    }

    // Opening a chat and watching it finish counts as reading it.
    LaunchedEffect(currentRoute, chatState.sessionId, chatState.isRunning) {
        val sessionId = chatState.sessionId
        if (currentRoute == ROUTE_CHAT && sessionId != null && !chatState.isRunning) {
            app.activityRepository.markSessionRead(sessionId)
        }
    }

    val subagentInfos =
        remember(activityState.sessions, chatState.sessionId, activityState.activeSessionIds) {
            val parentId = chatState.sessionId ?: return@remember emptyList()
            activityState.sessions
                .filter { it.parentId == parentId && it.id in activityState.activeSessionIds }
                .map { session ->
                    SubagentInfo(
                        id = session.id,
                        name = session.title.ifBlank { session.slug ?: session.id.take(8) },
                        status = "running",
                        providerId = "",
                    )
                }
        }

    fun openDrawer() {
        keyboardController?.hide()
        drawerScope.launch { drawerState.open() }
    }

    fun closeDrawer() {
        drawerScope.launch { drawerState.close() }
    }

    /** Opens a chat for [sessionId], switching to its runtime first like the drawer does. */
    fun openSessionInChat(
        sessionId: String,
        title: String,
        runtimeId: String?,
    ) {
        // Nothing to open: a caller with no session would land the chat on a blank id.
        if (sessionId.isBlank()) return
        if (runtimeId != null && (runtimeId != selectedRuntime?.id || runtimeId == LOCAL_RUNTIME_ID)) {
            app.selectRuntime(runtimeId)
        }
        app.activityRepository.markSessionRead(sessionId)
        pendingSession = sessionId to title
        navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
    }

    LaunchedEffect(drawerState.isOpen, discoveryKey, chatState.sessionId) {
        if (!drawerState.isOpen) return@LaunchedEffect
        keyboardController?.hide()
        // A pull request merged or closed elsewhere since the last look should be current when the
        // list with its badges appears.
        app.pullRequestStatusRepository.refreshTrackedSessions()
        // Chats never opened in this run have no remembered pull request yet; read their
        // transcripts so the badges do not wait for the user to visit each one.
        app.sessionPullRequestDiscovery.discover(discoverySessions, chatState.sessionId)
    }

    val drawerGesturesEnabled = currentRoute in DRAWER_ROOT_ROUTES
    var importingFromTerminal by remember { mutableStateOf(false) }

    // Brings in the Claude Code chats started in a terminal (opt-in in settings), then says how many
    // came in per project and offers to switch when they all belong to one other project.
    fun importFromTerminal() {
        if (importingFromTerminal) return
        importingFromTerminal = true
        voiceScope.launch {
            val imported =
                try {
                    // Reading transcripts and writing the session list are disk work.
                    withContext(Dispatchers.IO) {
                        app.claudeCodeTarget.importTerminalSessions()
                    }.also { sessions ->
                        if (sessions.isNotEmpty()) app.catalogRepository.refreshSessionsOnly()
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    // A transcript folder the scan can't read must not take the app down.
                    Log.w("AndCodeApp", "Importing terminal sessions failed", error)
                    snackbarHostState?.showSnackbar(
                        context.getString(
                            R.string.operation_failed_generic,
                            context.getString(R.string.drawer_import_from_terminal),
                        ),
                    )
                    emptyList()
                } finally {
                    importingFromTerminal = false
                }
            if (imported.isEmpty()) {
                snackbarHostState?.showSnackbar(context.getString(R.string.drawer_import_terminal_sessions_none))
                return@launch
            }
            val projectCounts = summarizeImportedProjects(imported)
            val breakdown =
                projectCounts.joinToString(", ") { entry ->
                    context.getString(R.string.drawer_import_terminal_sessions_project_count, entry.count, entry.displayName)
                }
            val message =
                context.resources.getQuantityString(
                    R.plurals.drawer_imported_terminal_sessions,
                    imported.size,
                    imported.size,
                    breakdown,
                )
            val activeDir = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
            val switchTargetDir = singleOtherImportedProject(projectCounts, activeDir)
            val result =
                snackbarHostState?.showSnackbar(
                    message = message,
                    actionLabel = switchTargetDir?.let { context.getString(R.string.drawer_import_terminal_sessions_switch) },
                    duration = if (switchTargetDir != null) SnackbarDuration.Long else SnackbarDuration.Short,
                )
            if (result == SnackbarResult.ActionPerformed && switchTargetDir != null) {
                closeDrawer()
                pendingSession = null
                chatViewModel.newSession()
                chatViewModel.selectWorkspace(switchTargetDir)
                navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
            }
        }
    }

    AndCodeTheme(
        appTheme = AppTheme.fromKey(preferences.theme),
        uiFontSize = preferences.uiFontSize,
    ) {
        // Links to a server on this device - a dev server an agent started - open in the in-app
        // browser, which can reach it, wherever they appear.
        CompositionLocalProvider(
            LocalHapticsEnabled provides preferences.hapticsEnabled,
            LocalServerUrlOpener provides { url -> navController.navigate(guestBrowserRoute(url)) { launchSingleTop = true } },
            LocalAgentBrowsing provides agentBrowsing,
        ) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = drawerGesturesEnabled,
                drawerContent = {
                    // Edge-to-edge: the window no longer shrinks for the keyboard, so the drawer pads for it
                    // itself; otherwise its search field sits behind the keyboard.
                    ModalDrawerSheet(modifier = Modifier.imePadding()) {
                        AppDrawerContent(
                            recentSessions = recentSessions,
                            inboxWaiting = inboxState.content.needsYou,
                            inboxRunning = inboxState.content.running.size,
                            showImportFromTerminal = preferences.claudeImportTerminalSessionsEnabled,
                            importingFromTerminal = importingFromTerminal,
                            onImportFromTerminal = ::importFromTerminal,
                            workspaces = workspaceState.workspaces,
                            selectedWorkspacePath = chatState.selectedWorkspacePath,
                            onNewChat = {
                                closeDrawer()
                                pendingSession = null
                                chatViewModel.newSession()
                                chatViewModel.selectWorkspace(null)
                                navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                            },
                            onSelectProject = { workspace ->
                                closeDrawer()
                                pendingSession = null
                                chatViewModel.newSession()
                                chatViewModel.selectWorkspace(workspace.path)
                                navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                            },
                            agents = drawerAgents,
                            selectedRuntimeId = selectedRuntime?.id,
                            onSelectAgent = { agent ->
                                closeDrawer()
                                if (agent.runtimeId != selectedRuntime?.id) {
                                    app.selectRuntime(agent.runtimeId)
                                    pendingSession = null
                                } else if (agent.runtimeId == LOCAL_RUNTIME_ID) {
                                    // A stopped local server is started again by choosing it.
                                    app.selectRuntime(agent.runtimeId)
                                }
                                navController.navigate(ROUTE_CHAT) { launchSingleTop = true }
                            },
                            onOpenSession = { id, title, runtimeId ->
                                closeDrawer()
                                // The list spans every agent, so the chat may belong to one that is not
                                // selected; opening it has to move to its runtime first.
                                openSessionInChat(id, title, runtimeId)
                            },
                            onNavigate = { route ->
                                closeDrawer()
                                navController.navigate(route) { launchSingleTop = true }
                            },
                            onBatchDelete = { requested ->
                                val sessionIds = app.chatLifecycle.scheduleDelete(requested)
                                if (sessionIds.isNotEmpty()) {
                                    snackbarHostState?.let { host ->
                                        voiceScope.launch {
                                            offerUndoDelete(host, context, sessionIds.size) {
                                                app.chatLifecycle.undoDelete(sessionIds)
                                            }
                                        }
                                    }
                                }
                            },
                            onSearchMessages = { query ->
                                closeDrawer()
                                pendingSearchQuery = query
                                navController.navigate(ROUTE_SEARCH) { launchSingleTop = true }
                            },
                            onBatchArchive = { sessionIds ->
                                // Owners are looked up now: once archived, a chat leaves the list the
                                // lookup reads, and Undo still has to reach the right runtime.
                                val owners = sessionIds.associateWith { id -> allSessions.firstOrNull { it.session.id == id }?.runtimeId }
                                voiceScope.launch {
                                    val archived = app.chatLifecycle.archive(owners).succeeded
                                    if (archived.isEmpty()) return@launch
                                    val host = snackbarHostState ?: return@launch
                                    offerUndoArchive(host, context, archived.size) {
                                        app.chatLifecycle.restore(owners.filterKeys { it in archived })
                                    }
                                }
                            },
                            pinnedSessionIds = preferences.pinnedSessionIds,
                            onSetPinned = { sessionIds, pinned ->
                                sessionIds.forEach { app.preferences.setSessionPinned(it, pinned) }
                            },
                            onRenameChat = renameChat,
                            currentSessionId =
                                drawerCurrentSessionId(
                                    onChatScreen = currentRoute == ROUTE_CHAT,
                                    openingSessionId = pendingSession?.first,
                                    openSessionId = chatState.sessionId,
                                    parentSessionId = chatState.parentSession?.id,
                                ),
                            currentSubchatId =
                                drawerCurrentSubchatId(
                                    onChatScreen = currentRoute == ROUTE_CHAT,
                                    openingSessionId = pendingSession?.first,
                                    openSessionId = chatState.sessionId,
                                    parentSessionId = chatState.parentSession?.id,
                                ),
                            collapsedSections = collapsedSections,
                            onToggleSection = { section -> collapsedSections = toggledSection(collapsedSections, section) },
                        )
                    }
                },
            ) {
                // ModalNavigationDrawer's content slot is transparent, so without an explicit
                // background here every screen shows the window's static (dark) windowBackground
                // instead of the selected theme's surface - most visible switching to Light.
                Surface(
                    // The edge-swipe limit sits on the content, not the drawer: the drawer's own drag
                    // handler would otherwise see a swipe from the middle first (see DrawerGestures).
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .then(
                                if (drawerGesturesEnabled) {
                                    Modifier.onlyAllowDrawerEdgeSwipe(drawerIsOpen = drawerState.isOpen)
                                } else {
                                    Modifier
                                },
                            ),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = startDestination,
                        // A short fade-through instead of the default crossfade, so screens read as
                        // moving forward/back without a slide that fights the drawer's edge swipe.
                        enterTransition = { fadeIn(tween(NAV_FADE_MS)) + scaleIn(tween(NAV_FADE_MS), initialScale = 0.98f) },
                        exitTransition = { fadeOut(tween(NAV_FADE_MS)) },
                        popEnterTransition = { fadeIn(tween(NAV_FADE_MS)) },
                        popExitTransition = { fadeOut(tween(NAV_FADE_MS)) + scaleOut(tween(NAV_FADE_MS), targetScale = 0.98f) },
                    ) {
                        composable(ROUTE_ONBOARDING) {
                            OnboardingChoiceScreen(
                                onSelectAndroid = { navController.navigate(ROUTE_ANDROID_SETUP) },
                                onSelectRemote = { navController.navigate(ROUTE_REMOTE_CONNECTION) },
                            )
                        }

                        composable(ROUTE_ANDROID_SETUP) {
                            val localRuntimeStatus by app.localRuntimeManager.state.collectAsState()
                            val localRuntimeLastOperation by app.localRuntimeManager.lastOperation.collectAsState()
                            AndroidSetupScreen(
                                runtimeStatus = localRuntimeStatus,
                                claude = workspaceState.claude,
                                antigravity = antigravityState,
                                fullDevelopmentToolsInstalled = app.localRuntimeManager.fullDevelopmentToolsInstalled(),
                                fullDevelopmentToolsInstallFailed =
                                    (localRuntimeLastOperation as? LocalRuntimeOperationResult.Failed)?.operation ==
                                        "development-tools-install",
                                languageServersInstalled = app.localRuntimeManager.languageServersInstalled(),
                                onStartSetup = { agents, installFullDevelopmentTools, installLanguageServers ->
                                    // Ticking Claude Code or Antigravity next to OpenCode used to install
                                    // neither of them: the two branches below were guarded on OpenCode
                                    // *not* being selected, and the OpenCode path never received the
                                    // selection at all, so it provisioned OpenCode alone. One install now
                                    // carries the whole selection, which is what LocalRuntimeInstaller
                                    // already knew how to do - and it must stay one install, because a
                                    // second one would race it for the same staging directory.
                                    if (com.yugahashimoto.andcode.runtime.LocalAgent.OPEN_CODE in agents) {
                                        workspaceViewModel.setupLocalRuntime(agents, installFullDevelopmentTools, installLanguageServers)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.ANTIGRAVITY in agents) {
                                        app.antigravityController.install(agents, installFullDevelopmentTools, installLanguageServers)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.CODEX in agents) {
                                        // No OpenCode to carry the install: Codex's own install provisions
                                        // the shared environment and every other selected agent with it.
                                        app.codexController.install(agents, installFullDevelopmentTools, installLanguageServers)
                                    } else if (com.yugahashimoto.andcode.runtime.LocalAgent.CLAUDE_CODE in agents) {
                                        workspaceViewModel.installClaudeCode(installFullDevelopmentTools, installLanguageServers)
                                    }
                                },
                                onSelectClaudePermissionMode = { mode ->
                                    workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
                                },
                                onBeginClaudeSignIn = workspaceViewModel::beginClaudeSignIn,
                                onSubmitClaudeSignInCode = workspaceViewModel::submitClaudeSignInCode,
                                onCancelClaudeSignIn = workspaceViewModel::cancelClaudeSignIn,
                                onSignOutClaude = workspaceViewModel::signOutClaude,
                                onBeginAntigravitySignIn = app.antigravityController::beginAuth,
                                onSubmitAntigravitySignInCode = app.antigravityController::submitAuthCode,
                                onCancelAntigravitySignIn = app.antigravityController::cancelAuth,
                                onSignOutAntigravity = app.antigravityController::logout,
                                codex = codexState,
                                codexSignInDialog = codexSignInDialog,
                                codexSignIn =
                                    CodexSignInActions(
                                        onOpen = codexSignInViewModel::open,
                                        onSelectMethod = codexSignInViewModel::selectMethod,
                                        onApiKeyChange = codexSignInViewModel::updateApiKey,
                                        onSubmit = codexSignInViewModel::submit,
                                        onDismiss = codexSignInViewModel::dismiss,
                                        onLaunchBrowser = { url -> UrlLauncher.openUrl(context, url) },
                                    ),
                                onSignOutCodex = app.codexController::signOut,
                                onRefreshCodexState = app.codexController::refresh,
                                onSelectAntigravityPermissionMode = { mode ->
                                    app.antigravityController.setPermissionMode(mode, chatState.sessionId)
                                },
                                onOpenUrl = { url ->
                                    UrlLauncher.openUrl(context, url)
                                },
                                settingsState = settingsState,
                                onOpenProviderAuth = settingsViewModel::openProviderAuth,
                                onSelectProviderAuthMethod = settingsViewModel::selectProviderAuthMethod,
                                onProviderAuthInput = settingsViewModel::updateProviderAuthInput,
                                onProviderApiKey = settingsViewModel::updateProviderApiKey,
                                onSubmitProviderAuth = settingsViewModel::submitProviderAuth,
                                onCompleteProviderOAuth = settingsViewModel::completeProviderOAuth,
                                onDisconnectProvider = settingsViewModel::disconnectProvider,
                                onDismissProviderAuth = settingsViewModel::dismissProviderAuth,
                                onRefreshProviderAuth = settingsViewModel::refreshProviderAuthIfIdle,
                                onRefreshCatalog = app.catalogRepository::refreshProvidersOnly,
                                onRefreshClaudeState = workspaceViewModel::refreshClaudeCode,
                                onRefreshAntigravityState = app.antigravityController::refresh,
                                onConnectGitHub = { settingsViewModel.beginGitHubDeviceFlow() },
                                onOpenGitHubVerification = { url ->
                                    UrlLauncher.openUrl(context, url)
                                },
                                onDisconnectGitHub = settingsViewModel::disconnectGitHub,
                                onBack = { navController.popBackStack() },
                                onFinish = completeOnboardingAndGoToChat,
                            )
                        }

                        composable(ROUTE_CHAT) {
                            // The folder the Terminal row opens in, and the one whose actions the panel lists.
                            val actionsDirectory = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                            val actionsShown = actionsDirectory != null && projectActionsState.directory == actionsDirectory
                            val chatIsLocal = selectedRuntime?.kind == BackendKind.LOCAL
                            // Agents reaching the open chat: a chat on this device that the user can change.
                            val chatRuntime = selectedRuntime
                            val agentChatGrants =
                                if (chatIsLocal && chatRuntime != null && chatState.manageableChatId != null) {
                                    chatState.sessionId?.let { sessionId ->
                                        preferences.agentChatGrants[AgentChatGrantCodec.chatKey(chatRuntime.id, sessionId)]
                                            ?.let { AgentChatGrants.of(it) }
                                    } ?: AgentChatGrants()
                                } else {
                                    null
                                }
                            ChatRoute(
                                deps =
                                    ChatRouteDeps(
                                        app,
                                        navController,
                                        chatViewModel,
                                        settingsViewModel,
                                        workspaceViewModel,
                                        repositoryGit,
                                    ),
                                state =
                                    ChatRouteState(
                                        chat = chatState,
                                        settings = settingsState,
                                        workspace = workspaceState,
                                        antigravity = antigravityState,
                                        activity = activityState,
                                        preferences = preferences,
                                        runtime = selectedRuntime,
                                        runtimeTargets = runtimeTargets,
                                        subagents = subagentInfos,
                                    ),
                                fallbackProviderId = fallbackProviderId,
                                fallbackModelId = fallbackModelId,
                                preview =
                                    ChatPreviewProps(
                                        state = previewState,
                                        available = selectedRuntime?.agent != null,
                                        targets = reopenPreviewTargets.takeIf { selectedRuntime?.agent != null }.orEmpty(),
                                        isForeground = appForeground,
                                        workspaceDir = previewWorkspaceDir,
                                        actions =
                                            ChatPreviewActions(
                                                onRequested = { target -> showPreview(target) },
                                                onMinimize = ::collapseActivePreview,
                                                onRestore = {
                                                    (previewState as? PreviewUiState.Collapsed)?.let {
                                                        previewState =
                                                            PreviewUiState.Active(
                                                                it.target,
                                                            )
                                                    }
                                                },
                                                onExpand = { target ->
                                                    when (target) {
                                                        is PreviewTarget.Url -> {
                                                            collapseActivePreview()
                                                            navController.navigate(guestBrowserRoute(target.url)) { launchSingleTop = true }
                                                        }
                                                        // A static site expands in the card's own full-screen view.
                                                        is PreviewTarget.Static -> Unit
                                                    }
                                                },
                                                onClose = { previewState = PreviewUiState.None },
                                            ),
                                    ),
                                waiting =
                                    ChatRouteWaiting(
                                        session = pendingSession,
                                        findRequest = pendingFindRequest,
                                        clearSession = { pendingSession = null },
                                        clearFindRequest = { pendingFindRequest = null },
                                    ),
                                actions =
                                    ChatRouteActions(
                                        onSwitchRuntime = switchChatRuntime,
                                        onAttach = { attachmentLauncher.launch("*/*") },
                                        onMic = requestVoiceInput,
                                        onOpenDrawer = { openDrawer() },
                                        importScope = voiceScope,
                                        onRenameChat = renameChat,
                                        onArchiveChat = archiveOpenChat,
                                        onDeleteChat = deleteOpenChat,
                                        onStopVoice = ::stopVoiceInput,
                                    ),
                                tools =
                                    ChatToolsProps(
                                        state =
                                            SessionToolsUiState(
                                                runningPreviewTargets = runningPreviewTargets,
                                                workspaceLabel = actionsDirectory,
                                                isLocalRuntime = chatIsLocal,
                                                git = chatToolsGit.summaryFor(actionsDirectory).takeIf { chatIsLocal },
                                                // Only the rows of the project on screen: the list may still be
                                                // the previous chat's until the panel's refresh has read this one.
                                                projectActions = projectActionsState.actions.takeIf { actionsShown }.orEmpty(),
                                                projectActionsMalformed = projectActionsState.projectFileMalformed && actionsShown,
                                                agentChatEnabled = preferences.agentChatEnabled,
                                                agentChatGrants = agentChatGrants,
                                            ),
                                        actions =
                                            SessionToolsActions(
                                                onOpenPreview = { target -> showPreview(target) },
                                                onOpenPreviewInBrowser = { target ->
                                                    collapseActivePreview()
                                                    navController.navigate(guestBrowserRoute(target.url)) { launchSingleTop = true }
                                                },
                                                onOpenFiles = {
                                                    val matched = actionsDirectory?.let { chatWorkspaceRef(it, workspaceState.workspaces) }
                                                    if (matched != null) {
                                                        selectedWorkspace = matched
                                                        navController.navigate(WORKSPACE_DETAIL_ROUTE) { launchSingleTop = true }
                                                    } else {
                                                        navController.navigate(ROUTE_WORKSPACES) { launchSingleTop = true }
                                                    }
                                                },
                                                onOpenBrowser = {
                                                    collapseActivePreview()
                                                    navController.navigate(guestBrowserRoute("")) { launchSingleTop = true }
                                                },
                                                onOpenTerminal = {
                                                    navController.navigate(terminalRoute(actionsDirectory)) { launchSingleTop = true }
                                                },
                                                onRefreshPreviewAvailability = { previewProbeNonce += 1 },
                                                onOpenSourceControl =
                                                    actionsDirectory?.takeIf { chatIsLocal }?.let { path ->
                                                        {
                                                            // Source control works on the selected project,
                                                            // so the chat's folder becomes it.
                                                            selectedWorkspace = chatWorkspaceRef(path, workspaceState.workspaces)
                                                            navController.navigate(ROUTE_GIT) { launchSingleTop = true }
                                                        }
                                                    },
                                                onOpenProcesses = {
                                                    navController.navigate(ROUTE_SETTINGS_PROCESSES) { launchSingleTop = true }
                                                },
                                                onOpenUsage = { navController.navigate(ROUTE_USAGE) { launchSingleTop = true } },
                                                onRefreshProjectActions = { projectActionsViewModel.refresh(actionsDirectory) },
                                                onRefreshGit = { chatToolsGit.refresh(actionsDirectory, chatIsLocal) },
                                                onRunProjectAction = projectActionsViewModel::select,
                                                onSetAgentChatAccess = { access: AgentChatAccess ->
                                                    val runtimeId = chatRuntime?.id
                                                    val sessionId = chatState.manageableChatId
                                                    if (runtimeId != null && sessionId != null) {
                                                        app.preferences.setAgentChatAccess(runtimeId, sessionId, access)
                                                    }
                                                },
                                            ),
                                    ),
                            )
                            ProjectActionsOverlay(state = projectActionsState, viewModel = projectActionsViewModel)
                            LaunchedEffect(projectActionsState.terminalRequest) {
                                val request = projectActionsState.terminalRequest ?: return@LaunchedEffect
                                projectActionsViewModel.consumeTerminalRequest()
                                navController.navigate(terminalRoute(request.directory, request.command)) { launchSingleTop = true }
                            }
                        }

                        settingsNavGraph(
                            navController = navController,
                            settingsViewModel = settingsViewModel,
                            languageServersInstalled = { app.localRuntimeManager.languageServersAvailable() },
                            languageServersUsable = { app.localRuntimeManager.sharedSandboxAgentInstalled() },
                            notificationsEnabled = { notificationsEnabled },
                            onToggleNotifications = { enabled ->
                                notificationsEnabled = enabled
                                if (enabled && android.os.Build.VERSION.SDK_INT >= 33) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            appVersion = appVersion,
                            onOpenDrawer = { openDrawer() },
                            onOpenAssistantSettings = onOpenAssistantSettings,
                            assistantActive = { assistantActive },
                            runtimeTargets = { runtimeTargets },
                            workspaces = { workspaceState.workspaces },
                            onShowDiagnostics = { showDiagnostics = true },
                            preferences = { preferences },
                            appPreferences = app.preferences,
                            runtimeRegistry = app.runtimeRegistry,
                            context = context,
                            hasMicrophonePermission = { hasMicrophonePermission() },
                            claude = { workspaceState.claude },
                            claudeActions =
                                ClaudeSettingsActions(
                                    onInstall = workspaceViewModel::installClaudeCode,
                                    onUpdate = workspaceViewModel::updateClaudeCode,
                                    onSelectPermissionMode = { mode ->
                                        workspaceViewModel.setClaudePermissionMode(mode, chatState.sessionId)
                                    },
                                    onSignIn = workspaceViewModel::beginClaudeSignIn,
                                    onSubmitCode = workspaceViewModel::submitClaudeSignInCode,
                                    onCancelSignIn = workspaceViewModel::cancelClaudeSignIn,
                                    onSignOut = workspaceViewModel::signOutClaude,
                                    onRemove = workspaceViewModel::uninstallClaudeCode,
                                    // The settings screen edits the default new chats get, so it
                                    // passes no session: handing it the open chat's id would also
                                    // rewrite that chat's own snapshot as a side effect. Per-chat
                                    // switching lives on the composer chip above, which passes the
                                    // session on purpose.
                                    onSelectSystemPrompt = { presetId ->
                                        workspaceViewModel.selectClaudeSystemPrompt(presetId)
                                    },
                                    onSaveSystemPromptPreset = { name, prompt, id ->
                                        workspaceViewModel.saveClaudeSystemPromptPreset(name, prompt, id)
                                    },
                                    onDeleteSystemPromptPreset = workspaceViewModel::deleteClaudeSystemPromptPreset,
                                    onBlockCommand = workspaceViewModel::blockClaudeCommand,
                                    onForgetCommandRule = workspaceViewModel::forgetClaudeCommandRule,
                                    onSetToolClassAllowed = workspaceViewModel::setClaudeToolClassAllowed,
                                    onRefreshApprovalHistory = workspaceViewModel::refreshClaudeApprovalHistory,
                                    onClearApprovalHistory = workspaceViewModel::clearClaudeApprovalHistory,
                                    onSetKeepEditsInProject = workspaceViewModel::setClaudeKeepEditsInProject,
                                    onSetCheck = workspaceViewModel::setClaudeCheck,
                                ),
                            antigravity = { antigravityState },
                            antigravityActions =
                                com.yugahashimoto.andcode.ui.navigation.AntigravitySettingsActions(
                                    onInstall = app.antigravityController::install,
                                    onUpdate = app.antigravityController::update,
                                    onSelectPermissionMode = { mode ->
                                        app.antigravityController.setPermissionMode(mode, chatState.sessionId)
                                    },
                                    onSignIn = app.antigravityController::beginAuth,
                                    onSubmitCode = app.antigravityController::submitAuthCode,
                                    onCancelSignIn = app.antigravityController::cancelAuth,
                                    onSignOut = app.antigravityController::logout,
                                    onRemove = app.antigravityController::uninstall,
                                ),
                            onRequestWakeWordPermission = {
                                startWakeWordAfterPermission = true
                                microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            },
                            onOpenProjectInstructions = { agent ->
                                val file = ProjectInstructions.fileFor(agent)
                                val runtime = selectedRuntime
                                val path = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                if (runtime == null || path == null || !runtime.capabilities.fileEditing) {
                                    Toast.makeText(context, R.string.project_instructions_no_project, Toast.LENGTH_LONG).show()
                                } else if (!ProjectInstructions.readableBy(agent, path)) {
                                    Toast.makeText(context, R.string.project_instructions_not_shared, Toast.LENGTH_LONG).show()
                                } else {
                                    drawerScope.launch {
                                        if (!ProjectInstructions.prepare(app.commandRunner, path, file)) {
                                            Toast.makeText(
                                                context,
                                                context.getString(R.string.project_instructions_failed, file),
                                                Toast.LENGTH_LONG,
                                            ).show()
                                            return@launch
                                        }
                                        // The editor edits inside the selected workspace only.
                                        selectedWorkspace = workspaceState.workspaces.firstOrNull { it.path == path }
                                            ?: WorkspaceRef(id = path, name = path.substringAfterLast('/'), path = path)
                                        navController.navigate(codeViewerRoute(runtime.id, path, file))
                                    }
                                }
                            },
                            projectPrompts = {
                                val runtime = selectedRuntime
                                val path = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                ProjectPromptsState(
                                    name = path?.trimEnd('/')?.substringAfterLast('/')?.ifEmpty { path },
                                    prompts = chatState.repoPrompts,
                                    // Files are made and opened in the shared guest, which an Antigravity
                                    // chat outside it would never see (ProjectInstructions.readableBy).
                                    editable =
                                        path != null &&
                                            runtime?.capabilities?.fileEditing == true &&
                                            runtime.agent?.let { ProjectInstructions.readableBy(it, path) } != false,
                                )
                            },
                            onCopyPromptToProject = { prompt ->
                                val path = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                if (path == null || selectedRuntime?.capabilities?.fileEditing != true) {
                                    Toast.makeText(context, R.string.saved_prompts_no_project, Toast.LENGTH_LONG).show()
                                } else {
                                    drawerScope.launch {
                                        val file = RepoPrompts.pathFor(prompt.name)
                                        val message =
                                            when (ProjectPromptFiles.copy(app.commandRunner, path, prompt)) {
                                                ProjectPromptFiles.CopyResult.COPIED -> {
                                                    chatViewModel.refreshRepoPrompts()
                                                    context.getString(R.string.saved_prompts_copied, file)
                                                }
                                                ProjectPromptFiles.CopyResult.EXISTS ->
                                                    context.getString(R.string.saved_prompts_copy_exists, file)
                                                ProjectPromptFiles.CopyResult.FAILED ->
                                                    context.getString(R.string.saved_prompts_copy_failed, file)
                                            }
                                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            onOpenProjectPrompt = { prompt ->
                                val runtime = selectedRuntime
                                val path = chatState.sessionDirectory ?: chatState.selectedWorkspacePath
                                val file = prompt.source
                                if (runtime?.capabilities?.fileEditing == true && path != null && file != null) {
                                    // The editor edits inside the selected workspace only.
                                    selectedWorkspace = workspaceState.workspaces.firstOrNull { it.path == path }
                                        ?: WorkspaceRef(id = path, name = path.substringAfterLast('/'), path = path)
                                    navController.navigate(codeViewerRoute(runtime.id, path, file))
                                }
                            },
                        )

                        activityNavGraph(
                            app = app,
                            navController = navController,
                            inboxViewModel = inboxViewModel,
                            inboxState = { inboxState },
                            pendingSearchQuery = { pendingSearchQuery },
                            onFindRequest = { pendingFindRequest = it },
                            openSessionInChat = ::openSessionInChat,
                            relativeTime = { relativeTimeLabel(context, it) },
                        )

                        scheduleNavGraph(
                            app = app,
                            navController = navController,
                            scheduleViewModel = scheduleViewModel,
                            settingsViewModel = settingsViewModel,
                            workspaceViewModel = workspaceViewModel,
                            openDrawer = ::openDrawer,
                            openSessionInChat = ::openSessionInChat,
                        )

                        workspaceNavGraph(
                            navController = navController,
                            workspaceViewModel = workspaceViewModel,
                            selectedWorkspace = { selectedWorkspace },
                            onSelectWorkspace = { selectedWorkspace = it },
                            selectedRuntime = { selectedRuntime },
                            app = app,
                            onImportFolder = { workspaceImportLauncher.launch(null) },
                            onShowCloneDialog = { showCloneDialog = true },
                            completeOnboardingAndGoToChat = completeOnboardingAndGoToChat,
                        )
                    }
                }
            }

            if (showCloneDialog) {
                GithubCloneDialog(
                    githubConfigured = !app.settings.githubToken.isNullOrBlank(),
                    onClone = { url ->
                        val name = url.trim().removeSuffix("/").removeSuffix(".git").substringAfterLast('/')
                        // A clone can run for as long as the repository takes to fetch, entirely on the
                        // runtime's proot process, so it needs its own lease the same way an install or
                        // scheduled run does - nothing else already tracks this as active work.
                        app.runtimeWork.withLease("git-clone") {
                            withContext(Dispatchers.IO) { app.gitCloneRepository.clone(url, name) }
                        }
                    },
                    onListRepos = { settingsViewModel.listGitHubRepos() },
                    onCloned = { serverPath ->
                        workspaceViewModel.addProject(serverPath)
                        workspaceViewModel.refresh()
                        chatViewModel.newSession()
                        chatViewModel.selectWorkspace(serverPath)
                    },
                    onDismiss = { showCloneDialog = false },
                )
            }

            if (showDiagnostics) {
                val runtimeStateFlow =
                    remember(selectedRuntime) {
                        selectedRuntime?.state ?: MutableStateFlow(RuntimeState.Disconnected)
                    }
                val runtimeState = runtimeStateFlow.collectAsState().value
                DiagnosticsSheet(
                    onDismiss = { showDiagnostics = false },
                    appVersion = BuildConfig.VERSION_NAME,
                    connectionStatus =
                        when (runtimeState) {
                            is RuntimeState.Connected -> stringResource(R.string.connected_label)
                            RuntimeState.Connecting -> stringResource(R.string.runtime_status_starting)
                            else -> stringResource(R.string.disconnected_label)
                        },
                    runtimeStatus =
                        when (runtimeState) {
                            RuntimeState.Disconnected -> stringResource(R.string.disconnected_label)
                            RuntimeState.Connecting -> stringResource(R.string.runtime_status_starting)
                            is RuntimeState.Connected -> stringResource(R.string.connected_version, runtimeState.version)
                            is RuntimeState.Unavailable -> runtimeState.reason
                            is RuntimeState.Failed -> runtimeState.message
                        },
                )
            }

            // A built-in MCP server that is off until the user agrees: asked once each, and never over
            // onboarding, a crash report or another dialog.
            val pendingMcpOptIn =
                if (currentRoute != null &&
                    currentRoute != ROUTE_ONBOARDING &&
                    app.settings.onboardingCompleted &&
                    lastCrash == null &&
                    !showDiagnostics &&
                    !showCloneDialog
                ) {
                    BuiltInMcpOptInCatalog.nextPendingPrompt(preferences)
                } else {
                    null
                }
            if (pendingMcpOptIn != null) {
                AlertDialog(
                    onDismissRequest = { app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id) },
                    title = { Text(stringResource(pendingMcpOptIn.titleRes)) },
                    text = { Text(stringResource(pendingMcpOptIn.descriptionRes)) },
                    confirmButton = {
                        Button(
                            onClick = {
                                pendingMcpOptIn.setEnabled(app.preferences, true)
                                app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id)
                            },
                        ) {
                            Text(stringResource(R.string.mcp_opt_in_enable))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { app.preferences.markMcpOptInPrompted(pendingMcpOptIn.id) }) {
                            Text(stringResource(R.string.mcp_opt_in_keep_off))
                        }
                    },
                )
            }

            if (showAndroidControlSetup) {
                AndroidControlSetupSheet(
                    status = rememberAndroidControlStatus(),
                    onOpenAccessibility = {
                        showAndroidControlSetup = false
                        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    },
                    onOpenNotificationAccess = {
                        showAndroidControlSetup = false
                        runCatching { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                    },
                    onOpenAdb = {
                        showAndroidControlSetup = false
                        navController.navigate(ADB_SETTINGS_ROUTE) { launchSingleTop = true }
                    },
                    onDismiss = { showAndroidControlSetup = false },
                )
            }
        }
    }
}
