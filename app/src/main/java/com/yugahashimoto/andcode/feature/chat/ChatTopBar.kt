package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import com.yugahashimoto.andcode.feature.workspace.WorkspaceFolders
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import com.yugahashimoto.andcode.ui.components.SessionStatus
import com.yugahashimoto.andcode.ui.components.StatusDot
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily

/**
 * Resolves the active project's short display name for the chat header.
 *
 * An open session is bound to its own [ChatUiState.sessionDirectory], never to whatever workspace
 * the composer last happened to select for blank chats. Before the first message creates a
 * session, [ChatUiState.selectedWorkspacePath] is the project that will own it.
 */
internal fun resolveChatProjectLabel(
    state: ChatUiState,
    workspaces: List<WorkspaceRef>,
): String? {
    val activePath =
        if (state.sessionId != null) {
            state.sessionDirectory?.takeIf { it.isNotBlank() }
        } else {
            state.selectedWorkspacePath?.takeIf { it.isNotBlank() }
        } ?: return null
    // A chat in its own worktree names its project, then the worktree: the folder alone ("fix-login-x7k2")
    // would not say which project it is a copy of.
    val worktreeName = ChatWorktreePaths.nameOf(activePath)
    val normalized = WorkspaceFolders.normalize(ChatWorktreePaths.projectOrSelf(activePath))
    // The longest workspace containing the active folder owns it: a session moved into a
    // `.worktree/<branch>` leaf of the repository is still that repository's chat.
    val matched =
        workspaces
            .map { WorkspaceFolders.normalize(it.path) to it }
            .filter { (path, _) -> normalized == path || WorkspaceFolders.prefixOwnsFolder(path, normalized) }
            .maxByOrNull { it.first.length }
            ?.second
    val projectName =
        matched?.name?.takeIf { it.isNotBlank() } ?: WorkspaceFolders.displayName(withoutWorktreeLeaf(normalized))
    return if (worktreeName != null) "$projectName/$worktreeName" else projectName
}

/** [path] without a trailing `.worktree/<branch>` leaf, which belongs to the repository it was cut from. */
private fun withoutWorktreeLeaf(path: String): String {
    val index = path.indexOf("/.worktree/")
    return if (index > 0) path.substring(0, index) else path
}

/** Whether the open chat works in its own worktree, for the branch icon beside its project. */
internal fun isWorktreeChat(state: ChatUiState): Boolean =
    state.sessionId != null && state.sessionDirectory?.let(ChatWorktreePaths::projectOf) != null

/**
 * Whether the chat's run needs the user, is working, or is idle, for the dot in the top bar. An
 * approval comes first: a run that is blocked on one is also still running.
 */
internal fun chatHeaderStatus(state: ChatUiState): SessionStatus =
    when {
        state.permissions.isNotEmpty() -> SessionStatus.PERMISSION
        state.isRunning -> SessionStatus.RUNNING
        state.isConnected -> SessionStatus.WAITING
        else -> SessionStatus.IDLE
    }

/**
 * The chat's title, and under it one quiet line: the run's status dot, the runtime that runs it,
 * then the project. A new chat taps the project to pick which folder it starts in.
 */
@Composable
internal fun ChatTopBarTitle(
    title: String,
    backendName: String,
    status: SessionStatus,
    projectLabel: String?,
    workspaces: List<WorkspaceRef>,
    selectedWorkspacePath: String?,
    canSwitchProject: Boolean,
    onSelectWorkspace: (String) -> Unit,
    isWorktree: Boolean = false,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (backendName.isNotBlank() || projectLabel != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (backendName.isNotBlank()) {
                    StatusDot(status = status, size = 6.dp)
                    Text(
                        text = backendName,
                        // A remote server's name can be long; capped so that on a 360 dp phone the
                        // project beside it keeps room for its folder and a few letters.
                        modifier = Modifier.widthIn(max = 112.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (backendName.isNotBlank() && projectLabel != null) {
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                if (projectLabel != null) {
                    ChatProjectLabel(
                        projectLabel = projectLabel,
                        workspaces = workspaces,
                        selectedWorkspacePath = selectedWorkspacePath,
                        canSwitchProject = canSwitchProject,
                        onSelectWorkspace = onSelectWorkspace,
                        isWorktree = isWorktree,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatProjectLabel(
    projectLabel: String,
    workspaces: List<WorkspaceRef>,
    selectedWorkspacePath: String?,
    canSwitchProject: Boolean,
    onSelectWorkspace: (String) -> Unit,
    modifier: Modifier = Modifier,
    isWorktree: Boolean = false,
) {
    var projectMenuExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(canSwitchProject) {
        if (!canSwitchProject) projectMenuExpanded = false
    }
    Box(modifier = modifier) {
        Row(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(100.dp))
                    .then(
                        if (canSwitchProject) {
                            Modifier.clickable { projectMenuExpanded = true }
                        } else {
                            Modifier
                        },
                    ).padding(horizontal = 4.dp, vertical = 1.dp)
                    .testTag("chat-project-label"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (isWorktree) Icons.Outlined.AccountTree else Icons.Default.Folder,
                contentDescription = stringResource(if (isWorktree) R.string.cd_worktree else R.string.cd_folder),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = projectLabel,
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = CodeFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (canSwitchProject) {
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = stringResource(R.string.cd_expand_dropdown),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        if (canSwitchProject) {
            DropdownMenu(
                expanded = projectMenuExpanded,
                onDismissRequest = { projectMenuExpanded = false },
            ) {
                val normalizedSelected = selectedWorkspacePath?.let(WorkspaceFolders::normalize)
                workspaces.forEach { workspace ->
                    val selected =
                        normalizedSelected != null &&
                            WorkspaceFolders.normalize(workspace.path) == normalizedSelected
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = workspace.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Folder,
                                contentDescription = null,
                                tint =
                                    if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        trailingIcon =
                            if (selected) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                        onClick = {
                            projectMenuExpanded = false
                            onSelectWorkspace(workspace.path)
                        },
                    )
                }
            }
        }
    }
}
