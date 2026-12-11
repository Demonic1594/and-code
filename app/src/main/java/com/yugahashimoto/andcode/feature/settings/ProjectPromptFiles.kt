package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import com.yugahashimoto.andcode.feature.workspace.WorkspaceShell
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Copies a saved prompt from this device into the open project as a file in
 * [RepoPrompts.DIRECTORY], where the repository keeps it and everyone working on the project gets it.
 *
 * The file is written by a shell command in the Linux guest, the way [ProjectInstructions] creates
 * an instructions file, so it lands exactly where the agents and git see it. A file already there is
 * never overwritten: it may be someone else's prompt of the same name.
 */
internal object ProjectPromptFiles {
    enum class CopyResult { COPIED, EXISTS, FAILED }

    /** Exit status of [copyCommand] when the file is already there. */
    const val EXISTS_EXIT_CODE = 3

    /**
     * A shell command that writes [prompt]'s file in [workspace], creating the folder as needed. It
     * exits with [EXISTS_EXIT_CODE], touching nothing, when the file exists, and removes a half
     * written file when the write fails, so the next try starts clean.
     */
    fun copyCommand(
        workspace: String,
        prompt: SavedPrompt,
    ): String {
        val path = WorkspaceShell.quote(RepoPrompts.pathFor(prompt.name))
        val content = WorkspaceShell.quote(RepoPrompts.fileContent(prompt))
        return "cd ${WorkspaceShell.quote(workspace)} && mkdir -p ${WorkspaceShell.quote(RepoPrompts.DIRECTORY)} && " +
            "if [ -e $path ] || [ -L $path ]; then exit $EXISTS_EXIT_CODE; fi && " +
            "{ printf '%s' $content > $path || { rm -f $path; exit 1; }; }"
    }

    suspend fun copy(
        runner: LocalRuntimeCommandRunner,
        workspace: String,
        prompt: SavedPrompt,
    ): CopyResult =
        withContext(Dispatchers.IO) {
            val exitCode = runCatching { runner.runShell(copyCommand(workspace, prompt), COPY_TIMEOUT_SECONDS).exitCode }.getOrNull()
            when (exitCode) {
                0 -> CopyResult.COPIED
                EXISTS_EXIT_CODE -> CopyResult.EXISTS
                else -> CopyResult.FAILED
            }
        }

    private const val COPY_TIMEOUT_SECONDS = 15L
}
