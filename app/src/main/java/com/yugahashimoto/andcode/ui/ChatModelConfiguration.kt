package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.feature.chat.ChatViewModel

/**
 * Sets the chat's model from what the user chose, wherever the choice was made: the saved
 * preference, applied again whenever the active runtime's catalogue settles ([fromPreferences]), or
 * the model picker.
 *
 * Provider, model and agent are all remembered globally, so a selection made against one runtime
 * survives a switch to another that has never heard of it. Forwarding one is not a cosmetic problem:
 * the runtime rejects the prompt and no message is created at all. Each is only passed on once the
 * runtime's catalogue confirms it ([providers] and [agents]), and dropping it lets the runtime fall
 * back to its own default.
 */
internal fun configureChatModel(
    chatViewModel: ChatViewModel,
    providerId: String?,
    modelId: String?,
    fromPreferences: Boolean,
    providers: List<OpenCodeProvider>,
    agentId: String?,
    agents: List<OpenCodeAgent>,
) {
    val model =
        providers
            .firstOrNull { it.id == providerId }
            ?.models?.get(modelId)
    chatViewModel.selectConfiguration(
        providerId?.takeIf { model != null },
        modelId?.takeIf { model != null },
        agentId?.takeIf { id -> agents.any { it.name == id } },
        model?.limit?.context ?: 0L,
        fastServiceTier = model?.codexFastServiceTier,
        fastByDefault = model?.codexFastByDefault == true,
        fastDescription = model?.codexFastDescription,
        ultracodeAvailable = model?.claudeUltracode == true,
        fromPreferences = fromPreferences,
    )
}
