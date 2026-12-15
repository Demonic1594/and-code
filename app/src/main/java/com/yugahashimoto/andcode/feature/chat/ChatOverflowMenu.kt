package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import com.yugahashimoto.andcode.R

@Composable
internal fun ChatOverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    usage: SessionUsage?,
    onShare: () -> Unit,
    artifactCount: Int = 0,
    onArtifacts: () -> Unit = {},
    repositoryUrl: String? = null,
    onOpenRepository: (String) -> Unit = {},
    onCopy: () -> Unit,
    /** Gives the agent the whole transcript, attached or for it to read itself; null hides both. */
    toAgent: TranscriptMenuToAgent? = null,
    /** Rename, archive and delete; none until the chat exists on its runtime. */
    manage: ChatMenuManageActions = ChatMenuManageActions(),
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        usage?.let {
            val tokens =
                stringResource(
                    R.string.chat_usage_tokens,
                    formatUsageTokens(it.readTokens),
                    formatUsageTokens(it.outputTokens + it.reasoningTokens),
                )
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(R.string.chat_usage_title), style = MaterialTheme.typography.labelMedium)
                        Text(
                            text = it.costUsd?.let { cost -> "$tokens · ${formatUsd(cost)}" } ?: tokens,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // Cache reads are billed at a fraction of fresh input, so seeing them apart
                        // tells whether a long chat is actually expensive or mostly served from cache.
                        if (it.cacheReadTokens > 0) {
                            Text(
                                text = stringResource(R.string.chat_usage_cached, formatUsageTokens(it.cacheReadTokens)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // What the chat's turns would have cost at list prices, when the runtime
                        // priced them at nothing (plan access). Beside, never instead of, the rest.
                        it.estimatedCostUsd?.let { estimate ->
                            Text(
                                text = stringResource(R.string.usage_estimate_value, formatUsd(estimate)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                leadingIcon = { Icon(Icons.Default.DataUsage, contentDescription = null) },
                onClick = {},
                enabled = false,
            )
            HorizontalDivider()
        }
        // Only offered once the chat has something to show.
        if (artifactCount > 0) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.artifacts_menu, artifactCount)) },
                leadingIcon = { Icon(Icons.Outlined.AutoAwesome, contentDescription = null) },
                onClick = onArtifacts,
                modifier = Modifier.testTag("chat-menu-artifacts"),
            )
        }
        // Only for a project cloned from GitHub; the lookup runs once when the chat opens.
        repositoryUrl?.let { url ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_menu_open_github)) },
                leadingIcon = { Icon(Icons.Outlined.Public, contentDescription = null) },
                onClick = { onOpenRepository(url) },
                modifier = Modifier.testTag("chat-menu-open-github"),
            )
        }
        manage.onRename?.let { rename ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.rename_session)) },
                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                onClick = rename,
                modifier = Modifier.testTag("chat-menu-rename"),
            )
        }
        TranscriptItems(onShare, onCopy, toAgent)
        ArchiveAndDeleteItems(manage)
    }
}

/**
 * The menu's two ways to give the agent the transcript: [attach] puts it on the next message,
 * [read] saves it in the workspace and asks the agent to read it there; null [read] hides that one.
 */
internal class TranscriptMenuToAgent(
    val attach: () -> Unit,
    val read: (() -> Unit)?,
)

/** What the transcript can be made into: a shared file, a copy, or something the agent reads. */
@Composable
private fun TranscriptItems(
    onShare: () -> Unit,
    onCopy: () -> Unit,
    toAgent: TranscriptMenuToAgent?,
) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_menu_share)) },
        leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
        onClick = onShare,
    )
    DropdownMenuItem(
        text = { Text(stringResource(R.string.chat_menu_copy_markdown)) },
        leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
        onClick = onCopy,
    )
    toAgent?.read?.let {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_give_to_agent)) },
            leadingIcon = { Icon(Icons.Default.Description, contentDescription = null) },
            onClick = it,
            modifier = Modifier.testTag("chat-menu-agent-reads"),
        )
    }
    toAgent?.let {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.chat_menu_attach_transcript)) },
            leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
            onClick = it.attach,
            modifier = Modifier.testTag("chat-menu-give-to-agent"),
        )
    }
}

/**
 * The chat the ⋮ menu may rename, archive or delete. Null for a subagent's view or a read-only
 * transcript: those actions would act on a thread the parent agent owns, not on the chat in view.
 */
internal val ChatUiState.manageableChatId: String?
    get() = sessionId?.takeIf { parentSession == null && !isReadOnly }

/** What the ⋮ menu can do to the chat itself. Each is null until the chat exists on its runtime. */
internal data class ChatMenuManageActions(
    val onRename: (() -> Unit)? = null,
    val onArchive: (() -> Unit)? = null,
    /** The caller asks before it deletes. */
    val onDelete: (() -> Unit)? = null,
)

/**
 * Archive and delete close the chat, so they come last, under a line, with delete in the error
 * color like the drawer's.
 */
@Composable
private fun ArchiveAndDeleteItems(manage: ChatMenuManageActions) {
    if (manage.onArchive == null && manage.onDelete == null) return
    HorizontalDivider()
    manage.onArchive?.let { archive ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.drawer_archive_session)) },
            leadingIcon = { Icon(Icons.Default.Archive, contentDescription = null) },
            onClick = archive,
            modifier = Modifier.testTag("chat-menu-archive"),
        )
    }
    manage.onDelete?.let { delete ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.delete_session), color = MaterialTheme.colorScheme.error) },
            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            onClick = delete,
            modifier = Modifier.testTag("chat-menu-delete"),
        )
    }
}
