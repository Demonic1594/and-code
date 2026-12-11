package com.yugahashimoto.andcode.data.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * A reusable prompt the user saved once and runs again as `/name` from the composer, the way
 * Windsurf workflows, Goose recipes or Devin playbooks work on the desktop.
 *
 * Most are kept on this device. One read from the open project's [RepoPrompts.DIRECTORY] carries
 * the file's path in [source] and the file's own `description` in [description]; those two are
 * never stored with the device's prompts, since the file is where such a prompt lives.
 */
@Serializable
data class SavedPrompt(
    val id: String,
    val name: String,
    val text: String,
    val description: String? = null,
    /** Path of the file inside the project for a prompt read from the repository; null on this device. */
    val source: String? = null,
) {
    /** The slash command this prompt answers to, e.g. `/review-pr`. */
    val command: String get() = "/${normalizeName(name)}"

    /** Whether this prompt was read from a file in the open project rather than kept on the device. */
    val isFromRepo: Boolean get() = source != null

    companion object {
        const val MAX_NAME_LENGTH = 32

        /**
         * Lower-cases and turns anything that isn't a letter, digit, `-` or `_` into `-`, so a
         * name typed with spaces ("Review PR") still works as a single slash-command token.
         */
        fun normalizeName(raw: String): String =
            raw
                .trim()
                .lowercase()
                .replace(Regex("[^\\p{L}\\p{N}_-]+"), "-")
                .trim('-')
                .take(MAX_NAME_LENGTH)
    }
}

internal object SavedPromptCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(prompts: List<SavedPrompt>): String = json.encodeToString(prompts)

    /** Corrupt or missing storage decodes to an empty list rather than crashing app start. */
    fun decode(raw: String?): List<SavedPrompt> =
        raw
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { json.decodeFromString<List<SavedPrompt>>(it) }.getOrNull() }
            .orEmpty()
}
