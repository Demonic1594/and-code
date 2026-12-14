package com.yugahashimoto.andcode.feature.chat

import android.os.Build
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.settings.AgentChatAccess
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.feature.actions.ProjectAction
import com.yugahashimoto.andcode.feature.browser.PreviewTarget
import com.yugahashimoto.andcode.feature.git.GitFileChange
import com.yugahashimoto.andcode.runtime.local.SupervisedProcess
import com.yugahashimoto.andcode.runtime.local.SupervisedStatus
import com.yugahashimoto.andcode.ui.DrawerSectionHeader
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.LocalThemeColors
import com.yugahashimoto.andcode.ui.theme.Spacing

/** Changed files listed before the rest fold into one "more" row. */
private const val CHANGES_SHOWN = 5

/** Processes listed in the Running section; the Processes screen has all of them. */
private const val PROCESSES_SHOWN = 4

/** Servers, `andcode-run` processes and whatever other features add, live, with what to do to each. */
@Composable
internal fun RunningSection(
    state: SessionToolsUiState,
    actions: SessionToolsActions,
    closing: (() -> Unit) -> () -> Unit,
) {
    val manage = actions.onOpenProcesses.takeIf { state.isLocalRuntime }
    DrawerSectionHeader(
        text = stringResource(R.string.side_panel_section_running),
        collapsible = false,
        trailing = if (manage != null) ({ SectionLink(stringResource(R.string.side_panel_manage), closing(manage)) }) else null,
    )
    val previews = state.runningPreviewTargets
    if (previews.isEmpty()) {
        PanelRow(
            icon = Icons.Default.Language,
            title = stringResource(R.string.chat_preview_link),
            subtitle = stringResource(R.string.side_panel_preview_not_running),
            enabled = false,
            onClick = {},
        )
    }
    previews.forEachIndexed { position, target ->
        PreviewRow(
            target = target,
            // The first server keeps the familiar "Preview" name; the others go by their address.
            title = if (position == 0) stringResource(R.string.chat_preview_link) else target.label,
            onOpen = closing { actions.onOpenPreview(target) },
            onOpenInBrowser = closing { actions.onOpenPreviewInBrowser(target) },
        )
    }
    if (state.isLocalRuntime) {
        panelProcesses(state.processes, PROCESSES_SHOWN).forEach { process ->
            ProcessRow(process = process, onClick = manage?.let(closing) ?: {})
        }
    }
    state.extraRows.forEach { row ->
        PanelRow(
            icon = row.icon,
            title = row.title,
            subtitle = row.subtitle,
            onClick = closing(row.onClick),
            modifier = Modifier.testTag("session-tools-extra-${row.key}"),
        )
    }
}

@Composable
private fun PreviewRow(
    target: PreviewTarget.Url,
    title: String,
    onOpen: () -> Unit,
    onOpenInBrowser: () -> Unit,
) {
    val colors = LocalThemeColors.current
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copied = stringResource(R.string.action_copied)
    PanelRow(
        icon = Icons.Default.Language,
        title = title,
        subtitle = target.label,
        look = PanelRowLook(highlighted = true, statusColor = colors.statusRunning),
        onClick = onOpen,
        modifier = Modifier.testTag("session-tools-preview"),
    ) {
        IconButton(onClick = onOpenInBrowser) {
            Icon(
                Icons.Default.OpenInBrowser,
                contentDescription = stringResource(R.string.side_panel_open_in_browser),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = {
            clipboard.setText(AnnotatedString(target.url))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
            }
        }) {
            Icon(
                Icons.Default.ContentCopy,
                contentDescription = stringResource(R.string.side_panel_copy_address),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun ProcessRow(
    process: SupervisedProcess,
    onClick: () -> Unit,
) {
    val colors = LocalThemeColors.current
    val status =
        when (process.status) {
            SupervisedStatus.RUNNING -> stringResource(R.string.processes_status_running)
            SupervisedStatus.RESTARTING -> stringResource(R.string.processes_status_restarting)
            SupervisedStatus.CRASHED -> stringResource(R.string.processes_status_crashed, process.exitCode ?: -1)
            SupervisedStatus.EXITED -> stringResource(R.string.processes_status_exited)
            SupervisedStatus.STOPPED -> stringResource(R.string.processes_status_stopped)
        }
    val subtitle = process.port?.let { port -> "$status · ${stringResource(R.string.processes_port, port)}" } ?: status
    PanelRow(
        icon = Icons.Default.Memory,
        title = process.spec.name,
        subtitle = subtitle,
        look =
            PanelRowLook(
                statusColor =
                    when (process.status) {
                        SupervisedStatus.RUNNING -> colors.statusRunning
                        SupervisedStatus.RESTARTING -> colors.warning
                        SupervisedStatus.CRASHED -> colors.statusError
                        SupervisedStatus.EXITED, SupervisedStatus.STOPPED -> colors.statusIdle
                    },
            ),
        onClick = onClick,
        modifier = Modifier.testTag("session-tools-process"),
    )
}

/** What git says changed in the chat's folder, conflicts first, linking to Source control. */
@Composable
internal fun ChangesSection(
    git: SessionGitSummary,
    onOpenSourceControl: (() -> Unit)?,
) {
    val colors = LocalThemeColors.current
    DrawerSectionHeader(
        text =
            if (git.changeCount == 0) {
                stringResource(R.string.side_panel_section_changes)
            } else {
                pluralStringResource(R.plurals.side_panel_changes_count, git.changeCount, git.changeCount)
            },
        collapsible = false,
        trailing =
            if (onOpenSourceControl != null) {
                (
                    {
                        SectionLink(
                            stringResource(R.string.side_panel_open),
                            onOpenSourceControl,
                        )
                    }
                )
            } else {
                null
            },
    )
    if (git.changeCount == 0) {
        PanelRow(
            icon = Icons.Default.CheckCircle,
            title = stringResource(R.string.side_panel_git_clean),
            onClick = onOpenSourceControl ?: {},
            enabled = onOpenSourceControl != null,
            look = PanelRowLook(dimWhenDisabled = false, iconTint = colors.success),
        )
        return
    }
    panelChanges(git.changes, CHANGES_SHOWN).forEach { change ->
        ChangeRow(change = change, onClick = onOpenSourceControl ?: {})
    }
    val hidden = git.changeCount - CHANGES_SHOWN
    if (hidden > 0) {
        PanelRow(
            icon = Icons.Default.MoreHoriz,
            title = pluralStringResource(R.plurals.side_panel_changes_more, hidden, hidden),
            onClick = onOpenSourceControl ?: {},
            enabled = onOpenSourceControl != null,
        )
    }
}

@Composable
private fun ChangeRow(
    change: GitFileChange,
    onClick: () -> Unit,
) {
    val colors = LocalThemeColors.current
    val kind = change.kind()
    val tint =
        when (kind) {
            ChangeKind.ADDED, ChangeKind.UNTRACKED -> colors.success
            ChangeKind.DELETED, ChangeKind.CONFLICTED -> colors.destructive
            ChangeKind.RENAMED -> colors.secondary
            ChangeKind.MODIFIED -> colors.warning
        }
    val (name, folder) = splitPath(change.path)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm)
                .clip(AppShapes.md)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = Spacing.md, vertical = Spacing.sm)
                .semantics(mergeDescendants = true) {}
                .testTag("session-tools-change"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        // A letter in a tinted square, the way editors mark changed files in their explorer.
        Box(
            modifier =
                Modifier
                    .size(20.dp)
                    .clip(AppShapes.sm)
                    .background(tint.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = kind.letter(),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = tint,
                textAlign = TextAlign.Center,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            folder?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.StartEllipsis,
                )
            }
        }
    }
}

/** The project's actions from `.and-code/actions.json`, and a warning row when it can't be read. */
@Composable
internal fun ProjectActionsSection(
    state: SessionToolsUiState,
    onRun: (ProjectAction) -> Unit,
) {
    if (state.projectActions.isEmpty() && !state.projectActionsMalformed) return
    DrawerSectionHeader(text = stringResource(R.string.side_panel_section_actions), collapsible = false)
    state.projectActions.forEach { action ->
        PanelRow(
            icon = if (action.interactive) Icons.Default.Terminal else Icons.Default.PlayArrow,
            title = action.label,
            subtitle = action.command,
            onClick = { onRun(action) },
            look = PanelRowLook(subtitleMonospace = true),
        )
    }
    if (state.projectActionsMalformed) {
        PanelRow(
            icon = Icons.Default.ErrorOutline,
            title = stringResource(R.string.project_actions_malformed_title),
            look = PanelRowLook(iconTint = LocalThemeColors.current.warning),
            subtitle = stringResource(R.string.project_actions_malformed_desc),
            enabled = false,
            onClick = {},
        )
    }
}

/**
 * What this chat has used: how full the context window is, with the ways to see why and to make
 * room, then tokens and cost the way Claude Code's `/cost` or Cline's task header add them up.
 */
@Composable
internal fun ThisChatSection(
    state: SessionToolsUiState,
    chatActions: SessionToolsChatActions,
    onOpenUsage: (() -> Unit)?,
    onSetAgentChatAccess: ((AgentChatAccess) -> Unit)? = null,
) {
    DrawerSectionHeader(text = stringResource(R.string.side_panel_section_chat), collapsible = false)
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = Spacing.xs)
                .testTag("session-usage"),
        shape = AppShapes.lg,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            state.context?.let { fill -> ContextFillBlock(fill, chatActions) }
            val usage = state.usage
            if (usage != null) {
                UsageStats(usage)
            } else if (state.context == null) {
                Text(
                    text = stringResource(R.string.side_panel_no_usage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    PanelRow(
        icon = Icons.Default.Inventory2,
        title = stringResource(R.string.artifacts_title),
        enabled = state.artifactCount > 0,
        onClick = chatActions.onOpenArtifacts,
        modifier = Modifier.testTag("session-tools-artifacts"),
    ) {
        if (state.artifactCount > 0) CountBadge(state.artifactCount)
    }
    PanelRow(
        icon = Icons.Default.Description,
        title = stringResource(R.string.session_tools_transcript),
        subtitle = stringResource(R.string.session_tools_transcript_subtitle),
        enabled = chatActions.onOpenTranscript != null,
        onClick = chatActions.onOpenTranscript ?: {},
        modifier = Modifier.testTag("session-tools-transcript"),
    )
    onOpenUsage?.let { open ->
        PanelRow(
            icon = Icons.Default.Insights,
            title = stringResource(R.string.side_panel_all_usage),
            onClick = open,
            modifier = Modifier.testTag("session-tools-all-usage"),
        )
    }
    // Last of the section, like a setting rather than a destination: it changes the chat, not the screen.
    state.agentChatGrants?.let { grants ->
        AgentAccessRow(enabled = state.agentChatEnabled, grants = grants, onSetAccess = onSetAgentChatAccess)
    }
}

/**
 * What agents may do with the open chat without asking: off with the feature itself, else asking
 * (the default), allowed or blocked. Tapping picks one of the three in a dialog, so the panel
 * stays open behind it.
 */
@Composable
private fun AgentAccessRow(
    enabled: Boolean,
    grants: AgentChatGrants,
    onSetAccess: ((AgentChatAccess) -> Unit)?,
) {
    var choosing by remember { mutableStateOf(false) }
    val level = grants.access
    val subtitle =
        when {
            // The reason it cannot be changed here, rather than a dead row.
            !enabled -> stringResource(R.string.agent_chat_access_off)
            level == AgentChatAccess.BLOCK -> stringResource(R.string.agent_chat_access_blocked)
            level == AgentChatAccess.ALLOW -> stringResource(R.string.agent_chat_access_allowed)
            // "Always allow" on one approval leaves the other half still asking; that is worth saying.
            grants.read -> stringResource(R.string.agent_chat_access_read_only)
            grants.send -> stringResource(R.string.agent_chat_access_send_only)
            else -> stringResource(R.string.agent_chat_access_ask)
        }
    val changeable = enabled && onSetAccess != null
    PanelRow(
        icon = Icons.Default.Forum,
        title = stringResource(R.string.agent_chat_access_title),
        subtitle = subtitle,
        enabled = changeable,
        onClick = { choosing = true },
        modifier = Modifier.testTag("session-tools-agent-access"),
    ) {
        if (changeable) {
            TextButton(onClick = { choosing = true }) { Text(agentAccessLabel(level)) }
        }
    }
    if (choosing) {
        val pick: (AgentChatAccess) -> Unit = { picked ->
            onSetAccess?.invoke(picked)
            choosing = false
        }
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(stringResource(R.string.agent_chat_access_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    AgentAccessOption(
                        access = AgentChatAccess.ASK,
                        selected = level,
                        label = R.string.agent_chat_access_option_ask,
                        description = R.string.agent_chat_access_option_ask_desc,
                        onPick = pick,
                    )
                    AgentAccessOption(
                        access = AgentChatAccess.ALLOW,
                        selected = level,
                        label = R.string.agent_chat_access_option_allow,
                        description = R.string.agent_chat_access_option_allow_desc,
                        onPick = pick,
                    )
                    AgentAccessOption(
                        access = AgentChatAccess.BLOCK,
                        selected = level,
                        label = R.string.agent_chat_access_option_block,
                        description = R.string.agent_chat_access_option_block_desc,
                        onPick = pick,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun agentAccessLabel(level: AgentChatAccess): String =
    stringResource(
        when (level) {
            AgentChatAccess.ASK -> R.string.agent_chat_access_option_ask
            AgentChatAccess.ALLOW -> R.string.agent_chat_access_option_allow
            AgentChatAccess.BLOCK -> R.string.agent_chat_access_option_block
        },
    )

/** One of the three states, as a radio row that picks it. */
@Composable
private fun AgentAccessOption(
    access: AgentChatAccess,
    selected: AgentChatAccess,
    @StringRes label: Int,
    @StringRes description: Int,
    onPick: (AgentChatAccess) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .selectable(selected = access == selected, role = Role.RadioButton, onClick = { onPick(access) })
                .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        RadioButton(selected = access == selected, onClick = null)
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ContextFillBlock(
    fill: SessionContextFill,
    chatActions: SessionToolsChatActions,
) {
    val colors = LocalThemeColors.current
    val barColor =
        when (fill.level) {
            ContextFillLevel.OK -> colors.accent
            ContextFillLevel.WARN -> colors.warning
            ContextFillLevel.DANGER -> colors.destructive
        }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.testTag("session-tools-context")) {
        Row(modifier = Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.side_panel_context),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text =
                    stringResource(
                        R.string.side_panel_context_value,
                        formatUsageTokens(fill.used),
                        formatUsageTokens(fill.limit),
                        fill.percent,
                    ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            progress = { fill.fraction },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(AppShapes.pill),
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        if (fill.level == ContextFillLevel.DANGER) {
            Text(
                text = stringResource(R.string.side_panel_context_nearly_full),
                style = MaterialTheme.typography.labelSmall,
                color = colors.destructive,
            )
        }
        if (chatActions.onOpenContextBreakdown != null || chatActions.onCompact != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                chatActions.onOpenContextBreakdown?.let { open ->
                    SectionLink(stringResource(R.string.side_panel_context_details), open)
                }
                chatActions.onCompact?.let { compact ->
                    SectionLink(stringResource(R.string.context_breakdown_compact), compact)
                }
            }
        }
    }
}

/** In, out, cached and cost, as a grid of four small figures. */
@Composable
private fun UsageStats(usage: SessionUsage) {
    val cost =
        when {
            usage.costUsd != null -> formatUsd(usage.costUsd)
            // A list-price estimate for runtimes that report no cost, marked so it isn't read as a bill.
            usage.estimatedCostUsd != null -> "≈${formatUsd(usage.estimatedCostUsd)}"
            else -> stringResource(R.string.usage_stat_none)
        }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Row {
            UsageStat(stringResource(R.string.side_panel_stat_in), formatUsageTokens(usage.readTokens))
            UsageStat(stringResource(R.string.side_panel_stat_out), formatUsageTokens(usage.outputTokens + usage.reasoningTokens))
        }
        Row {
            UsageStat(stringResource(R.string.side_panel_stat_cached), formatUsageTokens(usage.cacheReadTokens))
            UsageStat(stringResource(R.string.side_panel_stat_cost), cost)
        }
    }
}

@Composable
private fun RowScope.UsageStat(
    label: String,
    value: String,
) {
    Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** A small text button for a section's header or a card's own actions. */
@Composable
private fun SectionLink(
    label: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = 0.dp),
        modifier = Modifier.height(28.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CountBadge(count: Int) {
    Box(
        modifier =
            Modifier
                .padding(end = Spacing.sm)
                .widthIn(min = 22.dp)
                .clip(AppShapes.pill)
                .background(MaterialTheme.colorScheme.secondaryContainer)
                .padding(horizontal = 6.dp, vertical = Spacing.hairline),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/**
 * One row of the panel, laid out like the left drawer's rows: an icon, a title over an optional
 * caption, and room at the end for buttons. [PanelRowLook.statusColor] adds a live dot on the
 * icon, the way the drawer marks a running chat.
 */
@Composable
private fun PanelRow(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    look: PanelRowLook = PanelRowLook(),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val highlighted = look.highlighted
    val alpha = if (enabled || !look.dimWhenDisabled) 1f else DISABLED_ALPHA
    val colors = LocalThemeColors.current
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.sm)
                .clip(AppShapes.md)
                .then(
                    if (highlighted) {
                        Modifier.background(
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = HIGHLIGHT_ALPHA),
                        )
                    } else {
                        Modifier
                    },
                ).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(start = Spacing.md, end = if (trailing != null) 0.dp else Spacing.md)
                .padding(vertical = if (trailing != null) Spacing.xs else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Box {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint =
                    (look.iconTint ?: if (highlighted) colors.accent else MaterialTheme.colorScheme.onSurfaceVariant).copy(
                        alpha = alpha,
                    ),
                modifier = Modifier.size(20.dp),
            )
            look.statusColor?.let { dot ->
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(1.5.dp)
                            .clip(CircleShape)
                            .background(dot),
                )
            }
        }
        Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(Spacing.hairline))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = if (look.subtitleMonospace) FontFamily.Monospace else null,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke(this)
    }
}

/** How a [PanelRow] stands out: kept apart from its content so rows read at a glance. */
@Immutable
private data class PanelRowLook(
    val highlighted: Boolean = false,
    val dimWhenDisabled: Boolean = true,
    val subtitleMonospace: Boolean = false,
    val iconTint: Color? = null,
    val statusColor: Color? = null,
)

private const val DISABLED_ALPHA = 0.48f
private const val HIGHLIGHT_ALPHA = 0.55f
