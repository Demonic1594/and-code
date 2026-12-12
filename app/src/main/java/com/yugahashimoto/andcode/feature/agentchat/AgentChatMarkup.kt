package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import org.json.JSONArray
import org.json.JSONObject

/** The most an agent may say in one message, the same limit the guest script holds it to. */
internal const val MAX_MESSAGE_CHARS = 8_000

/**
 * How many times a message may pass from agent to agent before the app refuses the next one.
 * Two agents that keep answering each other stop here; the user can always continue by hand.
 */
internal const val MAX_HOPS = 3

/**
 * Starts the first line of every message the app delivers to a chat, with the hop it is on and,
 * as far as the app knows it, the chat and the agent it came from. The next send into or out of
 * either chat reads them from it, so a conversation between agents is counted, not guessed.
 */
internal const val AGENT_MESSAGE_MARK = "[agent-message hop="

/** A chat id, or an agent's word for itself, as the mark may carry it: short, and nothing that would cut a field short. */
internal fun markableId(value: String?): String? =
    value?.takeIf { it.isNotEmpty() && it.length <= 200 && it.none { ch -> ch == ']' || ch == '=' || ch.isWhitespace() } }

/** `[agent-message hop=2/3 from=<chat> by=<agent>]`, the last two fields only when they are known. */
internal fun agentMessageMark(
    hop: Int,
    from: String?,
    by: String?,
): String = "$AGENT_MESSAGE_MARK${markText("hop", "$hop/$MAX_HOPS", "from", from, "by", by)}]"

/** The message a chat receives: the mark, a note naming the sender, a blank line, then the agent's words. */
internal fun agentMessage(
    hop: Int,
    note: String,
    text: String,
    from: String? = null,
    by: String? = null,
): String = "${agentMessageMark(hop, from, by)}\n$note\n\n${text.trim()}"

/** The hop of a message the app delivered, or null for text that did not come from another agent. */
internal fun agentMessageHop(text: String): Int? = markFields(text)?.get("hop")?.substringBefore('/')?.toIntOrNull()?.takeIf { it > 0 }

/** The chat a delivered message says it came from, or null when it names none. */
internal fun agentMessageSender(text: String): String? = markFields(text)?.get("from")

/** The agent a delivered message says it came from, as that agent's own word for itself; null when it names none. */
internal fun agentMessageCaller(text: String): String? = markFields(text)?.get("by")

/** The mark line's `key=value` fields; null for a first line that is not a delivered message's mark. */
private fun markFields(text: String): Map<String, String>? {
    val line = text.substringBefore('\n')
    if (!line.startsWith(AGENT_MESSAGE_MARK) || !line.endsWith("]")) return null
    return line
        .removePrefix("[agent-message ")
        .removeSuffix("]")
        .split(' ')
        .mapNotNull { field ->
            field.substringBefore('=').takeIf(String::isNotEmpty)?.let { it to field.substringAfter('=') }
        }.toMap()
}

/** The fields of a mark, in the order given as name-value pairs, leaving out those with nothing to say. */
private fun markText(vararg fields: String?): String =
    fields
        .toList()
        .chunked(2)
        .filter { (_, value) -> markableId(value) != null }
        .joinToString(" ") { (name, value) -> "$name=${markableId(value)}" }

/** The last [limit] things said in a chat, oldest first, within [maxTotalChars] (the oldest go first). */
internal fun transcriptJson(
    messages: List<OpenCodeMessage>,
    limit: Int,
    maxMessageChars: Int = 4_000,
    maxTotalChars: Int = 24_000,
): JSONObject {
    val spoken = messages.filter { (it.info.role == "user" || it.info.role == "assistant") && it.text.isNotBlank() }
    val picked = mutableListOf<OpenCodeMessage>()
    var used = 0
    for (message in spoken.asReversed()) {
        val length = message.text.length.coerceAtMost(maxMessageChars)
        // The newest is always kept, whatever its size; each one before it only while it fits.
        val fits = picked.size < limit && (picked.isEmpty() || used + length <= maxTotalChars)
        if (!fits) break
        used += length
        picked += message
    }
    val items = JSONArray()
    picked.asReversed().forEach { message ->
        val error = message.info.error
        items.put(
            JSONObject()
                .put("role", message.info.role)
                .put("text", message.text.cutAt(maxMessageChars))
                .put("createdAt", message.info.time.created)
                .put("completed", message.info.time.completed != null)
                .put("error", error?.message ?: error?.name ?: JSONObject.NULL),
        )
    }
    return JSONObject()
        .put("messages", items)
        .put("returned", picked.size)
        .put("total", spoken.size)
        .put("olderLeft", spoken.size - picked.size)
}

/** The newest thing the agent said in a chat, as [transcriptJson] shapes one message; null when it never did. */
internal fun latestReplyJson(
    messages: List<OpenCodeMessage>,
    maxMessageChars: Int = 4_000,
): JSONObject? {
    val reply = messages.lastOrNull { it.info.role == "assistant" && it.text.isNotBlank() } ?: return null
    val error = reply.info.error
    return JSONObject()
        .put("role", "assistant")
        .put("text", reply.text.cutAt(maxMessageChars))
        .put("createdAt", reply.info.time.created)
        .put("completed", reply.info.time.completed != null)
        .put("error", error?.message ?: error?.name ?: JSONObject.NULL)
}

internal fun String.cutAt(maxChars: Int): String = if (length <= maxChars) this else take(maxChars) + "…"
