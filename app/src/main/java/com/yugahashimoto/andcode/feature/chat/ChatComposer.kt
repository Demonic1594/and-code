package com.yugahashimoto.andcode.feature.chat

import android.content.ClipData
import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.selectablePrimaryAgents
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import com.yugahashimoto.andcode.runtime.SubscriptionRateLimit
import com.yugahashimoto.andcode.runtime.local.AntigravityPermissionMode
import com.yugahashimoto.andcode.runtime.local.ClaudePermissionMode
import com.yugahashimoto.andcode.runtime.local.SystemPromptPreset
import com.yugahashimoto.andcode.ui.components.VolumeMeter
import com.yugahashimoto.andcode.ui.theme.AppShapes
import com.yugahashimoto.andcode.ui.theme.CodeFontFamily
import com.yugahashimoto.andcode.ui.theme.Spacing

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatComposer(
    inputValue: TextFieldValue,
    onInputValueChange: (TextFieldValue) -> Unit,
    isRunning: Boolean,
    onSend: () -> Unit,
    onAbort: () -> Unit,
    onMic: () -> Unit,
    isListening: Boolean,
    isSpeechProcessing: Boolean,
    modelLabel: String,
    onModelChipClick: () -> Unit,
    agents: List<OpenCodeAgent>,
    selectedAgentId: String?,
    onSelectAgent: (String) -> Unit,
    onRefreshAgents: () -> Unit,
    agentsLoading: Boolean = false,
    isCodex: Boolean = false,
    defaultEffort: String? = null,
    thinkingOptions: List<String>,
    selectedVariant: String?,
    onSelectVariant: (String?) -> Unit,
    fastModeAvailable: Boolean,
    fastModeEnabled: Boolean,
    fastModeDescription: String?,
    onToggleFastMode: (Boolean) -> Unit,
    ultracodeAvailable: Boolean = false,
    ultracodeEnabled: Boolean = false,
    worktreeAvailable: Boolean = false,
    worktreeEnabled: Boolean = false,
    worktreeOnServer: Boolean = false,
    onToggleWorktree: (Boolean) -> Unit = {},
    onToggleUltracode: (Boolean) -> Unit = {},
    attachments: List<PromptAttachment>,
    onAttach: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    autoAcceptPermissions: Boolean,
    supportsPermissions: Boolean,
    onToggleAutoAccept: (Boolean) -> Unit,
    claudePermissionMode: ClaudePermissionMode?,
    onSelectClaudePermissionMode: (ClaudePermissionMode) -> Unit,
    antigravityPermissionMode: AntigravityPermissionMode?,
    onSelectAntigravityPermissionMode: (AntigravityPermissionMode) -> Unit,
    systemPromptPresets: List<SystemPromptPreset>,
    selectedSystemPromptId: String?,
    onSelectSystemPrompt: (String?) -> Unit,
    sendBehavior: String,
    /**
     * True for a runtime that always queues a send behind a running turn instead of interrupting it
     * (Antigravity), so the composer offers send-while-running the way the "queue" setting does.
     */
    forcesQueue: Boolean = false,
    /** Whether the runtime can take a prompt into a running turn; see [runningSendAction]. */
    supportsSteering: Boolean = false,
    enterToSend: Boolean,
    contextTokensUsed: Long,
    contextLimit: Long,
    tokensPerSecond: Double,
    /** Opens the context window sheet from the meter; null when the agent does not report what fills it. */
    onOpenContextBreakdown: (() -> Unit)? = null,
    showSlashCommands: Boolean,
    slashCommands: List<OpenCodeCommand>,
    slashSkills: List<OpenCodeSkill>,
    savedPrompts: List<SavedPrompt>,
    /** Whether `/btw` is offered: the chat exists and its agent answers side questions. */
    sideQuestions: Boolean = false,
    onSlashCommandSelect: (SlashSuggestion) -> Unit,
    /** Issues linked in the draft, read from GitHub; each is offered as a chip that puts the issue in. */
    linkedIssues: List<IssueThread>,
    onUseIssue: (IssueThread) -> Unit,
    pullRequests: List<ChatPullRequest>,
    onOpenUrl: (String) -> Unit,
    onDismissPullRequest: (String) -> Unit,
    attachedImages: List<Bitmap>,
    onRemoveImage: (Int) -> Unit,
    onCameraLaunch: () -> Unit,
    onGalleryLaunch: () -> Unit,
    onPasteImage: () -> Unit,
    /**
     * An image the keyboard itself delivered (Gboard's clipboard chip), as a clip to attach.
     * The second parameter is the delivery's platform payload: it carries the URI permission
     * grant for keyboard-delivered content, which the platform revokes once the payload is
     * garbage-collected — the receiver must hold it until the image has been read.
     */
    onReceiveImageContent: (clip: ClipData, permissionAnchor: Any?) -> Unit = { _, _ -> },
    /** Subscription quota snapshot for the selected runtime, or null when unknown/unsupported. */
    rateLimit: SubscriptionRateLimit? = null,
    selectedModelId: String? = null,
    supportsRateLimits: Boolean = false,
    rateLimitsRefreshing: Boolean = false,
    onRateLimitClick: () -> Unit = {},
) {
    val input = inputValue.text
    val voiceActive = isListening || isSpeechProcessing
    var showAttachMenu by remember { mutableStateOf(false) }
    // How many lines the message takes, so a long one can be opened full screen.
    var inputLines by remember { mutableIntStateOf(1) }
    var composerExpanded by rememberSaveable { mutableStateOf(false) }
    if (composerExpanded) {
        ExpandedComposer(
            value = inputValue,
            onValueChange = onInputValueChange,
            onCollapse = { composerExpanded = false },
        )
    }
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val currentOnPasteImage by rememberUpdatedState(onPasteImage)
    val baseTextToolbar = LocalTextToolbar.current
    val imagePasteToolbar =
        remember(baseTextToolbar, context) {
            ImagePasteTextToolbar(
                delegate = baseTextToolbar,
                canPasteImage = { context.clipboardHasImage() },
                onPasteImage = { currentOnPasteImage() },
            )
        }
    var showRunSettings by remember { mutableStateOf(false) }
    val openRunSettings = {
        showRunSettings = true
        // Opening the sheet on an OpenCode runtime whose agents never loaded retries the load, as
        // tapping the old mode chip did.
        // Codex, Claude Code and Antigravity show no agents there.
        val showsAgents = !isCodex && claudePermissionMode == null && antigravityPermissionMode == null
        if (showsAgents && agents.selectablePrimaryAgents().isEmpty() && !agentsLoading) onRefreshAgents()
    }
    // App commands run in the app instead of reaching the agent (upstream #758). The agent and
    // attach pickers live in this composer, so it opens them; the caller clears the input and runs the rest.
    val selectSlashSuggestion: (SlashSuggestion) -> Unit = { suggestion ->
        when ((suggestion as? SlashSuggestion.App)?.command?.action) {
            SlashAction.AGENT -> openRunSettings()
            SlashAction.ATTACH -> showAttachMenu = true
            else -> Unit
        }
        onSlashCommandSelect(suggestion)
    }
    // Sending a bare app command typed in full runs it, as picking it from the popup does. A side
    // question (/btw) is the send path's own.
    val sendOrRunSlashCommand: () -> Unit = {
        val appCommand =
            SlashCommandRegistry.appCommandFor(inputValue.text, slashCommands, slashSkills)
                ?.takeIf { it.action != SlashAction.SIDE_QUESTION }
        if (appCommand != null) selectSlashSuggestion(SlashSuggestion.App(appCommand)) else onSend()
    }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 10.dp, vertical = Spacing.sm),
    ) {
        if (showSlashCommands) {
            val filtered = SlashCommandRegistry.suggestions(input, slashCommands, slashSkills, savedPrompts, sideQuestions)
            if (filtered.isNotEmpty()) {
                Card(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = Spacing.xs),
                    shape = AppShapes.md,
                ) {
                    Column(modifier = Modifier.padding(vertical = Spacing.xs)) {
                        filtered.forEach { suggestion ->
                            val descriptionRes = suggestion.descriptionRes
                            val description =
                                when {
                                    descriptionRes != null -> stringResource(descriptionRes)
                                    // Marked so the user can tell the project's prompt from their own of the same kind.
                                    suggestion is SlashSuggestion.Saved && suggestion.prompt.isFromRepo ->
                                        stringResource(R.string.slash_saved_from_project, suggestion.description)
                                    else -> suggestion.description
                                }
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = suggestion.name,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = { selectSlashSuggestion(suggestion) },
                            )
                        }
                    }
                }
            }
        }

        FileMentionList(inputValue, onInputValueChange)

        PullRequestLinkBar(
            pullRequests = pullRequests,
            onOpenUrl = onOpenUrl,
            onDismiss = onDismissPullRequest,
            modifier = Modifier.padding(bottom = 6.dp),
        )

        LinkedIssueChips(
            issues = linkedIssues,
            onUse = onUseIssue,
            modifier = Modifier.padding(bottom = Spacing.xs),
        )

        if (attachedImages.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.padding(bottom = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(attachedImages) { index, bitmap ->
                    Box {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.cd_attached_image),
                            modifier =
                                Modifier
                                    .size(56.dp)
                                    .clip(AppShapes.sm),
                            contentScale = ContentScale.Crop,
                        )
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.cd_remove_image),
                            modifier =
                                Modifier
                                    .size(18.dp)
                                    .align(Alignment.TopEnd)
                                    .clickable { onRemoveImage(index) },
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }

        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .dismissComposerMenuOnTap(LocalView.current, baseTextToolbar),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = Spacing.sm)) {
                if (attachments.isNotEmpty()) {
                    AttachmentTray(attachments = attachments, onRemove = onRemoveAttachment)
                    Spacer(Modifier.height(6.dp))
                }
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                ) {
                    if (input.isEmpty()) {
                        Text(
                            text = stringResource(R.string.chat_message_placeholder),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // A copied screenshot is an image, which the field itself cannot paste: the
                    // toolbar and the paste shortcut attach it instead (issue #401).
                    CompositionLocalProvider(LocalTextToolbar provides imagePasteToolbar) {
                        BasicTextField(
                            value = inputValue,
                            onValueChange = onInputValueChange,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    // The keyboard's own image paste (Gboard's clipboard chip) arrives
                                    // as rich content through the input connection, not the clipboard;
                                    // without a receiver the keyboard refuses ("does not support image
                                    // pasting here") before the app is ever asked.
                                    // Text still wins over an image, the way shouldPasteImage decides
                                    // for the clipboard paths.
                                    .contentReceiver(
                                        receiveContentListener =
                                            ReceiveContentListener { content ->
                                                if (shouldPasteImage(
                                                        hasText = content.hasMediaType(MediaType.Text),
                                                        hasImage = content.hasMediaType(MediaType.Image),
                                                    )
                                                ) {
                                                    onReceiveImageContent(content.clipEntry.clipData, content.platformTransferableContent)
                                                    null // Consumed: the image became an attachment.
                                                } else {
                                                    content
                                                }
                                            },
                                    )
                                    .testTag(COMPOSER_INPUT_TAG)
                                    .onPreviewKeyEvent { event ->
                                        val pasteImage =
                                            event.type == KeyEventType.KeyDown &&
                                                // Holding the keys repeats KeyDown, which would attach the image again.
                                                event.nativeKeyEvent.repeatCount == 0 &&
                                                isPasteShortcut(event.key, event.isCtrlPressed, event.isShiftPressed) &&
                                                shouldPasteImage(clipboardManager.hasText(), context.clipboardHasImage())
                                        if (pasteImage) currentOnPasteImage()
                                        pasteImage
                                    },
                            minLines = 1,
                            maxLines = ComposerLimits.MAX_LINES,
                            onTextLayout = { layout -> inputLines = layout.lineCount },
                            textStyle =
                                TextStyle(
                                    color = MaterialTheme.colorScheme.onSurface,
                                    fontSize = MaterialTheme.typography.bodyLarge.fontSize,
                                    lineHeight = MaterialTheme.typography.bodyLarge.lineHeight,
                                    // Follow the typed content's direction so Arabic (RTL) input lays
                                    // out correctly even when the app language is LTR (issue #341).
                                    textDirection = TextDirection.Content,
                                ),
                            keyboardOptions =
                                KeyboardOptions(
                                    imeAction =
                                        if (enterToSend) ImeAction.Send else ImeAction.Default,
                                ),
                            keyboardActions =
                                KeyboardActions(
                                    onSend = {
                                        if (enterToSend) {
                                            sendOrRunSlashCommand()
                                        }
                                    },
                                ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        )
                    }
                }
                if (isListening || isSpeechProcessing) {
                    Spacer(Modifier.height(8.dp))
                    if (isListening) {
                        ListeningStatus(modifier = Modifier.fillMaxWidth())
                    } else {
                        ProcessingStatus(modifier = Modifier.fillMaxWidth())
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    // The model chip takes what the buttons leave and ellipsizes, so on a narrow screen
                    // it gives way rather than pushing the send button out.
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    ) {
                        Box {
                            AttachButton(onClick = { showAttachMenu = true })
                            DropdownMenu(
                                expanded = showAttachMenu,
                                onDismissRequest = { showAttachMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.attach_file)) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.AutoMirrored.Filled.InsertDriveFile,
                                            contentDescription = stringResource(R.string.cd_attach_file),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        showAttachMenu = false
                                        onAttach()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.attach_camera)) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.CameraAlt,
                                            contentDescription = stringResource(R.string.cd_camera),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        showAttachMenu = false
                                        onCameraLaunch()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.attach_gallery)) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.PhotoLibrary,
                                            contentDescription = stringResource(R.string.cd_gallery),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        showAttachMenu = false
                                        onGalleryLaunch()
                                    },
                                )
                            }
                        }
                        CompactContextButton(
                            label = modelLabel,
                            maxWidth = 168.dp,
                            onClick = onModelChipClick,
                        )
                    }
                    if (isListening) {
                        VolumeMeter(amplitude = 0.5f, idle = true)
                    }
                    val micContainerColor =
                        if (voiceActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    val micContentColor =
                        if (voiceActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    // Not while dictating: the dictated text replaces the field, and the stop button
                    // would be hidden behind the full-screen editor.
                    if (!voiceActive && shouldOfferExpandedComposer(inputLines)) {
                        IconButton(
                            onClick = { composerExpanded = true },
                            modifier = Modifier.size(38.dp).testTag("chat-expand-composer"),
                        ) {
                            Icon(
                                Icons.Default.OpenInFull,
                                contentDescription = stringResource(R.string.cd_expand_composer),
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Surface(
                        modifier =
                            Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(19.dp))
                                .testTag("chat-mic-button"),
                        shape = RoundedCornerShape(19.dp),
                        color = micContainerColor,
                    ) {
                        IconButton(onClick = onMic, modifier = Modifier.fillMaxSize()) {
                            Icon(
                                if (voiceActive) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription =
                                    stringResource(if (voiceActive) R.string.stop_run else R.string.voice),
                                modifier = Modifier.size(21.dp),
                                tint = micContentColor,
                            )
                        }
                    }
                    if (isRunning) {
                        val runningSend =
                            runningSendAction(
                                sendBehavior = sendBehavior,
                                forcesQueue = forcesQueue,
                                supportsSteering = supportsSteering,
                                sideQuestion = sideQuestions && ChatSideQuestions.questionIn(input) != null,
                            )
                        if (runningSend != RunningSendAction.NONE) {
                            if (runningSend == RunningSendAction.QUEUE || runningSend == RunningSendAction.STEER) {
                                val steering = runningSend == RunningSendAction.STEER
                                Surface(
                                    shape = AppShapes.pill,
                                    color =
                                        if (steering) {
                                            MaterialTheme.colorScheme.secondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.tertiaryContainer
                                        },
                                    contentColor =
                                        if (steering) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        },
                                ) {
                                    Text(
                                        text = stringResource(if (steering) R.string.send_behavior_steer else R.string.status_queued),
                                        modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                            FilledIconButton(
                                onClick = sendOrRunSlashCommand,
                                enabled = input.isNotBlank() || attachments.isNotEmpty(),
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Send,
                                    contentDescription = stringResource(R.string.send_description),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        FilledIconButton(onClick = onAbort, modifier = Modifier.size(38.dp)) {
                            Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.stop_run))
                        }
                    } else {
                        FilledIconButton(
                            onClick = sendOrRunSlashCommand,
                            enabled = input.isNotBlank() || attachments.isNotEmpty(),
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.Send,
                                contentDescription = stringResource(R.string.send_description),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        val runSettings =
            RunSettings(
                agents = agents,
                selectedAgentId = selectedAgentId,
                agentsLoading = agentsLoading,
                permissionMode =
                    when {
                        claudePermissionMode != null ->
                            PermissionModeSelection(
                                selectedId = claudePermissionMode.cliValue,
                                selectedLabelRes = claudePermissionMode.labelRes,
                                options = ClaudePermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                                onSelect = { id -> onSelectClaudePermissionMode(ClaudePermissionMode.fromCliValue(id)) },
                            )
                        // Antigravity's modes were once offered through the agent chip, where the
                        // globally remembered agent id overrode the mode settings chose; the choice
                        // now comes from - and goes back to - that same setting.
                        antigravityPermissionMode != null ->
                            PermissionModeSelection(
                                selectedId = antigravityPermissionMode.cliValue,
                                selectedLabelRes = antigravityPermissionMode.labelRes,
                                options = AntigravityPermissionMode.entries.map { PermissionModeOption(it.cliValue, it.labelRes) },
                                onSelect = { id -> onSelectAntigravityPermissionMode(AntigravityPermissionMode.fromCliValue(id)) },
                            )
                        else -> null
                    },
                supportsAutoAccept = supportsPermissions,
                autoAccept = autoAcceptPermissions,
                thinkingOptions = thinkingOptions,
                isCodex = isCodex,
                defaultEffort = defaultEffort,
                selectedThinking = selectedVariant,
                fastModeAvailable = fastModeAvailable,
                fastModeEnabled = fastModeEnabled,
                fastModeDescription = fastModeDescription,
                systemPromptPresets = systemPromptPresets,
                selectedSystemPromptId = selectedSystemPromptId,
                ultracodeAvailable = ultracodeAvailable,
                ultracodeEnabled = ultracodeEnabled,
                worktreeAvailable = worktreeAvailable,
                worktreeEnabled = worktreeEnabled,
                worktreeOnServer = worktreeOnServer,
            )
        if (showRunSettings) {
            RunSettingsSheet(
                settings = runSettings,
                actions =
                    RunSettingsActions(
                        onSelectAgent = onSelectAgent,
                        onRefreshAgents = onRefreshAgents,
                        onToggleAutoAccept = onToggleAutoAccept,
                        onSelectThinking = onSelectVariant,
                        onToggleFastMode = onToggleFastMode,
                        onSelectSystemPrompt = onSelectSystemPrompt,
                        onToggleUltracode = onToggleUltracode,
                        onToggleWorktree = onToggleWorktree,
                    ),
                onDismiss = { showRunSettings = false },
            )
        }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // The run settings on the left; how fast the reply streams and how full the window is
            // on the right, as "150 tok/s · 33k/1.0M ▬", so the two read as one gauge.
            // The chip's box takes all the width the gauge leaves, so the chip is cut short only
            // when the row is really full, and the gauge stays at the right edge.
            Box(modifier = Modifier.weight(1f)) {
                RunSettingsChip(
                    settings = runSettings,
                    onClick = openRunSettings,
                )
            }
            val showSpeed = isRunning && tokensPerSecond >= 0.05
            if (showSpeed) {
                CompactTokenSpeed(tokensPerSecond)
            }
            if (contextLimit > 0L) {
                if (showSpeed) {
                    Text(
                        text = "·",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CompactContextMeter(
                    tokensUsed = contextTokensUsed,
                    contextLimit = contextLimit,
                    onClick = onOpenContextBreakdown,
                )
            }
            // Last, so the quota stays at the edge.
            if (supportsRateLimits) {
                SubscriptionRateLimitRing(
                    rateLimit = rateLimit,
                    selectedModelId = selectedModelId,
                    refreshing = rateLimitsRefreshing,
                    onClick = onRateLimitClick,
                )
            }
        }
    }
}

/** Project files matching the `@` mention at the cursor; picking one puts its path in the mention's place. */
@Composable
private fun FileMentionList(
    inputValue: TextFieldValue,
    onInputValueChange: (TextFieldValue) -> Unit,
) {
    val mentions = LocalFileMentions.current ?: return
    val mention = FileMentions.queryAt(inputValue) ?: return
    if (mentions.results.isEmpty()) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.xs),
        shape = AppShapes.md,
    ) {
        Column(modifier = Modifier.padding(vertical = Spacing.xs)) {
            mentions.results.forEach { path ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = path,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = CodeFontFamily,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    onClick = {
                        onInputValueChange(FileMentions.insert(inputValue, mention, path))
                        mentions.onQuery(null)
                    },
                )
            }
        }
    }
}

@Composable
private fun AttachButton(onClick: () -> Unit) {
    Surface(
        modifier =
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(17.dp))
                .testTag("chat-attach-button"),
        shape = RoundedCornerShape(17.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.fillMaxSize()) {
            Icon(
                Icons.Default.Add,
                contentDescription = stringResource(R.string.chat_attach),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What the composer's send area offers beside Stop while a turn runs. */
internal enum class RunningSendAction {
    /** Stop only: sending would interrupt the turn, which Stop already does. */
    NONE,

    /** Send, marked Queued: the prompt waits behind the running turn. */
    QUEUE,

    /** Send, unmarked: a side question is answered beside the turn, which carries on untouched. */
    SIDE_QUESTION,

    /** Send, marked Steer: the prompt joins the running turn, which carries on with it. */
    STEER,
}

/**
 * The send action mid-turn. A queueing runtime (the "queue" setting, or Antigravity, which always
 * queues, [forcesQueue]) keeps it: the prompt waits behind the running turn instead of interrupting
 * it, so a long turn can still be added to. With "steer" on a runtime that can take a prompt into
 * a running turn ([supportsSteering]), the prompt joins the turn instead. A side question ([sideQuestion]: the draft is `/btw`
 * where `/btw` asks one) keeps it whatever the setting, since it neither interrupts nor queues.
 */
internal fun runningSendAction(
    sendBehavior: String,
    forcesQueue: Boolean,
    sideQuestion: Boolean,
    supportsSteering: Boolean = false,
): RunningSendAction =
    when {
        sideQuestion -> RunningSendAction.SIDE_QUESTION
        forcesQueue -> RunningSendAction.QUEUE
        sendBehavior == "steer" && supportsSteering -> RunningSendAction.STEER
        // "steer" where the runtime cannot steer waits for the turn, as "queue" does.
        sendBehavior == "queue" || sendBehavior == "steer" -> RunningSendAction.QUEUE
        else -> RunningSendAction.NONE
    }
