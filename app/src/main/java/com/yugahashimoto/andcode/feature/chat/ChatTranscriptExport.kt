package com.yugahashimoto.andcode.feature.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.yugahashimoto.andcode.R
import java.io.File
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
)

/**
 * The longest input or result of one tool call kept in a transcript. A build log or a file read can
 * run to megabytes; the head of it is what a reader, or an agent given the chat, needs.
 */
internal const val MAX_TRANSCRIPT_TOOL_CHARS = 12_000

/**
 * Renders a chat as Markdown, the whole record of it: one heading per turn with its time, model and
 * agent, the text as-is, and each tool call with its name, status, input and result. Reasoning and
 * results sit in `<details>` blocks, so the transcript reads as a conversation where Markdown is
 * rendered and still holds everything for an agent that is given it to read.
 */
internal fun chatTranscriptMarkdown(
    title: String,
    messages: List<ChatMessage>,
    labels: TranscriptLabels,
    exportedAt: Date = Date(),
): String =
    buildString {
        append("# ").append(title.ifBlank { "AndCode chat" }).append("\n\n")
        append("_").append(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(exportedAt)).append("_")
        summaryLine(messages)?.let { append(" · ").append(it) }
        append("\n")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        messages.forEach { message ->
            append("\n## ").append(if (message.isUser) labels.user else labels.assistant)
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
private fun summaryLine(messages: List<ChatMessage>): String? {
    if (messages.isEmpty()) return null
    val tools = messages.sumOf { message -> message.parts.count { it is ChatPart.Tool } }
    val tokens = messages.mapNotNull { it.tokens }
    val cost = messages.mapNotNull { it.costUsd }.sum()
    return buildList {
        add("${messages.size} messages")
        if (tools > 0) add("$tools tool calls")
        if (tokens.isNotEmpty()) add("${tokens.sumOf { it.input }} in / ${tokens.sumOf { it.output }} out tokens")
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
                append(part.text.trim()).append("\n\n</details>\n\n")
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
    append(" _(").append(part.status.name.lowercase(Locale.ROOT)).append(")_")
    part.subagent?.let { append(" · subagent") }
    append("\n\n")
    part.input?.takeIf { it.isNotBlank() }?.let { input ->
        append(labels.input).append(":\n\n").append(fenced(clipped(input, false))).append("\n\n")
    }
    part.filePaths.takeIf { it.isNotEmpty() }?.let { paths ->
        paths.forEach { append("- `").append(it).append("`\n") }
        append('\n')
    }
    part.output?.takeIf { it.isNotBlank() }?.let { output ->
        append("<details><summary>").append(labels.output).append("</summary>\n\n")
        append(fenced(clipped(output, part.outputTruncated))).append("\n\n</details>\n\n")
    }
    part.error?.takeIf { it.isNotBlank() }?.let {
        append("> **").append(labels.error).append(":** ").append(it.trim().lineSequence().first()).append("\n\n")
    }
}

/** [text] cut to [MAX_TRANSCRIPT_TOOL_CHARS], saying so when it or the runtime cut it. */
private fun clipped(
    text: String,
    alreadyCut: Boolean,
): String {
    val trimmed = text.trimEnd()
    return when {
        trimmed.length > MAX_TRANSCRIPT_TOOL_CHARS ->
            trimmed.take(MAX_TRANSCRIPT_TOOL_CHARS) + "\n… ${trimmed.length - MAX_TRANSCRIPT_TOOL_CHARS} more characters"
        alreadyCut -> "$trimmed\n… (cut by the runtime)"
        else -> trimmed
    }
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
    )
