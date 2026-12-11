package com.yugahashimoto.andcode.data.settings

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The thinking level the user last picked for each model, keyed `provider/model` (the same key the
 * favourite and recent model lists use). A model with no entry runs at its default level; choosing
 * Default again removes the entry rather than storing it.
 */
internal object ThinkingLevelMemory {
    private val json = Json { ignoreUnknownKeys = true }

    fun key(
        providerId: String,
        modelId: String,
    ): String = "$providerId/$modelId"

    /** [levels] with [level] set for the model under [key], or its entry removed when [level] is null. */
    fun with(
        levels: Map<String, String>,
        key: String,
        level: String?,
    ): Map<String, String> = if (level == null) levels - key else levels + (key to level)

    fun encode(levels: Map<String, String>): String = json.encodeToString(levels)

    /** Corrupt or missing storage decodes to no remembered levels rather than crashing app start. */
    fun decode(raw: String?): Map<String, String> =
        raw
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }
            .orEmpty()
}
