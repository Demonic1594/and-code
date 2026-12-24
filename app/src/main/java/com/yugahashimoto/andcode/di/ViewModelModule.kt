package com.yugahashimoto.andcode.di

import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.core.util.isActiveNetworkMetered
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.repository.PriceCatalogRepository
import com.yugahashimoto.andcode.data.settings.AppPreferencesRepository
import com.yugahashimoto.andcode.data.settings.SessionContinuityRepository
import com.yugahashimoto.andcode.data.settings.SessionEffortRepository
import com.yugahashimoto.andcode.feature.activity.ActivityViewModel
import com.yugahashimoto.andcode.feature.chat.ChatViewModel
import com.yugahashimoto.andcode.feature.chat.runtimeModelCatalogue
import com.yugahashimoto.andcode.feature.settings.SettingsViewModel
import com.yugahashimoto.andcode.feature.workspace.WorkspaceViewModel
import com.yugahashimoto.andcode.runtime.local.CustomProviderModelFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import java.io.File

val viewModelModule =
    module {

        viewModel {
            val app = androidContext().applicationContext as AndCodeApplication
            val preferences: AppPreferencesRepository = get()
            val settings: SecureSettingsRepository = get()
            ChatViewModel(
                // A chat's transcript is converted beside the main thread, which a long one froze.
                // Same wiring as the factory in ui/AndCodeApp.kt; keep the two in step.
                transcriptDispatcher = Dispatchers.Default,
                // Same toggle gate as the factory in ui/AndCodeApp.kt; keep the two in step.
                priceCatalog = {
                    get<PriceCatalogRepository>().catalog.value.takeIf {
                        get<com.yugahashimoto.andcode.data.settings.AppPreferencesRepository>().state.value.estimateAtListPrices
                    }
                },
                draftRepo = get(),
                continuityStore = SessionContinuityRepository(androidContext()),
                effortStore = SessionEffortRepository(androidContext()),
                pullRequestStatuses = get(),
                // Approvals the app raises itself (an agent asking to message another chat) are answered by
                // the service behind them, not by the runtime. Same wiring as the factory in ui/AndCodeApp.kt.
                appApprovals = app.appApprovals,
                // Same Codex fast-mode wiring as the factory in ui/AndCodeApp.kt; keep the two in step.
                onCodexFastModeChanged = preferences::setCodexFastMode,
                initialCodexFastMode = settings.codexFastMode,
                onClaudeUltracodeChanged = preferences::setClaudeUltracode,
                initialClaudeUltracode = settings.claudeUltracode,
                onThinkingLevelChanged = preferences::setThinkingLevel,
                initialThinkingLevels = preferences.state.value.thinkingLevelsByModel,
                initialSendBehavior = preferences.state.value.sendBehavior,
                compactionPolicy = preferences::compactionPolicy,
                isSessionRunning = { id -> id in app.activityRepository.state.value.activeSessionIds },
                // Kept in step with ui/AndCodeApp.kt: a chat restored from history validates its model
                // against the selected runtime's catalogue.
                runtimeCatalogue = {
                    runtimeModelCatalogue(
                        catalog = app.catalogRepository.state.value,
                        selectedRuntimeId = app.runtimeRegistry.selected.value?.id,
                        preferences = preferences.state.value,
                    )
                },
                // Kept in step with the hand-rolled factory in ui/AndCodeApp.kt: both construction
                // paths have to park the connection probe and stall watchdog while the app is
                // backgrounded, or whichever one the screen happens to use decides whether those
                // 30-second loops keep polling out of sight.
                awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
                foreground = app.appForeground.foreground,
                // Kept in step with ui/AndCodeApp.kt's factory.
                publishFloatingTodoOverlay = true,
                onFloatingTodoSnapshot = app.floatingTodoOverlay::publish,
                onFloatingTodoClear = app.floatingTodoOverlay::clear,
                floatingTodoOverlayEnabledFlow =
                    preferences.state.map { it.floatingTodoOverlayEnabled }.distinctUntilChanged(),
                floatingTodoDismissals = app.floatingTodoOverlay.dismissals,
                isMeteredNetwork = { isActiveNetworkMetered(app) },
                videoNotSupportedMessage = androidContext().getString(com.yugahashimoto.andcode.R.string.error_video_not_supported),
                rewindNothingMessage = androidContext().getString(com.yugahashimoto.andcode.R.string.rewind_nothing),
                historyLoadTimeoutMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.chat_history_load_timeout),
                subagentDefaultTitle = androidContext().getString(com.yugahashimoto.andcode.R.string.subagent_default_type),
                workspaceAttachmentNoteTemplate =
                    androidContext().getString(
                        com.yugahashimoto.andcode.R.string.chat_workspace_attachment_note,
                    ),
                // Read when shown, as in ui/AndCodeApp.kt: a language change keeps the view model.
                compactFailedMessage =
                    AppLanguage.stringResolver(androidContext(), com.yugahashimoto.andcode.R.string.chat_compact_failed),
                permissionNotAppliedMessage =
                    AppLanguage.stringResolver(androidContext(), com.yugahashimoto.andcode.R.string.permission_response_not_applied),
                questionAnswerRequiredMessage =
                    AppLanguage.stringResolver(androidContext(), com.yugahashimoto.andcode.R.string.question_answer_required),
                questionFailedMessage =
                    AppLanguage.stringResolver(androidContext(), com.yugahashimoto.andcode.R.string.question_failed),
            )
        }

        viewModel {
            WorkspaceViewModel(
                registry = get(),
                catalog = get(),
                localRuntimeManager = get(),
                localRuntimeController = get(),
                settings = get(),
                workspaceHostDir = File(androidContext().filesDir, "runtime/workspace"),
                incompleteConnectionMessage = androidContext().getString(com.yugahashimoto.andcode.R.string.connection_info_incomplete),
            )
        }

        viewModel {
            val app = androidContext().applicationContext as AndCodeApplication
            SettingsViewModel(
                catalog = get(),
                preferences = get(),
                credentials = get(),
                customProviders = get(),
                settings = get(),
                registry = get(),
                voskModels = get(),
                providerDisconnectRejectedMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_disconnect_rejected),
                githubTokenRejectedMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.github_token_rejected),
                githubUnreachableMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.github_unreachable),
                customProviderInvalidMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_invalid),
                modelFetcher = CustomProviderModelFetcher(get()),
                customProviderFetchNeedsBaseUrlMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_needs_base_url),
                customProviderFetchEmptyMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_empty),
                customProviderFetchFailedMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_custom_fetch_failed),
                providerApiKeyTimeoutMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_api_key_save_timeout),
                providerApiKeyRuntimeUnavailableMessage =
                    androidContext().getString(com.yugahashimoto.andcode.R.string.provider_api_key_runtime_unavailable),
                // Kept in step with ui/AndCodeApp.kt: GitHub sign-in waits for the user to come back
                // from the browser before it checks, because Android cuts a backgrounded app's network.
                awaitForeground = { app.appForeground.foreground.first { visible -> visible } },
            )
        }

        viewModel {
            ActivityViewModel(
                catalog = get(),
                activity = get(),
            )
        }
    }
