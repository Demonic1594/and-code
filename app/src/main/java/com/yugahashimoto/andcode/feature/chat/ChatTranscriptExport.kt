package com.yugahashimoto.andcode.feature.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.runtime.local.ATTACHMENT_DIRECTORY
import com.yugahashimoto.andcode.runtime.local.GuestFiles
import java.io.File
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Headings for the exported transcript, resolved from string resources by the caller. */
internal data class TranscriptLabels(
    val user: String,
    val assistant: String,
    val tool: String,
    val error: String,
    val input: String = "Input",
    val output: String = "Output",
    val reasoning: String = "Reasoning",
    /** Format strings, each with the number or numbers they name. */
    val messages: String = "Messages: %1\$d",
    val toolCalls: String = "Tool calls: %1\$d",
    val tokens: String = "%1\$s in · %2\$s out",
    val moreCharacters: String = "… %1\$d more characters",
    val outputCut: String = "…output truncated",
    val subagent: String = "subagent",
    /** Format strings for the header and the turn headings. */
    val turn: String = "Turn %1\$d",
    val session: String = "Session",
    val span: String = "%1\$s → %2\$s",
    val exported: String = "Exported %1\$s",
    val statuses: Map<ToolStatus, String> = emptyMap(),
)

/**
 * The longest input or result of one tool call kept in a transcript. A build log or a file read can
 * run to megabytes; the head of it is what a reader, or an agent given the chat, needs.
 */
internal const val MAX_TRANSCRIPT_TOOL_CHARS = 12_000

/**
 * Renders a chat as Markdown, the whole record of it. A header names the session, the span of time
 * the chat covers, when it was exported and its totals. Each of the user's messages opens a numbered
 * turn (`## Turn n`), and the replies to it follow as `###` headings with their time, model and
 * agent; each tool call shows its name, status, input and result. Reasoning and results sit in
 * `<details>` blocks, so the transcript reads as a conversation where Markdown is rendered and still
 * holds everything for an agent that is given it to read.
 */
internal fun chatTranscriptMarkdown(
    title: String,
    messages: List<ChatMessage>,
    labels: TranscriptLabels,
    exportedAt: Date = Date(),
    sessionId: String? = null,
): String =
    buildString {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        append("# ").append(title.ifBlank { "AndCode chat" }).append("\n\n")
        sessionId?.takeIf { it.isNotBlank() }?.let { append("- ").append(labels.session).append(": `").append(it).append("`\n") }
        if (messages.isNotEmpty()) {
            val span = labels.span.format(time.format(Date(messages.first().timestamp)), time.format(Date(messages.last().timestamp)))
            append("- ").append(span).append("\n")
        }
        append("- ").append(labels.exported.format(time.format(exportedAt))).append("\n")
        summaryLine(messages, labels)?.let { append("- ").append(it).append("\n") }
        var turn = 0
        messages.forEach { message ->
            if (message.isUser) {
                turn += 1
                append("\n## ").append(labels.turn.format(turn)).append(" · ").append(labels.user)
            } else {
                append("\n### ").append(labels.assistant)
            }
            append(" · ").append(time.format(Date(message.timestamp)))
            message.model?.let { append(" · ").append(it.providerId).append('/').append(it.modelId) }
            message.agent?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
            append("\n\n")
            message.attachments.forEach { attachment ->
                append("- 📎 `").append(attachment.workspacePath ?: attachment.filename).append("`\n")
            }
            if (message.attachments.isNotEmpty()) append('\n')
            message.parts.forEach { part -> appendPart(part, labels) }
        }
    }.trimEnd() + "\n"

/** Messages, tool calls, tokens and cost, for the line under the title; null for an empty chat. */
private fun summaryLine(
    messages: List<ChatMessage>,
    labels: TranscriptLabels,
): String? {
    if (messages.isEmpty()) return null
    val tools = messages.sumOf { message -> message.parts.count { it is ChatPart.Tool } }
    val tokens = messages.mapNotNull { it.tokens }
    val cost = messages.mapNotNull { it.costUsd }.sum()
    return buildList {
        add(labels.messages.format(messages.size))
        if (tools > 0) add(labels.toolCalls.format(tools))
        if (tokens.isNotEmpty()) add(labels.tokens.format(tokens.sumOf { it.input }.toString(), tokens.sumOf { it.output }.toString()))
        if (cost > 0) add("$" + String.format(Locale.US, "%.4f", cost))
    }.joinToString(" · ")
}

private fun StringBuilder.appendPart(
    part: ChatPart,
    labels: TranscriptLabels,
) {
    when (part) {
        is ChatPart.Text -> if (part.text.isNotBlank()) append(part.text.trim()).append("\n\n")
        is ChatPart.Reasoning ->
            if (part.text.isNotBlank()) {
                append("<details><summary>").append(labels.reasoning).append("</summary>\n\n")
                // A closing tag in the text would end the block early and spill the rest of it out.
                append(part.text.trim().replace("</details>", "&lt;/details>")).append("\n\n</details>\n\n")
            }
        is ChatPart.Tool -> appendTool(part, labels)
        is ChatPart.Patch ->
            if (part.files.isNotEmpty()) {
                part.files.forEach { append("- `").append(it).append("`\n") }
                append('\n')
            }
        is ChatPart.Image -> append(imageMarkdown(part)).append("\n\n")
        is ChatPart.Error -> append("> **").append(labels.error).append(":** ").append(part.message).append("\n\n")
    }
}

private fun StringBuilder.appendTool(
    part: ChatPart.Tool,
    labels: TranscriptLabels,
) {
    append("**").append(labels.tool).append(": `").append(part.name).append("`**")
    part.title?.takeIf { it.isNotBlank() }?.let { append(" - ").append(it.lineSequence().first()) }
    (labels.statuses[part.status] ?: part.status.name.lowercase(Locale.ROOT).takeIf { part.status != ToolStatus.UNKNOWN })
        ?.let { append(" _(").append(it).append(")_") }
    part.subagent?.let { append(" · ").append(labels.subagent) }
    append("\n\n")
    part.input?.takeIf { it.isNotBlank() }?.let { input ->
        append(labels.input).append(":\n\n").append(fenced(clipped(input, false, labels))).append("\n\n")
    }
    part.filePaths.takeIf { it.isNotEmpty() }?.let { paths ->
        paths.forEach { append("- `").append(it).append("`\n") }
        append('\n')
    }
    part.output?.takeIf { it.isNotBlank() }?.let { output ->
        append("<details><summary>").append(labels.output).append("</summary>\n\n")
        append(fenced(clipped(output, part.outputTruncated, labels))).append("\n\n</details>\n\n")
    }
    part.error?.takeIf { it.isNotBlank() }?.let {
        append("> **").append(labels.error).append(":** ").append(it.trim().lineSequence().first()).append("\n\n")
    }
}

/** [text] cut to [MAX_TRANSCRIPT_TOOL_CHARS], saying so when it or the runtime cut it. */
private fun clipped(
    text: String,
    alreadyCut: Boolean,
    labels: TranscriptLabels,
): String {
    val trimmed = text.trimEnd()
    return when {
        trimmed.length > MAX_TRANSCRIPT_TOOL_CHARS ->
            trimmed.take(MAX_TRANSCRIPT_TOOL_CHARS) + "\n" + labels.moreCharacters.format(trimmed.length - MAX_TRANSCRIPT_TOOL_CHARS)
        alreadyCut -> "$trimmed\n${labels.outputCut}"
        else -> trimmed
    }
}

/**
 * The most of a transcript sent inline to an agent on another machine, which gets it as text in
 * the prompt rather than as a file it can page through: about 125k tokens.
 */
internal const val MAX_INLINE_TRANSCRIPT_CHARS = 500_000

/**
 * [markdown] within [MAX_INLINE_TRANSCRIPT_CHARS]: its title line and its latest part, cut at a turn,
 * with [notice] where the start was left out. The latest turns are what a question about the chat
 * is most often about.
 */
internal fun inlineTranscript(
    markdown: String,
    notice: String,
): String {
    if (markdown.length <= MAX_INLINE_TRANSCRIPT_CHARS) return markdown
    val head = markdown.substringBefore("\n## ").trimEnd()
    val budget = MAX_INLINE_TRANSCRIPT_CHARS - head.length - notice.length - "\n\n__\n\n".length
    val tail = markdown.takeLast(budget.coerceAtLeast(0))
    val fromTurn = tail.indexOf("\n## ").takeIf { it >= 0 }?.let { tail.substring(it + 1) } ?: tail
    return "$head\n\n_${notice}_\n\n$fromTurn"
}

/** [text] in a code fence longer than any run of backticks inside it, so it cannot end the fence early. */
internal fun fenced(text: String): String {
    val longest = Regex("`+").findAll(text).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(3, longest + 1))
    return "$fence\n$text\n$fence"
}

/**
 * An image as Markdown. Attached photos travel as `data:` URLs, hundreds of kilobytes of base64
 * each; inlining them would bloat a shared file to megabytes and push a clipboard copy past the
 * binder limit, so those become a named placeholder. Real links are kept.
 */
internal fun imageMarkdown(part: ChatPart.Image): String {
    val name = part.filename?.takeIf(String::isNotBlank) ?: "image"
    return if (part.url.startsWith("data:", ignoreCase = true)) "![$name](attachment:$name)" else "![$name](${part.url})"
}

/**
 * Longest transcript put on the clipboard. The clipboard goes through binder, where a few hundred
 * kilobytes is already risky and around 1 MB crashes the app; anything longer is offered as a share.
 */
internal const val MAX_CLIPBOARD_TRANSCRIPT_CHARS = 200_000

/** A file name that survives every file system the share targets might write to. */
internal fun transcriptFileName(title: String): String {
    val slug =
        title
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(48)
            .ifBlank { "chat" }
    return "andcode-$slug.md"
}

/**
 * Writes [markdown] under cache/exports and opens the system share sheet for it. A file rather than
 * EXTRA_TEXT because a long chat easily passes the ~1 MB binder limit, which crashes the send.
 */
internal fun shareChatTranscript(
    context: Context,
    title: String,
    markdown: String,
    chooserTitle: String,
) {
    val uri = writeChatTranscript(context, title, markdown)
    val send =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    context.startActivity(Intent.createChooser(send, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/**
 * Writes [markdown] under cache/exports and returns a content URI for it, which the share sheet
 * and the composer's attachments both read.
 */
internal fun writeChatTranscript(
    context: Context,
    title: String,
    markdown: String,
): Uri {
    val directory = File(context.cacheDir, "exports").apply { mkdirs() }
    // One export at a time is enough; old ones would otherwise pile up in cache until Android clears it.
    directory.listFiles()?.forEach { it.delete() }
    val file = File(directory, transcriptFileName(title)).apply { writeText(markdown) }
    return FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
}

/**
 * The two ways the chat menu hands the transcript to the agent.
 *
 * [attach] puts it on the next message, like a picked file. [agentReads] instead saves the whole of
 * it in the chat's workspace and hands back a prompt that asks the agent to read it there, so the
 * agent pages through it with its own file tools, as much or as little as the question needs, and
 * nothing is cut for length. Null where the agent cannot open a file the phone writes: a runtime
 * on another machine.
 */
class TranscriptToAgent(
    val attach: (chat: TranscriptChat, messages: List<ChatMessage>) -> Unit = { _, _ -> },
    val agentReads: ((chat: TranscriptChat, messages: List<ChatMessage>, onSaved: (prompt: String) -> Boolean) -> Unit)? = null,
    /** The transcript editor in the session tools panel; null where there is nowhere to keep an edit. */
    val editing: TranscriptEditing? = null,
    /** The user's edited transcript of a session, which every export uses in place of the chat as rendered. */
    val editedText: (sessionId: String?) -> String? = { null },
)

/** Which chat a transcript is of: its title, and its session, which keeps two chats' copies apart. */
data class TranscriptChat(
    val title: String,
    val sessionId: String?,
)

/**
 * The name of the copy of [chat]'s transcript the agent reads. The session's id is in it, not only
 * the title: titles repeat, and one in a script the slug drops (Japanese, Arabic, Russian...) would
 * leave every such chat writing over the same `andcode-chat.md`.
 */
internal fun workspaceTranscriptName(chat: TranscriptChat): String {
    val id = transcriptSessionKey(chat.sessionId)
    val name = transcriptFileName(chat.title).removeSuffix(".md")
    return if (id.isEmpty()) "$name.md" else "$name-$id.md"
}

/**
 * Subdirectory of [ATTACHMENT_DIRECTORY]
 * the agent's copies of a transcript go in.
 */
internal const val TRANSCRIPT_DIRECTORY = "transcripts"

/** The part of a transcript copy's name that comes from its session's id: file-name safe, and short. */
internal fun transcriptSessionKey(sessionId: String?): String = sessionId.orEmpty().replace(Regex("[^A-Za-z0-9_-]+"), "").take(64)

/** `r--------`: the agent's copy of a transcript is a record to read, not a file to edit. */
private val READ_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("r--------")

/**
 * Writes [markdown] as the transcript of [chat] into the transcripts folder of the project at
 * [projectDir] inside the workspace [workspaceRoot], and returns the file. One file per chat,
 * replaced each time, so asking again gives the agent the chat as it is now. Marked read-only: it is
 * a record, and an edit to it would change nothing in the chat anyway.
 *
 * Through [GuestFiles], as every write into the workspace is: the guest can write there, and a link
 * it left in place of a folder on the way must not have the transcript land among this app's own
 * files. The path is taken relative to the workspace root for the same reason, so a project folder
 * the guest turned into a link is refused too. The new copy is renamed over the old one, so the old
 * one being read-only does not stop it.
 *
 * @throws com.yugahashimoto.andcode.runtime.local.GuestPathRefusedException when a folder on the
 *   way is a link.
 */
internal fun writeWorkspaceTranscript(
    workspaceRoot: File,
    projectDir: File,
    chat: TranscriptChat,
    markdown: String,
): File {
    val path = workspaceTranscriptPath(workspaceRoot, projectDir, chat)
    GuestFiles.write(workspaceRoot, path, markdown, READ_ONLY)
    return File(workspaceRoot, path)
}

/**
 * Rewrites the agent's copy of [chat]'s transcript with [markdown], but only where the user already
 * gave the agent one: an edit alone must not put the chat in the project. Returns whether it did.
 */
internal fun refreshWorkspaceTranscript(
    workspaceRoot: File,
    projectDir: File,
    chat: TranscriptChat,
    markdown: String,
): Boolean {
    val path = workspaceTranscriptPath(workspaceRoot, projectDir, chat)
    if (!File(workspaceRoot, path).isFile) return false
    GuestFiles.write(workspaceRoot, path, markdown, READ_ONLY)
    return true
}

private fun workspaceTranscriptPath(
    workspaceRoot: File,
    projectDir: File,
    chat: TranscriptChat,
): String {
    val project = projectDir.absoluteFile.normalize().relativeTo(workspaceRoot.absoluteFile.normalize()).invariantSeparatorsPath
    check(project != ".." && !project.startsWith("../")) { "Transcript folder is outside the workspace" }
    val folder = listOf(project, ATTACHMENT_DIRECTORY, TRANSCRIPT_DIRECTORY).filter { it.isNotEmpty() }.joinToString("/")
    return "$folder/${workspaceTranscriptName(chat)}"
}

/** The transcript's headings in the app's language. */
internal fun transcriptLabels(context: Context): TranscriptLabels =
    TranscriptLabels(
        user = context.getString(R.string.transcript_user),
        assistant = context.getString(R.string.transcript_assistant),
        tool = context.getString(R.string.transcript_tool),
        error = context.getString(R.string.transcript_error),
        input = context.getString(R.string.tool_input_label),
        output = context.getString(R.string.tool_output_label),
        reasoning = context.getString(R.string.reasoning_card_title),
        messages = context.getString(R.string.transcript_messages),
        toolCalls = context.getString(R.string.transcript_tool_calls),
        tokens = context.getString(R.string.chat_usage_tokens),
        moreCharacters = context.getString(R.string.transcript_more_characters),
        outputCut = context.getString(R.string.tool_output_truncated),
        subagent = context.getString(R.string.transcript_subagent),
        turn = context.getString(R.string.transcript_turn),
        session = context.getString(R.string.transcript_session),
        exported = context.getString(R.string.transcript_exported),
        statuses =
            mapOf(
                ToolStatus.PENDING to context.getString(R.string.tool_status_pending),
                ToolStatus.RUNNING to context.getString(R.string.tool_status_running),
                ToolStatus.COMPLETED to context.getString(R.string.tool_status_completed),
                ToolStatus.ERROR to context.getString(R.string.tool_status_error),
            ),
    )

/**
 * Deletes the copies of the chat [sessionId]'s transcript that [writeWorkspaceTranscript] left in the
 * project at [projectDir], for a chat deleted for real: nothing of it should stay behind. Matched by
 * the session part of the name, so a copy saved under an earlier title goes too. Through
 * [GuestFiles], which never follows a link the guest left on the way. Returns how many went.
 */
internal fun deleteWorkspaceTranscripts(
    workspaceRoot: File,
    projectDir: File,
    sessionId: String,
): Int {
    val key = transcriptSessionKey(sessionId).ifEmpty { return 0 }
    val project = projectDir.absoluteFile.normalize().relativeTo(workspaceRoot.absoluteFile.normalize()).invariantSeparatorsPath
    if (project == ".." || project.startsWith("../")) return 0
    val folder = listOf(project, ATTACHMENT_DIRECTORY, TRANSCRIPT_DIRECTORY).filter { it.isNotEmpty() }.joinToString("/")
    return GuestFiles.listFiles(workspaceRoot, folder)
        .filter { it.name.endsWith("-$key.md") }
        .count { GuestFiles.delete(workspaceRoot, "$folder/${it.name}") }
}
