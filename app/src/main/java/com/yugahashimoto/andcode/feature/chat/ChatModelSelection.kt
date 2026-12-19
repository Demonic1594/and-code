package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.data.settings.SessionEffort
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
 * What was last set for the chat's model by the preferences or by a pick: what a new chat goes back
 * to, and what [ModelSelection.refreshRestoredModel] applies when the chat still has that model.
 */
internal data class PreferredConfiguration(
    val providerId: String?,
    val modelId: String?,
    val agentId: String?,
    val contextLimit: Long,
    val fastServiceTier: String?,
    val fastByDefault: Boolean,
    val fastDescription: String?,
    val ultracodeAvailable: Boolean,
)

/**
 * What [ModelSelection] needs of the view model for the chat's own effort, and to look at the
 * selection again. Lambdas, and late ones: they read state that exists only once the view model
 * has built this.
 */
internal data class SelectionHooks(
    /** Whether the open runtime is Codex, whose fixed selection a null preference does not replace. */
    val isCodex: () -> Boolean = { false },
    /** Whether the active runtime's catalogue can be tied to this chat's runtime. */
    val hasCatalogue: () -> Boolean = { false },
    /** Forgets the effort saved for a chat's session, once the chat leaves the model it was saved for. */
    val forgetEffort: (sessionId: String) -> Unit = {},
    /** Saves the effort picked in a chat for its session. */
    val pickEffort: (sessionId: String, effort: SessionEffort) -> Unit = { _, _ -> },
    /** Looks at the selection against the catalogue again; the view model's own revalidation. */
    val revalidate: () -> Unit = {},
)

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
    /** What the chat's own effort needs of the view model; see [SelectionHooks]. */
    private val hooks: SelectionHooks = SelectionHooks(),
) {
    /** The thinking level last picked for each model, keyed by [ThinkingLevelMemory.key]. */
    private var thinkingLevels: Map<String, String> = initialThinkingLevels

    /** What was last set for the chat's model from outside the chat's own history: a new chat goes back to it. */
    private var preferred: PreferredConfiguration? = null

    /** Counted up whenever the chat's selection was set to change: a transcript read that began under another value does not replace it. */
    private var selectionRevision = 0L

    /** What [selectionRevision] stood at when something began that may put a model on the chat; see [ChatHistory]. */
    val revision: Long get() = selectionRevision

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

    /**
     * Sets the model the chat sends with, as the preferences hold it ([fromPreferences]) or as it
     * was picked, and remembers it as what a new chat starts from. (A correction after a catalogue
     * change does not come through here: it belongs to the chat it was made for.)
     *
     * A catalogue refresh replays what the preferences hold. That must not replace the model a
     * session brought back with its effort, nor the fallback the user just picked an effort for:
     * then only the agent is taken, and the selection is looked at against the catalogue again.
     * Elsewhere the preferences may well change the model, and the effort the chat saved for the
     * old one is forgotten, unless the chat is read-only and nothing of it is to be written.
     */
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
    ) {
        val state = uiState.value
        preferred =
            PreferredConfiguration(
                providerId,
                modelId,
                agentId,
                contextLimit,
                fastServiceTier,
                fastByDefault,
                fastDescription,
                ultracodeAvailable,
            )
        val changed = providerId != state.selectedProviderId || modelId != state.selectedModelId
        val replacingEffort = changed && state.effort != null
        val keepSelection = providerId != null || hooks.isCodex() || hooks.hasCatalogue()
        if (fromPreferences && replacingEffort && keepSelection) {
            uiState.update { it.copy(selectedAgentId = agentId) }
            hooks.revalidate()
            return
        }
        if (!fromPreferences || replacingEffort) {
            selectionRevision++
            if (changed && !state.isReadOnly) state.sessionId?.let(hooks.forgetEffort)
        }
        applyConfiguration(providerId, modelId, agentId, contextLimit, fastServiceTier, fastByDefault, fastDescription, ultracodeAvailable)
    }

    /**
     * Brings back what follows from the chat's own selection. A transcript can restore a model
     * before its catalogue arrives; until then nothing of the previous model's fast tier or context
     * limit is to be borrowed, so the selection is applied anew from the preferences when it is
     * exactly what they hold, and otherwise from the catalogue through [applyCatalogueModel].
     */
    fun refreshRestoredModel(applyCatalogueModel: (providerId: String?, modelId: String?) -> Unit) {
        val state = uiState.value
        val last = preferred
        if (last != null && last.providerId == state.selectedProviderId && last.modelId == state.selectedModelId) {
            applyConfiguration(
                last.providerId,
                last.modelId,
                state.selectedAgentId,
                last.contextLimit,
                last.fastServiceTier,
                last.fastByDefault,
                last.fastDescription,
                last.ultracodeAvailable,
            )
            return
        }
        applyCatalogueModel(state.selectedProviderId, state.selectedModelId)
    }

    /** Notes that the selection was replaced from outside this class: a correction after a catalogue change. */
    fun noteSelectionReplaced() {
        selectionRevision++
    }

    /**
     * Puts what was last set for the chat's model back, for a new chat: the chat just left may have
     * put its own transcript model in place of the user's pick. Nothing when nothing was set yet.
     */
    fun applyPreferred() {
        val last = preferred ?: return
        applyConfiguration(
            last.providerId,
            last.modelId,
            last.agentId,
            last.contextLimit,
            last.fastServiceTier,
            last.fastByDefault,
            last.fastDescription,
            last.ultracodeAvailable,
        )
    }

    /** The selection as given, with what follows from it. No guard for the chat's own choice of model. */
    fun applyConfiguration(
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
                effort = if (modelChanged) null else it.effort,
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
        // A chat with an effort of its own runs on it, at the model's default too: that is not a level
        // waiting to be confirmed.
        if (state.selectedVariant != null || state.effort != null) return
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
     * Selects [level] for the next prompt and makes it this chat's effort, saved for its session and
     * brought back when the chat is opened again. It is remembered for the selected model too, so
     * picking that model again in another chat brings it back there. Null (Default) asks for the
     * model's own default, and forgets the level remembered for the model.
     *
     * [providerId] and [modelId] name the model when the chat has none of its own yet (the composer
     * shows a catalogue's fallback then); the chat takes them as its selection.
     */
    fun selectThinkingLevel(
        level: String?,
        providerId: String? = null,
        modelId: String? = null,
    ) {
        val state = uiState.value
        val provider = providerId ?: state.selectedProviderId
        val model = modelId ?: state.selectedModelId
        if (state.isReadOnly || provider == null || model == null) return
        selectionRevision++
        val effort = SessionEffort(provider, model, level)
        uiState.update { it.copy(selectedProviderId = provider, selectedModelId = model, selectedVariant = level, effort = effort) }
        state.sessionId?.let { hooks.pickEffort(it, effort) }
        val key = ThinkingLevelMemory.key(provider, model)
        if (thinkingLevels[key] == level) return
        thinkingLevels = ThinkingLevelMemory.with(thinkingLevels, key, level)
        onThinkingLevelChanged(provider, model, level)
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
