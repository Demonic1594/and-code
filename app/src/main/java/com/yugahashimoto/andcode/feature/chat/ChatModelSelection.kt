package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.data.settings.ThinkingLevelMemory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * The `serviceTier` a prompt carries for a model whose fast tier is [fastTier], given the user's
 * [fastMode] choice: null when the model has no fast tier or the choice still follows the model's
 * default (Codex decides), the tier when fast mode is on, and `"default"` when it was turned off on a
 * model that would otherwise run fast.
 */
internal fun codexServiceTier(
    fastTier: String?,
    fastMode: Boolean?,
): String? {
    fastTier ?: return null
    return when (fastMode) {
        null -> null
        true -> fastTier
        false -> "default"
    }
}

/**
 * The thinking level to bring back for a model: the one the user [remembered] for it, while the
 * model still [offered] it. Null runs the model at its default level - also when the catalogue
 * cannot confirm the level yet ([offered] null), since sending a level the model never listed can
 * fail the prompt (Antigravity reads it straight into its arguments).
 */
internal fun restoredThinkingLevel(
    remembered: String?,
    offered: Collection<String>?,
): String? = remembered?.takeIf { offered != null && it in offered }

/**
 * The model the open chat sends with, for [ChatViewModel], and what follows from it: the context
 * limit the summarize gate measures against, Codex's fast tier, Claude Code's ultracode and the
 * thinking level remembered for that model, each combined with the user's saved choice. Writes the
 * derived fields into the view model's state.
 */
internal class ModelSelection(
    private val uiState: MutableStateFlow<ChatUiState>,
    /** Persists the Codex fast-mode choice (null = follow the model default). */
    private val onCodexFastModeChanged: (Boolean?) -> Unit,
    initialCodexFastMode: Boolean?,
    /** Persists the Claude Code ultracode choice. */
    private val onClaudeUltracodeChanged: (Boolean) -> Unit,
    initialClaudeUltracode: Boolean,
    /** Persists the thinking level picked for a model (null = back to that model's default). */
    private val onThinkingLevelChanged: (providerId: String, modelId: String, level: String?) -> Unit = { _, _, _ -> },
    /** The saved thinking level per model, keyed by [ThinkingLevelMemory.key]. */
    initialThinkingLevels: Map<String, String> = emptyMap(),
    /** The thinking levels a model offers in the active catalogue, or null when it cannot say yet. */
    private val offeredThinkingLevels: (providerId: String, modelId: String) -> Collection<String>? = { _, _ -> null },
) {
    /** The thinking level last picked for each model, keyed by [ThinkingLevelMemory.key]. */
    private var thinkingLevels: Map<String, String> = initialThinkingLevels

    private var contextLimit: Long = 0L

    /** Codex fast-mode user choice; null follows the selected model's own default. */
    private var codexFastMode: Boolean? = initialCodexFastMode

    /** The user's ultracode choice; it applies only while the selected model supports it. */
    private var claudeUltracode: Boolean = initialClaudeUltracode

    /** Whether the selected model can run in ultracode. */
    private var selectedUltracodeAvailable: Boolean = false

    /** The selected model's Codex fast tier id, or null when that model offers no fast mode. */
    private var selectedFastServiceTier: String? = null

    /** Whether the selected model's Codex fast tier is on by default. */
    private var selectedFastByDefault: Boolean = false

    fun selectConfiguration(
        providerId: String?,
        modelId: String?,
        agentId: String?,
        contextLimit: Long = 0L,
        fastServiceTier: String? = null,
        fastByDefault: Boolean = false,
        fastDescription: String? = null,
        ultracodeAvailable: Boolean = false,
    ) {
        this.contextLimit = contextLimit
        selectedFastServiceTier = fastServiceTier
        selectedFastByDefault = fastByDefault
        selectedUltracodeAvailable = ultracodeAvailable
        uiState.update {
            val modelChanged = providerId != it.selectedProviderId || modelId != it.selectedModelId
            it.copy(
                selectedProviderId = providerId,
                selectedModelId = modelId,
                selectedAgentId = agentId,
                // A reasoning-effort variant belongs to the model that offered it, not to the chat
                // session, so carrying it across a model switch can silently apply an effort the new
                // model never listed - AntigravityModels.cliArgs in particular reads a leftover
                // variant straight off whatever provider set it last, for any model whose id has no
                // effort baked in. The new model's own remembered level comes back just below.
                selectedVariant = if (modelChanged) null else it.selectedVariant,
                fastModeDescription = fastDescription,
            )
        }
        refreshFastMode()
        refreshUltracode()
        restoreThinkingLevel()
    }

    /**
     * Brings back the selected model's remembered thinking level while the chat runs at the default.
     *
     * Safe to call again whenever the catalogue changes: a level the user turned back to Default was
     * forgotten ([selectThinkingLevel]), so a default selection with a remembered level only means
     * the level was not confirmed yet - the catalogue was still loading, or a transcript just
     * switched the chat to its own model.
     */
    fun restoreThinkingLevel() {
        val state = uiState.value
        if (state.selectedVariant != null) return
        val providerId = state.selectedProviderId ?: return
        val modelId = state.selectedModelId ?: return
        val restored =
            restoredThinkingLevel(
                remembered = thinkingLevels[ThinkingLevelMemory.key(providerId, modelId)],
                offered = offeredThinkingLevels(providerId, modelId),
            ) ?: return
        uiState.update {
            // Still the same model and still at the default: the lookup above ran on a snapshot.
            if (it.selectedProviderId == providerId && it.selectedModelId == modelId && it.selectedVariant == null) {
                it.copy(selectedVariant = restored)
            } else {
                it
            }
        }
    }

    /**
     * Selects [level] for the next prompt and remembers it for the selected model, so picking that
     * model again - in this chat or another - brings it back. Null (Default) forgets the model's level.
     */
    fun selectThinkingLevel(level: String?) {
        uiState.update { it.copy(selectedVariant = level) }
        val state = uiState.value
        val providerId = state.selectedProviderId ?: return
        val modelId = state.selectedModelId ?: return
        val key = ThinkingLevelMemory.key(providerId, modelId)
        if (thinkingLevels[key] == level) return
        thinkingLevels = ThinkingLevelMemory.with(thinkingLevels, key, level)
        onThinkingLevelChanged(providerId, modelId, level)
    }

    private fun refreshUltracode() {
        uiState.update {
            it.copy(
                ultracodeAvailable = selectedUltracodeAvailable,
                ultracodeEnabled = selectedUltracodeAvailable && claudeUltracode,
            )
        }
    }

    fun setUltracode(enabled: Boolean) {
        claudeUltracode = enabled
        onClaudeUltracodeChanged(enabled)
        refreshUltracode()
    }

    /**
     * Derives the three fast-mode fields from the model and the user's choice. Fast mode exists only
     * for a model that lists a fast tier, so every other model reads as unavailable.
     */
    private fun refreshFastMode() {
        val available = selectedFastServiceTier != null
        uiState.update {
            it.copy(
                fastModeAvailable = available,
                fastModeEnabled = available && (codexFastMode ?: selectedFastByDefault),
            )
        }
    }

    fun setFastMode(enabled: Boolean?) {
        codexFastMode = enabled
        onCodexFastModeChanged(enabled)
        refreshFastMode()
    }

    /**
     * The `serviceTier` for a prompt on the selected model: null when fast mode is unavailable or
     * still follows the default (Codex then chooses), the model's fast tier when the user turned it
     * on, and `"default"` when they turned it off on a model that would otherwise be fast.
     */
    fun serviceTierForPrompt(): String? = codexServiceTier(selectedFastServiceTier, codexFastMode)

    /** Whether the next prompt runs in ultracode: the user's choice, on a model that supports it. */
    val ultracodeForPrompt: Boolean
        get() = selectedUltracodeAvailable && claudeUltracode

    /**
     * Measured against the model's listed limit only, never [ChatUiState.contextWindow]: an agent that
     * reports its own window (Codex) compacts on its own, and is compacted on request from the sheet.
     */
    fun shouldSummarizeBeforePrompt(): Boolean =
        contextLimit > 0L &&
            uiState.value.contextTokensUsed.toDouble() / contextLimit.toDouble() >= 0.9
}
