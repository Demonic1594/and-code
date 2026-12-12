package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.PromptAttachment

/**
 * Appends a reference for every [PromptAttachment] copied into the workspace, so the agent can open
 * it from disk (some also go inline as file parts). Returns [text] unchanged when there is nothing to reference.
 * [noteTemplate] has one `%s`, for the file's path in the workspace.
 */
internal fun appendWorkspaceAttachmentRefs(
    text: String,
    attachments: List<PromptAttachment>,
    noteTemplate: String,
): String {
    if (attachments.isEmpty()) return text
    val refs =
        attachments.joinToString("\n") { attachment ->
            noteTemplate.format(attachment.workspacePath.orEmpty())
        }
    return if (text.isBlank()) refs else "$text\n\n$refs"
}

/**
 * If [text] invokes a command or skill the backend knows about, returns it as `(name, arguments)`.
 *
 * App-level commands (`/new`, `/clear`, …) are not backend commands, so they are left alone and
 * keep their existing handling.
 */
internal fun ChatUiState.matchSlashCommand(text: String): Pair<String, String>? {
    if (!text.startsWith("/")) return null
    val firstLineEnd = text.indexOf('\n')
    val firstLine = if (firstLineEnd == -1) text else text.substring(0, firstLineEnd)
    val tokens = firstLine.split(" ")
    val rawName = tokens.firstOrNull()?.trimStart('/')?.trim().orEmpty()
    if (rawName.isEmpty()) return null
    val restOfLine = tokens.drop(1).joinToString(" ")
    val restOfInput = if (firstLineEnd == -1) "" else text.substring(firstLineEnd + 1)
    val arguments =
        when {
            restOfLine.isNotEmpty() && restOfInput.isNotEmpty() -> "$restOfLine\n$restOfInput"
            else -> restOfLine + restOfInput
        }
    val state = this
    val known =
        state.slashCommands.any { it.name == rawName } || state.slashSkills.any { it.name == rawName }
    return if (known) rawName to arguments else null
}
