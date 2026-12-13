package com.yugahashimoto.andcode.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.yugahashimoto.andcode.feature.chat.SessionGitSummary
import com.yugahashimoto.andcode.feature.git.GitClient
import com.yugahashimoto.andcode.feature.git.GitStatus
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The chat folder's git state for the Tools panel, read when the panel opens rather than kept live:
 * `git status` runs a shell in the sandbox, too much to repeat for every streamed token.
 */
@Stable
internal class ChatToolsGit(
    private val scope: CoroutineScope,
    private val readStatus: suspend (String) -> Result<GitStatus>,
) {
    private var read by mutableStateOf<Pair<String, SessionGitSummary>?>(null)
    private var job: Job? = null

    /** The summary read for [directory]; null until it is read, or when it is not a repository. */
    fun summaryFor(directory: String?): SessionGitSummary? = read?.takeIf { it.first == directory }?.second

    /** Reads [directory]'s status again; a folder off this phone has no status to read. */
    fun refresh(
        directory: String?,
        local: Boolean,
    ) {
        job?.cancel()
        if (directory == null || !local) return
        job =
            scope.launch {
                // Starting the shell can throw; a failure only hides the panel's git parts.
                val status =
                    try {
                        readStatus(directory)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                val summary = status.getOrNull()?.let(SessionGitSummary::of)
                read = summary?.let { directory to it }
            }
    }
}

@Composable
internal fun rememberChatToolsGit(git: GitClient): ChatToolsGit {
    val scope = rememberCoroutineScope()
    return remember(git, scope) { ChatToolsGit(scope) { directory -> git.status(directory) } }
}

/** The known project at [path], or a project made up from the folder's name when none matches. */
internal fun chatWorkspaceRef(
    path: String,
    workspaces: List<WorkspaceRef>,
): WorkspaceRef =
    workspaces.firstOrNull { it.path == path }
        ?: WorkspaceRef(
            id = path,
            name = path.trimEnd('/').substringAfterLast('/').ifBlank { path },
            path = path,
        )
