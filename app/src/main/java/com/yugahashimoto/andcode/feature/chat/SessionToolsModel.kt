package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.graphics.vector.ImageVector
import com.yugahashimoto.andcode.data.settings.AgentChatAccess
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.feature.actions.ProjectAction
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.git.GitFileChange
import com.yugahashimoto.andcode.feature.git.GitStatus
import com.yugahashimoto.andcode.runtime.local.SupervisedProcess
import com.yugahashimoto.andcode.runtime.local.SupervisedStatus

/** State shown in the chat screen's right-side Tools panel. */
data class SessionToolsUiState(
    val runningPreviewTargets: List<PreviewTarget.Url> = emptyList(),
    val workspaceLabel: String? = null,
    val isLocalRuntime: Boolean = true,
    /** What the open chat has used so far; null hides the usage numbers. */
    val usage: SessionUsage? = null,
    /** Global and project actions for the chat's project (issue #469); shown for local runtimes only. */
    val projectActions: List<ProjectAction> = emptyList(),
    /** The project's `.and-code/actions.json` exists but could not be read. */
    val projectActionsMalformed: Boolean = false,
    /** The chat folder's git state, read when the panel opens; null when it is not a repository or unknown. */
    val git: SessionGitSummary? = null,
    /** The processes the agents keep running with `andcode-run`, in start order. */
    val processes: List<SupervisedProcess> = emptyList(),
    /** How full the chat's context window is; null when the model's window is unknown. */
    val context: SessionContextFill? = null,
    /** Files and servers the chat produced, as the Artifacts sheet lists them. */
    val artifactCount: Int = 0,
    /**
     * Rows other features add to the Running section, such as watches or checkpoints, so they show
     * up here without the panel knowing about each one.
     */
    val extraRows: List<SessionToolsExtraRow> = emptyList(),
    /** Whether the user let agents reach other chats at all (Settings > Agents & runtime). */
    val agentChatEnabled: Boolean = false,
    /**
     * What agents may do with the open chat without asking; null hides the row: no chat yet, one
     * the user cannot change, or one on a remote runtime, which agents here cannot reach.
     */
    val agentChatGrants: AgentChatGrants? = null,
)

/** Callbacks wired from the chat screen's right-side Tools panel. */
data class SessionToolsActions(
    val onOpenPreview: (PreviewTarget.Url) -> Unit = {},
    /** Opens a running server full screen in the Guest Browser, with its devtools. */
    val onOpenPreviewInBrowser: (PreviewTarget.Url) -> Unit = {},
    val onOpenFiles: () -> Unit = {},
    val onOpenBrowser: () -> Unit = {},
    val onOpenTerminal: () -> Unit = {},
    /** Opens the Source control screen for the chat's folder; null hides it. */
    val onOpenSourceControl: (() -> Unit)? = null,
    /** Opens the Processes screen; null hides the link. */
    val onOpenProcesses: (() -> Unit)? = null,
    /** Opens the app-wide Usage screen; null hides the link. */
    val onOpenUsage: (() -> Unit)? = null,
    /** Sets what agents may do with the open chat without asking; null leaves the row read-only. */
    val onSetAgentChatAccess: ((AgentChatAccess) -> Unit)? = null,
    val onRefreshPreviewAvailability: () -> Unit = {},
    /** The panel opened: the project's actions file may have changed since it was last read. */
    val onRefreshProjectActions: () -> Unit = {},
    /** The panel opened or asked again: read the folder's git status. */
    val onRefreshGit: () -> Unit = {},
    val onRunProjectAction: (ProjectAction) -> Unit = {},
)

/** What the chat screen itself offers the panel: its sheets and the agent's compact command. */
data class SessionToolsChatActions(
    /** Opens the context breakdown sheet; null where the agent does not report one. */
    val onOpenContextBreakdown: (() -> Unit)? = null,
    /** Compacts the conversation now; null where the agent can't, or while a turn runs. */
    val onCompact: (() -> Unit)? = null,
    val onOpenArtifacts: () -> Unit = {},
    /** Opens the transcript editor; null where the chat has no session yet to keep an edit for. */
    val onOpenTranscript: (() -> Unit)? = null,
)

/** One row another feature adds to the panel's Running section. */
data class SessionToolsExtraRow(
    val key: String,
    val icon: ImageVector,
    val title: String,
    val subtitle: String? = null,
    val onClick: () -> Unit,
)

/** The parts of `git status` the panel shows: where HEAD is and what changed. */
data class SessionGitSummary(
    /** Null on a detached HEAD. */
    val branch: String?,
    val ahead: Int,
    val behind: Int,
    val changes: List<GitFileChange>,
) {
    val changeCount: Int get() = changes.size

    companion object {
        fun of(status: GitStatus): SessionGitSummary =
            SessionGitSummary(
                branch = status.branch,
                ahead = status.ahead,
                behind = status.behind,
                changes = status.changes,
            )
    }
}

/** Tokens in the context window against its size. */
data class SessionContextFill(
    val used: Long,
    val limit: Long,
) {
    /** 0..1, clamped: an agent can report more than the listed window right before it compacts. */
    val fraction: Float get() = if (limit <= 0L) 0f else (used.coerceIn(0L, limit).toFloat() / limit.toFloat())

    val percent: Int get() = (fraction * PERCENT).toInt()

    val level: ContextFillLevel
        get() =
            when {
                fraction >= DANGER_FRACTION -> ContextFillLevel.DANGER
                fraction >= WARN_FRACTION -> ContextFillLevel.WARN
                else -> ContextFillLevel.OK
            }

    companion object {
        /** The same mark the composer uses to suggest compacting. */
        const val DANGER_FRACTION = 0.9f
        const val WARN_FRACTION = 0.7f
        private const val PERCENT = 100

        /** Null when the window is unknown, so the panel hides the bar instead of showing 0 of 0. */
        fun of(
            used: Long,
            limit: Long,
        ): SessionContextFill? = if (limit > 0L) SessionContextFill(used.coerceAtLeast(0L), limit) else null
    }
}

enum class ContextFillLevel { OK, WARN, DANGER }

/** How a changed file shows in the panel: one letter and its kind, for its color. */
enum class ChangeKind { ADDED, MODIFIED, DELETED, RENAMED, UNTRACKED, CONFLICTED }

internal fun GitFileChange.kind(): ChangeKind {
    val letter = if (index != ' ' && index != '?') index else worktree
    return when {
        conflicted -> ChangeKind.CONFLICTED
        untracked -> ChangeKind.UNTRACKED
        letter == 'A' -> ChangeKind.ADDED
        letter == 'D' -> ChangeKind.DELETED
        letter == 'R' || letter == 'C' -> ChangeKind.RENAMED
        else -> ChangeKind.MODIFIED
    }
}

internal fun ChangeKind.letter(): String =
    when (this) {
        ChangeKind.ADDED -> "A"
        ChangeKind.MODIFIED -> "M"
        ChangeKind.DELETED -> "D"
        ChangeKind.RENAMED -> "R"
        ChangeKind.UNTRACKED -> "U"
        ChangeKind.CONFLICTED -> "!"
    }

/**
 * The changes worth a row: conflicts first, since they block a commit, then the rest in git's
 * order, at most [limit] of them.
 */
internal fun panelChanges(
    changes: List<GitFileChange>,
    limit: Int,
): List<GitFileChange> = changes.sortedByDescending { it.conflicted }.take(limit)

/** Processes worth showing: those running or coming back, then the latest that ended, at most [limit]. */
internal fun panelProcesses(
    processes: List<SupervisedProcess>,
    limit: Int,
): List<SupervisedProcess> {
    val (live, ended) = processes.partition { it.status == SupervisedStatus.RUNNING || it.status == SupervisedStatus.RESTARTING }
    // A crash is news; a clean stop the user asked for is not, so only crashes join the live ones.
    val crashed = ended.filter { it.status == SupervisedStatus.CRASHED }.takeLast(1)
    return (live + crashed).take(limit)
}

/** `src/app/Main.kt` to `Main.kt` and `src/app`, for a row's title and caption. */
internal fun splitPath(path: String): Pair<String, String?> {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return if (slash < 0) trimmed to null else trimmed.substring(slash + 1) to trimmed.substring(0, slash)
}

/** The folder's own name for the panel's header: `/workspace/my-app` to `my-app`. */
internal fun workspaceName(path: String): String = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
