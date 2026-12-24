package com.yugahashimoto.andcode.data.settings

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.defaultAgentName
import com.yugahashimoto.andcode.core.api.selectablePrimaryAgents
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.feature.agentchat.AgentChatLimits
import com.yugahashimoto.andcode.feature.assistant.TtsTuning
import com.yugahashimoto.andcode.feature.chat.CompactionMode
import com.yugahashimoto.andcode.feature.chat.CompactionPolicy
import com.yugahashimoto.andcode.feature.wakeword.WakeWordGrammar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AppPreferences(
    val providerId: String? = null,
    val modelId: String? = null,
    val agentId: String? = null,
    val ttsEnabled: Boolean = true,
    val ttsProvider: String = "android",
    val ttsAndroidEngine: String? = null,
    val ttsSpeechRate: Float = 1.0f,
    val ttsPitch: Float = 1.0f,
    val ttsOpenAiApiKey: String = "",
    val ttsOpenAiVoice: String = "alloy",
    val ttsOpenAiModel: String = "gpt-4o-mini-tts",
    val ttsElevenLabsApiKey: String = "",
    val ttsElevenLabsVoiceId: String = "",
    val ttsElevenLabsModel: String = "eleven_multilingual_v2",
    val ttsBargeInEnabled: Boolean = true,
    val continuousConversation: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val wakeWordPhrase: String = WakeWordGrammar.DEFAULT_PHRASE,
    val wakeWordSensitivity: Float = 0.7f,
    val wakeWordModelLanguage: String? = null,
    val autoAcceptPermissions: Boolean = false,
    val favoriteModelKeys: Set<String> = emptySet(),
    val recentModelKeys: List<String> = emptyList(),
    val hiddenModelKeys: Set<String> = emptySet(),
    val theme: String = "dark",
    val uiFontSize: Int = 16,
    val codeFontSize: Int = 12,
    val syntaxTheme: String = "one-dark",
    val toolCallDetailLevel: String = "detailed",
    val autoExpandReasoning: Boolean = false,
    /** Codex fast mode: null follows each model's default, otherwise the user's explicit choice. */
    val codexFastMode: Boolean? = null,
    /** Claude Code ultracode: standing multi-agent workflows on models that support it. */
    val claudeUltracode: Boolean = false,
    /** The thinking level last picked for each model, keyed `provider/model`; a missing model runs at its default. */
    val thinkingLevelsByModel: Map<String, String> = emptyMap(),
    /** List-price estimates on the usage page; off also stops the weekly price-list fetch. */
    val estimateAtListPrices: Boolean = true,
    val sendBehavior: String = "interrupt",
    val enterToSend: Boolean = false,
    val hapticsEnabled: Boolean = true,
    /** Code navigation asks a language server already installed in the project or guest (off: name matching only). */
    val languageServersEnabled: Boolean = false,
    /** Whether agents may drive the Guest Browser over DevTools while it is open. */
    val agentBrowserControl: Boolean = true,
    /** Ask for the device's biometric or screen lock when the app opens or comes back. */
    val biometricLockEnabled: Boolean = false,
    /** Also ask before each message is sent; only meaningful with [biometricLockEnabled]. */
    val biometricLockOnSendEnabled: Boolean = false,
    val pinnedSessionIds: Set<String> = emptySet(),
    /**
     * When a chat was last restored from the Archive. Auto-archive counts that as activity, so a
     * chat brought back on purpose is not archived again by the next pass.
     */
    val restoredSessionTimes: Map<String, Long> = emptyMap(),
    val savedPrompts: List<SavedPrompt> = emptyList(),
    val sidebarGrouping: String = "project",
    val workspaceTitleSource: String = "title",
    val language: String = "system",
    val liveTranscriptEnabled: Boolean = false,
    val analyticsEnabled: Boolean = false,
    /** Extra instructions appended to every agent's shared AndCode context. */
    val agentInstructions: String = "",
    /** Project actions for every project, as `.and-code/actions.json` text; see [SecureSettingsRepository.globalProjectActions]. */
    val globalProjectActions: String = "",
    val androidDeviceControlEnabled: Boolean = false,
    val androidApkInstallEnabled: Boolean = false,
    val androidAgentDisplayEnabled: Boolean = false,
    /** Lets agents reach other chats through the `and-code-sessions` MCP server; off until the user turns it on. */
    val agentChatEnabled: Boolean = false,
    /** How many messages agents answering each other may pass along before the next is refused; see [AgentChatLimits]. */
    val agentChatMaxHops: Int = AgentChatLimits.DEFAULT_MAX_HOPS,
    /** Per chat (`runtimeId/sessionId`), what agents may do there without asking; see [AgentChatGrants]. */
    val agentChatGrants: Map<String, Set<AgentChatGrant>> = emptyMap(),
    val promptedMcpOptInIds: Set<String> = emptySet(),
    val localRuntimeIdleStopEnabled: Boolean = true,
    val autoArchiveStaleEnabled: Boolean = false,
    val autoArchiveStaleDays: Int = 30,
    val autoArchiveMaxSessionsEnabled: Boolean = false,
    val autoArchiveMaxSessions: Int = 50,
    val compactionMode: String = "auto",
    val compactionThresholdPercent: Int = 90,
    /** Opt-in: shows the drawer action to import Claude Code sessions started in the terminal. */
    val claudeImportTerminalSessionsEnabled: Boolean = false,
    /** Opt-in: floats the running chat's task list over other apps; see the overlay feature. */
    val floatingTodoOverlayEnabled: Boolean = false,
)

class AppPreferencesRepository(
    private val settings: SecureSettingsRepository,
) {
    private val mutableState =
        MutableStateFlow(
            AppPreferences(
                providerId = settings.selectedProviderId,
                modelId = settings.selectedModelId,
                agentId = settings.selectedAgentId,
                ttsEnabled = settings.ttsEnabled,
                ttsProvider = settings.ttsProvider,
                ttsAndroidEngine = settings.ttsAndroidEngine,
                ttsSpeechRate = settings.ttsSpeechRate,
                ttsPitch = settings.ttsPitch,
                ttsOpenAiApiKey = settings.ttsOpenAiApiKey,
                ttsOpenAiVoice = settings.ttsOpenAiVoice,
                ttsOpenAiModel = settings.ttsOpenAiModel,
                ttsElevenLabsApiKey = settings.ttsElevenLabsApiKey,
                ttsElevenLabsVoiceId = settings.ttsElevenLabsVoiceId,
                ttsElevenLabsModel = settings.ttsElevenLabsModel,
                ttsBargeInEnabled = settings.ttsBargeInEnabled,
                continuousConversation = settings.continuousConversation,
                wakeWordEnabled = settings.wakeWordEnabled,
                wakeWordPhrase = settings.wakeWordPhrase,
                wakeWordSensitivity = settings.wakeWordSensitivity,
                wakeWordModelLanguage = settings.wakeWordModelLanguage,
                autoAcceptPermissions = settings.autoAcceptPermissions,
                hapticsEnabled = settings.hapticsEnabled,
                languageServersEnabled = settings.languageServersEnabled,
                favoriteModelKeys = settings.favoriteModelKeys,
                pinnedSessionIds = settings.pinnedSessionIds,
                restoredSessionTimes = settings.restoredSessionTimes,
                recentModelKeys = settings.recentModelKeys,
                hiddenModelKeys = settings.hiddenModelKeys,
                theme = settings.theme,
                uiFontSize = settings.uiFontSize,
                codeFontSize = settings.codeFontSize,
                syntaxTheme = settings.syntaxTheme,
                toolCallDetailLevel = settings.toolCallDetailLevel,
                autoExpandReasoning = settings.autoExpandReasoning,
                codexFastMode = settings.codexFastMode,
                claudeUltracode = settings.claudeUltracode,
                thinkingLevelsByModel = ThinkingLevelMemory.decode(settings.thinkingLevelsByModelJson),
                estimateAtListPrices = settings.estimateAtListPrices,
                sendBehavior = settings.sendBehavior,
                enterToSend = settings.enterToSend,
                agentBrowserControl = settings.agentBrowserControl,
                biometricLockEnabled = settings.biometricLockEnabled,
                biometricLockOnSendEnabled = settings.biometricLockOnSendEnabled,
                savedPrompts = SavedPromptCodec.decode(settings.savedPromptsJson),
                sidebarGrouping = settings.sidebarGrouping,
                workspaceTitleSource = settings.workspaceTitleSource,
                language = settings.language,
                liveTranscriptEnabled = settings.liveTranscriptEnabled,
                analyticsEnabled = settings.analyticsEnabled,
                agentInstructions = settings.agentInstructions,
                globalProjectActions = settings.globalProjectActions,
                androidDeviceControlEnabled = settings.androidDeviceControlEnabled,
                androidApkInstallEnabled = settings.androidApkInstallEnabled,
                androidAgentDisplayEnabled = settings.androidAgentDisplayEnabled,
                agentChatEnabled = settings.agentChatEnabled,
                agentChatMaxHops = settings.agentChatMaxHops,
                agentChatGrants = AgentChatGrantCodec.decode(settings.agentChatGrants),
                promptedMcpOptInIds = settings.promptedMcpOptInIds,
                localRuntimeIdleStopEnabled = settings.localRuntimeIdleStopEnabled,
                autoArchiveStaleEnabled = settings.autoArchiveStaleEnabled,
                autoArchiveStaleDays = settings.autoArchiveStaleDays,
                autoArchiveMaxSessionsEnabled = settings.autoArchiveMaxSessionsEnabled,
                autoArchiveMaxSessions = settings.autoArchiveMaxSessions,
                compactionMode = settings.compactionMode,
                compactionThresholdPercent = settings.compactionThresholdPercent,
                claudeImportTerminalSessionsEnabled = settings.claudeImportTerminalSessionsEnabled,
                floatingTodoOverlayEnabled = settings.floatingTodoOverlayEnabled,
            ),
        )
    val state: StateFlow<AppPreferences> = mutableState.asStateFlow()

    fun selectModel(
        providerId: String?,
        modelId: String?,
    ) {
        settings.selectedProviderId = providerId
        settings.selectedModelId = modelId
        mutableState.update { it.copy(providerId = providerId, modelId = modelId) }
        if (providerId != null && modelId != null) {
            val key = "$providerId/$modelId"
            val updated = (listOf(key) + settings.recentModelKeys.filterNot { it == key }).take(3)
            settings.recentModelKeys = updated
            mutableState.update { it.copy(recentModelKeys = updated) }
        }
    }

    fun selectAgent(agentId: String?) {
        settings.selectedAgentId = agentId
        mutableState.update { it.copy(agentId = agentId) }
    }

    fun reconcile(
        catalog: ProviderCatalog,
        agents: List<OpenCodeAgent>,
    ) {
        val current = mutableState.value
        val reconciled =
            reconcileModelSelection(
                currentProviderId = current.providerId,
                currentModelId = current.modelId,
                catalog = catalog,
                recentModelKeys = settings.recentModelKeys,
            )
        if (reconciled != null &&
            (reconciled.providerId != current.providerId || reconciled.modelId != current.modelId)
        ) {
            selectModel(reconciled.providerId, reconciled.modelId)
        }
        val primaryAgents = agents.selectablePrimaryAgents()
        val agentId =
            current.agentId?.takeIf { selected -> primaryAgents.any { it.name == selected } }
                ?: agents.defaultAgentName()
        if (agentId != current.agentId) {
            selectAgent(agentId)
        }
    }

    fun setTtsEnabled(enabled: Boolean) {
        settings.ttsEnabled = enabled
        mutableState.update { it.copy(ttsEnabled = enabled) }
    }

    fun setTtsProvider(provider: String) {
        settings.ttsProvider = provider
        mutableState.update { it.copy(ttsProvider = provider) }
    }

    fun setTtsAndroidEngine(engine: String?) {
        settings.ttsAndroidEngine = engine
        mutableState.update { it.copy(ttsAndroidEngine = engine) }
    }

    // Clamped on the way in as well as on the way out: a value the sliders cannot produce would
    // otherwise sit in storage until the voice session tries to build a config from it and throws.
    fun setTtsSpeechRate(rate: Float) {
        val clamped = TtsTuning.rate(rate)
        settings.ttsSpeechRate = clamped
        mutableState.update { it.copy(ttsSpeechRate = clamped) }
    }

    fun setTtsPitch(pitch: Float) {
        val clamped = TtsTuning.pitch(pitch)
        settings.ttsPitch = clamped
        mutableState.update { it.copy(ttsPitch = clamped) }
    }

    fun setTtsOpenAiApiKey(apiKey: String) {
        settings.ttsOpenAiApiKey = apiKey
        mutableState.update { it.copy(ttsOpenAiApiKey = apiKey) }
    }

    fun setTtsOpenAiVoice(voice: String) {
        settings.ttsOpenAiVoice = voice
        mutableState.update { it.copy(ttsOpenAiVoice = voice) }
    }

    fun setTtsOpenAiModel(model: String) {
        settings.ttsOpenAiModel = model
        mutableState.update { it.copy(ttsOpenAiModel = model) }
    }

    fun setTtsElevenLabsApiKey(apiKey: String) {
        settings.ttsElevenLabsApiKey = apiKey
        mutableState.update { it.copy(ttsElevenLabsApiKey = apiKey) }
    }

    fun setTtsElevenLabsVoiceId(voiceId: String) {
        settings.ttsElevenLabsVoiceId = voiceId
        mutableState.update { it.copy(ttsElevenLabsVoiceId = voiceId) }
    }

    fun setTtsElevenLabsModel(model: String) {
        settings.ttsElevenLabsModel = model
        mutableState.update { it.copy(ttsElevenLabsModel = model) }
    }

    fun setTtsBargeInEnabled(enabled: Boolean) {
        settings.ttsBargeInEnabled = enabled
        mutableState.update { it.copy(ttsBargeInEnabled = enabled) }
    }

    fun setContinuousConversation(enabled: Boolean) {
        settings.continuousConversation = enabled
        mutableState.update { it.copy(continuousConversation = enabled) }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        settings.wakeWordEnabled = enabled
        mutableState.update { it.copy(wakeWordEnabled = enabled) }
    }

    fun setWakeWordPhrase(phrase: String) {
        settings.wakeWordPhrase = phrase
        mutableState.update { it.copy(wakeWordPhrase = phrase) }
    }

    fun setWakeWordSensitivity(sensitivity: Float) {
        val clamped = sensitivity.coerceIn(0f, 1f)
        settings.wakeWordSensitivity = clamped
        mutableState.update { it.copy(wakeWordSensitivity = clamped) }
    }

    fun setWakeWordModelLanguage(language: String?) {
        settings.wakeWordModelLanguage = language
        mutableState.update { it.copy(wakeWordModelLanguage = language) }
    }

    fun setAutoAcceptPermissions(enabled: Boolean) {
        settings.autoAcceptPermissions = enabled
        mutableState.update { it.copy(autoAcceptPermissions = enabled) }
    }

    fun toggleFavoriteModel(
        providerId: String,
        modelId: String,
    ) {
        val key = "$providerId/$modelId"
        val current = mutableState.value.favoriteModelKeys
        val updated = if (key in current) current - key else current + key
        settings.favoriteModelKeys = updated
        mutableState.update { it.copy(favoriteModelKeys = updated) }
    }

    fun setSessionsPinned(
        ids: Set<String>,
        pin: Boolean,
    ) {
        val updated = pinnedAfter(mutableState.value.pinnedSessionIds, ids, pin)
        settings.pinnedSessionIds = updated
        mutableState.update { it.copy(pinnedSessionIds = updated) }
    }

    /** Remembers that [ids] were restored from the Archive at [atMillis]; see [AppPreferences.restoredSessionTimes]. */
    fun markSessionsRestored(
        ids: Collection<String>,
        atMillis: Long = System.currentTimeMillis(),
    ) {
        if (ids.isEmpty()) return
        val updated = mutableState.value.restoredSessionTimes + ids.associateWith { atMillis }
        settings.restoredSessionTimes = updated
        mutableState.update { it.copy(restoredSessionTimes = updated) }
    }

    /** Drops the restore times of chats deleted or archived again, so the stored map does not keep growing. */
    fun forgetRestoredSessions(ids: Collection<String>) {
        val current = mutableState.value.restoredSessionTimes
        if (ids.none { it in current }) return
        val updated = current - ids.toSet()
        settings.restoredSessionTimes = updated
        mutableState.update { it.copy(restoredSessionTimes = updated) }
    }

    fun toggleModelVisibility(
        providerId: String,
        modelId: String,
    ) {
        val key = "$providerId/$modelId"
        val current = mutableState.value.hiddenModelKeys
        val updated = if (key in current) current - key else current + key
        settings.hiddenModelKeys = updated
        mutableState.update { it.copy(hiddenModelKeys = updated) }
    }

    fun setModelsVisible(
        providerId: String,
        modelIds: Collection<String>,
        visible: Boolean,
    ) {
        val current = mutableState.value.hiddenModelKeys
        val updated = withModelsVisible(current, providerId, modelIds, visible)
        if (updated == current) return
        settings.hiddenModelKeys = updated
        mutableState.update { it.copy(hiddenModelKeys = updated) }
    }

    fun setTheme(theme: String) {
        settings.theme = theme
        mutableState.update { it.copy(theme = theme) }
    }

    fun setUiFontSize(size: Int) {
        settings.uiFontSize = size
        mutableState.update { it.copy(uiFontSize = size) }
    }

    fun setCodeFontSize(size: Int) {
        settings.codeFontSize = size
        mutableState.update { it.copy(codeFontSize = size) }
    }

    fun setSyntaxTheme(theme: String) {
        settings.syntaxTheme = theme
        mutableState.update { it.copy(syntaxTheme = theme) }
    }

    fun setToolCallDetailLevel(level: String) {
        settings.toolCallDetailLevel = level
        mutableState.update { it.copy(toolCallDetailLevel = level) }
    }

    fun setAutoExpandReasoning(enabled: Boolean) {
        settings.autoExpandReasoning = enabled
        mutableState.update { it.copy(autoExpandReasoning = enabled) }
    }

    fun setCodexFastMode(enabled: Boolean?) {
        settings.codexFastMode = enabled
        mutableState.update { it.copy(codexFastMode = enabled) }
    }

    fun setClaudeUltracode(enabled: Boolean) {
        settings.claudeUltracode = enabled
        mutableState.update { it.copy(claudeUltracode = enabled) }
    }

    /** Remembers [level] as [providerId]'s [modelId] thinking level; null forgets it, back to the model's default. */
    fun setThinkingLevel(
        providerId: String,
        modelId: String,
        level: String?,
    ) {
        val key = ThinkingLevelMemory.key(providerId, modelId)
        val updated = ThinkingLevelMemory.with(mutableState.value.thinkingLevelsByModel, key, level)
        settings.thinkingLevelsByModelJson = ThinkingLevelMemory.encode(updated)
        mutableState.update { it.copy(thinkingLevelsByModel = updated) }
    }

    fun setEstimateAtListPrices(enabled: Boolean) {
        settings.estimateAtListPrices = enabled
        mutableState.update { it.copy(estimateAtListPrices = enabled) }
    }

    fun setSendBehavior(behavior: String) {
        settings.sendBehavior = behavior
        mutableState.update { it.copy(sendBehavior = behavior) }
    }

    fun setEnterToSend(enabled: Boolean) {
        settings.enterToSend = enabled
        mutableState.update { it.copy(enterToSend = enabled) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        settings.hapticsEnabled = enabled
        mutableState.update { it.copy(hapticsEnabled = enabled) }
    }

    fun setLanguageServersEnabled(enabled: Boolean) {
        settings.languageServersEnabled = enabled
        mutableState.update { it.copy(languageServersEnabled = enabled) }
    }

    fun setAgentBrowserControl(enabled: Boolean) {
        settings.agentBrowserControl = enabled
        mutableState.update { it.copy(agentBrowserControl = enabled) }
    }

    fun setBiometricLockEnabled(enabled: Boolean) {
        settings.biometricLockEnabled = enabled
        mutableState.update { it.copy(biometricLockEnabled = enabled) }
    }

    fun setBiometricLockOnSendEnabled(enabled: Boolean) {
        settings.biometricLockOnSendEnabled = enabled
        mutableState.update { it.copy(biometricLockOnSendEnabled = enabled) }
    }

    fun setSessionPinned(
        sessionId: String,
        pinned: Boolean,
    ) {
        val updated = if (pinned) settings.pinnedSessionIds + sessionId else settings.pinnedSessionIds - sessionId
        settings.pinnedSessionIds = updated
        mutableState.update { it.copy(pinnedSessionIds = updated) }
    }

    fun markSessionRestored(
        sessionId: String,
        atMillis: Long = System.currentTimeMillis(),
    ) {
        val updated = settings.restoredSessionTimes + (sessionId to atMillis)
        settings.restoredSessionTimes = updated
        mutableState.update { it.copy(restoredSessionTimes = updated) }
    }

    fun clearSessionRestored(sessionId: String) {
        if (sessionId !in settings.restoredSessionTimes) return
        val updated = settings.restoredSessionTimes - sessionId
        settings.restoredSessionTimes = updated
        mutableState.update { it.copy(restoredSessionTimes = updated) }
    }

    /** Drops everything kept about a deleted chat: its pin and its restore time. */
    fun forgetSession(sessionId: String) {
        if (sessionId in settings.pinnedSessionIds) setSessionPinned(sessionId, false)
        clearSessionRestored(sessionId)
    }

    /** Adds [prompt], or replaces the saved prompt with the same id. */
    fun saveSavedPrompt(prompt: SavedPrompt) {
        val current = mutableState.value.savedPrompts
        val updated =
            if (current.any { it.id == prompt.id }) {
                current.map { if (it.id == prompt.id) prompt else it }
            } else {
                current + prompt
            }
        storeSavedPrompts(updated)
    }

    fun deleteSavedPrompt(id: String) {
        storeSavedPrompts(mutableState.value.savedPrompts.filterNot { it.id == id })
    }

    private fun storeSavedPrompts(prompts: List<SavedPrompt>) {
        settings.savedPromptsJson = SavedPromptCodec.encode(prompts)
        mutableState.update { it.copy(savedPrompts = prompts) }
    }

    fun setSidebarGrouping(grouping: String) {
        settings.sidebarGrouping = grouping
        mutableState.update { it.copy(sidebarGrouping = grouping) }
    }

    fun setWorkspaceTitleSource(source: String) {
        settings.workspaceTitleSource = source
        mutableState.update { it.copy(workspaceTitleSource = source) }
    }

    fun setLanguage(language: String) {
        settings.language = language
        mutableState.update { it.copy(language = language) }
    }

    fun setLiveTranscriptEnabled(enabled: Boolean) {
        settings.liveTranscriptEnabled = enabled
        mutableState.update { it.copy(liveTranscriptEnabled = enabled) }
    }

    fun setAnalyticsEnabled(enabled: Boolean) {
        settings.analyticsEnabled = enabled
        com.yugahashimoto.andcode.core.diagnostics.AnalyticsReporter.setEnabled(enabled)
        com.yugahashimoto.andcode.core.diagnostics.CrashReporter.setEnabled(enabled)
        mutableState.update { it.copy(analyticsEnabled = enabled) }
    }

    fun setAgentInstructions(instructions: String) {
        settings.agentInstructions = instructions
        mutableState.update { it.copy(agentInstructions = instructions) }
    }

    fun setGlobalProjectActions(json: String) {
        settings.globalProjectActions = json
        mutableState.update { it.copy(globalProjectActions = json) }
    }

    fun setAndroidDeviceControlEnabled(enabled: Boolean) {
        settings.androidDeviceControlEnabled = enabled
        mutableState.update { it.copy(androidDeviceControlEnabled = enabled) }
    }

    fun setAndroidApkInstallEnabled(enabled: Boolean) {
        settings.androidApkInstallEnabled = enabled
        mutableState.update { it.copy(androidApkInstallEnabled = enabled) }
    }

    fun setAndroidAgentDisplayEnabled(enabled: Boolean) {
        settings.androidAgentDisplayEnabled = enabled
        mutableState.update { it.copy(androidAgentDisplayEnabled = enabled) }
    }

    fun setAgentChatEnabled(enabled: Boolean) {
        settings.agentChatEnabled = enabled
        mutableState.update { it.copy(agentChatEnabled = enabled) }
    }

    /** Grants or takes back one favour for a chat, as "Always allow" on an approval does. */
    fun setAgentChatGrant(
        runtimeId: String,
        sessionId: String,
        grant: AgentChatGrant,
        allowed: Boolean,
    ) = synchronized(agentChatGrantsLock) {
        val key = AgentChatGrantCodec.chatKey(runtimeId, sessionId)
        val current = mutableState.value.agentChatGrants[key].orEmpty()
        writeAgentChatGrants(mutableState.value.agentChatGrants + (key to if (allowed) current + grant else current - grant))
    }

    /** Puts a chat in one of the three states the Tools panel offers, replacing whatever it had. */
    fun setAgentChatAccess(
        runtimeId: String,
        sessionId: String,
        access: AgentChatAccess,
    ) = synchronized(agentChatGrantsLock) {
        val key = AgentChatGrantCodec.chatKey(runtimeId, sessionId)
        writeAgentChatGrants(mutableState.value.agentChatGrants + (key to AgentChatGrants.of(access).encode()))
    }

    /**
     * The grants are read, changed and written back as one map. An approval answered on a worker
     * thread and the Tools panel on the main one can change two chats at once, so each update is
     * kept whole.
     */
    private val agentChatGrantsLock = Any()

    /** Kept within what the Settings slider offers; see [AgentChatLimits.MAX_HOPS_CEILING]. */
    fun setAgentChatMaxHops(hops: Int) {
        val clamped = hops.coerceIn(1, AgentChatLimits.MAX_HOPS_CEILING)
        settings.agentChatMaxHops = clamped
        mutableState.update { it.copy(agentChatMaxHops = clamped) }
    }

    /** An ask with nothing else stored is the default, so it needs no entry. */
    private fun writeAgentChatGrants(grants: Map<String, Set<AgentChatGrant>>) {
        val stored = grants.filterValues { it.isNotEmpty() }
        settings.agentChatGrants = AgentChatGrantCodec.encode(stored)
        mutableState.update { it.copy(agentChatGrants = stored) }
    }

    fun markMcpOptInPrompted(mcpId: String) {
        setPromptedMcpOptInIds(settings.promptedMcpOptInIds + mcpId)
    }

    fun setPromptedMcpOptInIds(ids: Set<String>) {
        val copy = ids.toSet()
        settings.promptedMcpOptInIds = copy
        mutableState.update { it.copy(promptedMcpOptInIds = copy) }
    }

    fun setLocalRuntimeIdleStopEnabled(enabled: Boolean) {
        settings.localRuntimeIdleStopEnabled = enabled
        mutableState.update { it.copy(localRuntimeIdleStopEnabled = enabled) }
    }

    fun setAutoArchiveStaleEnabled(enabled: Boolean) {
        settings.autoArchiveStaleEnabled = enabled
        mutableState.update { it.copy(autoArchiveStaleEnabled = enabled) }
    }

    fun setAutoArchiveStaleDays(days: Int) {
        // Matches the slider range in SettingsScreenV2's dialog - keep the two in sync.
        val clamped = days.coerceIn(1, 180)
        settings.autoArchiveStaleDays = clamped
        mutableState.update { it.copy(autoArchiveStaleDays = clamped) }
    }

    fun setAutoArchiveMaxSessionsEnabled(enabled: Boolean) {
        settings.autoArchiveMaxSessionsEnabled = enabled
        mutableState.update { it.copy(autoArchiveMaxSessionsEnabled = enabled) }
    }

    fun setAutoArchiveMaxSessions(count: Int) {
        // Matches the slider range in SettingsScreenV2's dialog - keep the two in sync.
        val clamped = count.coerceIn(5, 500)
        settings.autoArchiveMaxSessions = clamped
        mutableState.update { it.copy(autoArchiveMaxSessions = clamped) }
    }

    fun setCompactionMode(mode: String) {
        settings.compactionMode = mode
        mutableState.update { it.copy(compactionMode = mode) }
    }

    fun setCompactionThresholdPercent(percent: Int) {
        val clamped =
            percent.coerceIn(CompactionPolicy.MIN_THRESHOLD_PERCENT, CompactionPolicy.MAX_THRESHOLD_PERCENT)
        settings.compactionThresholdPercent = clamped
        mutableState.update { it.copy(compactionThresholdPercent = clamped) }
    }

    fun compactionPolicy(): CompactionPolicy =
        CompactionPolicy(
            mode = CompactionMode.fromKey(state.value.compactionMode),
            thresholdPercent = state.value.compactionThresholdPercent,
        )

    fun setClaudeImportTerminalSessionsEnabled(enabled: Boolean) {
        settings.claudeImportTerminalSessionsEnabled = enabled
        mutableState.update { it.copy(claudeImportTerminalSessionsEnabled = enabled) }
    }

    fun setFloatingTodoOverlayEnabled(enabled: Boolean) {
        settings.floatingTodoOverlayEnabled = enabled
        mutableState.update { it.copy(floatingTodoOverlayEnabled = enabled) }
    }
}

internal data class ReconciledModelSelection(
    val providerId: String?,
    val modelId: String?,
)

internal fun reconcileModelSelection(
    currentProviderId: String?,
    currentModelId: String?,
    catalog: ProviderCatalog,
    recentModelKeys: List<String> = emptyList(),
): ReconciledModelSelection? {
    val connected = catalog.connected.toSet()
    val providers = catalog.all.filter { it.id in connected }
    if (providers.isEmpty()) return null

    fun modelsOf(providerId: String?) = providers.firstOrNull { it.id == providerId }?.models.orEmpty()

    if (currentProviderId != null && currentProviderId in connected) {
        val models = modelsOf(currentProviderId)
        val modelId =
            currentModelId?.takeIf { it in models }
                ?: catalog.default[currentProviderId]?.takeIf { it in models }
                ?: models.values.firstOrNull { it.status == null || it.status == "active" }?.id
        return ReconciledModelSelection(currentProviderId, modelId)
    }

    // A restart often reports only the default provider as connected before NVIDIA / Copilot /
    // DeepSeek credentials are applied. Overwriting the saved pick with that default is what made
    // configuration appear to reset after every restart.
    if (!currentProviderId.isNullOrBlank() && !currentModelId.isNullOrBlank()) {
        return null
    }

    val recent =
        recentModelKeys.asSequence()
            .mapNotNull { key -> key.substringBefore('/').takeIf { it in connected }?.to(key.substringAfter('/')) }
            .firstOrNull { (provider, model) -> model in modelsOf(provider) }
    val providerId =
        recent?.first
            ?: "opencode".takeIf { it in connected }
            ?: providers.firstOrNull()?.id
    val models = modelsOf(providerId)
    val modelId =
        recent?.second?.takeIf { providerId == recent.first && it in models }
            ?: providerId?.let { catalog.default[it] }?.takeIf { it in models }
            ?: models.values.firstOrNull { it.status == null || it.status == "active" }?.id
    return ReconciledModelSelection(providerId, modelId)
}

/** Returns [hiddenModelKeys] with every model in [modelIds] of [providerId] shown or hidden. */
internal fun withModelsVisible(
    hiddenModelKeys: Set<String>,
    providerId: String,
    modelIds: Collection<String>,
    visible: Boolean,
): Set<String> {
    val keys = modelIds.map { "$providerId/$it" }
    return if (visible) hiddenModelKeys - keys.toSet() else hiddenModelKeys + keys
}
