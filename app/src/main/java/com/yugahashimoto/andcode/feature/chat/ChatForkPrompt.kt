package com.yugahashimoto.andcode.feature.chat

import android.content.Context
import com.yugahashimoto.andcode.R

private const val MAX_FORK_CONTEXT_CHARS = 4_000
private const val CODE_FENCE = "```"

/** How far the cut may move forward to start on a whole line before it gives up and cuts mid-line. */
private const val MAX_LINE_SNAP_CHARS = 200

/** Stands in for the title while [ForkPromptLabels.forkedTitle] is split around it. */
private const val TITLE_MARK = "\u0000"

/**
 * The fork's wording a person reads: the new chat's title, and the draft put in its composer for them
 * to edit and send. Built from the string resources like [IssuePromptLabels]; [English] is for tests
 * and callers without a [Context]. The `<forked_context>` tags stay English: only the agent reads them.
 */
data class ForkPromptLabels(
    /** The draft's first line, saying the chat continues a forked one. */
    val intro: String,
    val user: String,
    val assistant: String,
    /** The draft's last line, after which the person types what they want next. */
    val nextRequest: String,
    /** The new chat's title made from the forked chat's [title]. */
    val forkedTitle: (title: String) -> String,
) {
    companion object {
        val English =
            ForkPromptLabels(
                intro = "Continuing from a forked conversation.",
                user = "User",
                assistant = "Assistant",
                nextRequest = "Next request:",
                forkedTitle = { "$it (Fork)" },
            )
    }
}

/** The fork's wording from the string resources, in the language [context] shows. */
internal fun forkPromptLabels(context: Context): ForkPromptLabels {
    val res = context.resources
    return ForkPromptLabels(
        intro = res.getString(R.string.chat_fork_prompt_intro),
        user = res.getString(R.string.chat_fork_prompt_user),
        assistant = res.getString(R.string.chat_fork_prompt_assistant),
        nextRequest = res.getString(R.string.chat_fork_prompt_next_request),
        forkedTitle = { res.getString(R.string.chat_forked_title, it) },
    )
}

/** The forked chat's title, or null without one; a title that already reads as a fork is kept as it is. */
internal fun formatForkedTitle(
    title: String,
    labels: ForkPromptLabels = ForkPromptLabels.English,
): String? {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return null
    val parts = labels.forkedTitle(TITLE_MARK).split(TITLE_MARK, limit = 2)
    val prefix = parts[0]
    val suffix = parts.getOrElse(1) { "" }
    val alreadyForked =
        trimmed.length > prefix.length + suffix.length &&
            trimmed.startsWith(prefix) &&
            trimmed.endsWith(suffix)
    return if (alreadyForked) trimmed else labels.forkedTitle(trimmed)
}

/**
 * Builds a concise context-carryover prompt from [messages] up to and including [targetMessageId]
 * for runtimes without a server-side fork endpoint (Claude Code, Codex, Antigravity).
 *
 * Drops oldest whole messages first to stay within [MAX_FORK_CONTEXT_CHARS]; if the newest message
 * alone exceeds the budget, snaps the cut to a safe UTF-16 / line boundary and balances any
 * unmatched Markdown code fence so the user's follow-up prompt is not swallowed as code.
 */
internal fun buildForkContextPrompt(
    messages: List<ChatMessage>,
    targetMessageId: String?,
    labels: ForkPromptLabels = ForkPromptLabels.English,
): String {
    if (messages.isEmpty()) return ""
    val cutoff =
        if (targetMessageId != null) {
            messages.indexOfFirst { it.id == targetMessageId }
        } else {
            messages.lastIndex
        }
    if (cutoff < 0) return ""

    val entries =
        messages.subList(0, cutoff + 1).mapNotNull { msg ->
            val body = msg.text.trim()
            if (body.isEmpty()) {
                null
            } else {
                val role = if (msg.isUser) labels.user else labels.assistant
                "$role: $body"
            }
        }
    if (entries.isEmpty()) return ""

    val body = trimEntriesToBudget(entries, MAX_FORK_CONTEXT_CHARS)
    return "${labels.intro}\n<forked_context>\n$body\n</forked_context>\n\n${labels.nextRequest}\n"
}

private fun trimEntriesToBudget(
    entries: List<String>,
    maxChars: Int,
): String {
    val full = entries.joinToString("\n\n")
    if (full.length <= maxChars) return full

    val kept = ArrayDeque<String>()
    var length = 0
    for (entry in entries.asReversed()) {
        val separator = if (kept.isEmpty()) 0 else 2
        if (length + separator + entry.length <= maxChars) {
            kept.addFirst(entry)
            length += separator + entry.length
        } else {
            break
        }
    }
    if (kept.isNotEmpty()) {
        return "...\n\n" + kept.joinToString("\n\n")
    }

    val tail = safeTakeLast(entries.last(), maxChars)
    val balanced = balanceCodeFences(tail)
    return "...\n$balanced"
}

private fun safeTakeLast(
    text: String,
    maxChars: Int,
): String {
    if (text.length <= maxChars) return text
    var start = text.length - maxChars
    if (start < text.length && Character.isLowSurrogate(text[start])) {
        start++
    }
    val newlineIndex = text.indexOf('\n', start)
    val snapped =
        if (newlineIndex in start until text.length - 1 && newlineIndex - start <= MAX_LINE_SNAP_CHARS) {
            newlineIndex + 1
        } else {
            start
        }
    return text.substring(snapped)
}

private fun balanceCodeFences(text: String): String {
    val fenceCount = Regex("(?m)^\\s*$CODE_FENCE").findAll(text).count()
    return if (fenceCount % 2 != 0) "$CODE_FENCE\n$text" else text
}
