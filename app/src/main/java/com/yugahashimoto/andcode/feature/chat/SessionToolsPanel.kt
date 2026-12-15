package com.yugahashimoto.andcode.feature.chat

import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.ui.DrawerDestinationRow
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Radius
import com.yugahashimoto.andcode.ui.theme.Spacing

/** Widest the panel gets: Material's modal drawer width, the same as the left drawer. */
private val PANEL_MAX_WIDTH = 360.dp

/** Share of a phone's width the panel takes, leaving a strip of the chat to tap and close it. */
private const val PANEL_WIDTH_FRACTION = 0.86f

/**
 * Right-side panel for the open chat, built like the app's left drawer so the two read as one
 * design: a header naming the chat's project and branch, a row of quick destinations, then sections
 * for what is running, what changed in git, the project's actions and what this chat has used.
 * Preview stays first among the running things and is enabled only while a dev server for the
 * session is actually listening.
 */
@Composable
fun SessionToolsPanel(
    state: SessionToolsUiState,
    actions: SessionToolsActions,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    chatActions: SessionToolsChatActions = SessionToolsChatActions(),
) {
    // Every destination leaves the chat screen or covers it, so the panel closes first.
    val closing: (() -> Unit) -> () -> Unit = { block ->
        {
            onClose()
            block()
        }
    }
    Surface(
        modifier =
            modifier
                .fillMaxWidth(PANEL_WIDTH_FRACTION)
                .widthIn(max = PANEL_MAX_WIDTH)
                .fillMaxHeight()
                .testTag("session-tools-panel"),
        // The left drawer's sheet colors, so both edges of the chat look alike.
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(topStart = Radius.lg, bottomStart = Radius.lg),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .systemBarsPadding(),
        ) {
            SessionToolsHeader(
                workspace = state.workspaceLabel,
                git = state.git,
                showRefresh = state.isLocalRuntime,
                onRefresh = {
                    actions.onRefreshGit()
                    actions.onRefreshPreviewAvailability()
                    actions.onRefreshProjectActions()
                },
                onClose = onClose,
            )
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = Spacing.sm),
            ) {
                SessionQuickDestinations(state = state, actions = actions, closing = closing)
                RunningSection(state = state, actions = actions, closing = closing)
                if (state.isLocalRuntime) {
                    state.git?.let { git ->
                        ChangesSection(git = git, onOpenSourceControl = actions.onOpenSourceControl?.let(closing))
                    }
                    // Actions run in the local sandbox, so like the terminal they exist only for local runtimes.
                    ProjectActionsSection(state = state, onRun = { action -> closing { actions.onRunProjectAction(action) }() })
                }
                ThisChatSection(
                    state = state,
                    chatActions =
                        chatActions.copy(
                            onOpenContextBreakdown = chatActions.onOpenContextBreakdown?.let(closing),
                            onCompact = chatActions.onCompact?.let(closing),
                            onOpenArtifacts = closing(chatActions.onOpenArtifacts),
                            onOpenTranscript = chatActions.onOpenTranscript?.let(closing),
                        ),
                    onOpenUsage = actions.onOpenUsage?.let(closing),
                    onSetAgentChatAccess = actions.onSetAgentChatAccess,
                )
            }
            state.workspaceLabel?.takeIf { it.isNotBlank() }?.let { workspace ->
                SessionToolsFooter(workspace = workspace)
            }
        }
    }
}

/**
 * The panel's title, then what it is about: the project folder and, in a git repository, the branch
 * with how far it is ahead of or behind its upstream.
 */
@Composable
private fun SessionToolsHeader(
    workspace: String?,
    git: SessionGitSummary?,
    showRefresh: Boolean,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(start = Spacing.xl, end = Spacing.xs, top = Spacing.sm, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.side_panel_tools_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (!workspace.isNullOrBlank() || git != null) {
                Spacer(Modifier.height(Spacing.hairline))
                SessionToolsContextLine(workspace = workspace, git = git)
            }
        }
        if (showRefresh) {
            IconButton(onClick = onRefresh, modifier = Modifier.testTag("session-tools-refresh")) {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.side_panel_refresh),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onClose) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.side_panel_close),
            )
        }
    }
}

/** `my-app · main ↑1 ↓2`: one quiet line under the title, merged for TalkBack. */
@Composable
private fun SessionToolsContextLine(
    workspace: String?,
    git: SessionGitSummary?,
) {
    val colors = LocalThemeColors.current
    Row(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        workspace?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = workspaceName(it),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (git != null) {
            Icon(
                Icons.Default.AccountTree,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = git.branch ?: stringResource(R.string.side_panel_git_detached),
                style = MaterialTheme.typography.labelMedium,
                color = colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).testTag("session-tools-branch"),
            )
            val sync = syncLabel(git)
            if (sync.isNotEmpty()) {
                Text(
                    text = sync,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** `↑1 ↓2`: commits not pushed and not pulled yet; empty when in step with the upstream. */
internal fun syncLabel(git: SessionGitSummary): String =
    buildList {
        if (git.ahead > 0) add("↑${git.ahead}")
        if (git.behind > 0) add("↓${git.behind}")
    }.joinToString(" ")

/**
 * The places the chat leads to, as icon-over-label tiles like the left drawer's destination row.
 * Terminal and Source control need the sandbox on this phone, so remote runtimes get the other two.
 */
@Composable
private fun SessionQuickDestinations(
    state: SessionToolsUiState,
    actions: SessionToolsActions,
    closing: (() -> Unit) -> () -> Unit,
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        shape = AppShapes.lg,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            val tile = Modifier.weight(1f)
            DrawerDestinationRow(
                icon = Icons.Default.Folder,
                label = stringResource(R.string.side_panel_files_title),
                modifier = tile.testTag("session-tools-files"),
                onClick = closing(actions.onOpenFiles),
            )
            if (state.isLocalRuntime) {
                DrawerDestinationRow(
                    icon = Icons.Default.Terminal,
                    label = stringResource(R.string.side_panel_terminal_title),
                    modifier = tile.testTag("session-tools-terminal"),
                    onClick = closing(actions.onOpenTerminal),
                )
            }
            DrawerDestinationRow(
                icon = Icons.Default.OpenInBrowser,
                label = stringResource(R.string.side_panel_browser_short),
                modifier = tile.testTag("session-tools-browser"),
                onClick = closing(actions.onOpenBrowser),
            )
            val openSourceControl = actions.onOpenSourceControl
            if (state.isLocalRuntime && openSourceControl != null) {
                DrawerDestinationRow(
                    icon = Icons.Default.AccountTree,
                    label = stringResource(R.string.side_panel_git_short),
                    modifier = tile.testTag("session-tools-git"),
                    onClick = closing(openSourceControl),
                )
            }
        }
    }
}

/** The chat's folder, with a button that copies its full path. */
@Composable
private fun SessionToolsFooter(workspace: String) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copied = stringResource(R.string.action_copied)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.xl, end = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = workspace,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                // The end of a path names the folder; its start is the same for every project.
                overflow = TextOverflow.StartEllipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(workspace))
                    // Android 13 and later show their own confirmation for the clipboard.
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.testTag("session-tools-copy-path"),
            ) {
                Icon(
                    Icons.Default.ContentCopy,
                    contentDescription = stringResource(R.string.side_panel_copy_path),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
