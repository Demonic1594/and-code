package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException

/**
 * Reads the open project's saved prompts ([RepoPrompts.DIRECTORY]) through the backend's own file
 * access, so it works the same for every agent on this phone and for a remote OpenCode server.
 */
internal object ChatRepoPrompts {
    /**
     * The prompts in [directory]'s prompt folder, sorted by command. A missing folder, a file that
     * cannot be read or a backend without file access simply contributes nothing: the device's
     * prompts must keep working whatever the project holds.
     */
    suspend fun load(
        backend: OpenCodeBackend,
        directory: String,
    ): List<SavedPrompt> {
        val nodes = quietly { backend.listFiles(directory, RepoPrompts.DIRECTORY) } ?: return emptyList()
        return nodes
            .filter { it.type == "file" && RepoPrompts.isPromptFile(it.name) }
            .sortedBy { it.name }
            .take(RepoPrompts.MAX_FILES)
            .mapNotNull { node ->
                val path = "${RepoPrompts.DIRECTORY}/${node.name}"
                val file = quietly { backend.readFile(directory, path) } ?: return@mapNotNull null
                val text = file.type == "text" && file.encoding != "base64"
                if (!text || file.content.length > RepoPrompts.MAX_FILE_BYTES) null else RepoPrompts.parse(path, file.content)
            }
            .distinctBy(SavedPrompt::command)
            .sortedBy(SavedPrompt::command)
    }

    /** [block]'s result, or null when it failed; a cancelled load still stops. */
    private suspend fun <T> quietly(block: suspend () -> T): T? =
        runCatching { block() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
}
