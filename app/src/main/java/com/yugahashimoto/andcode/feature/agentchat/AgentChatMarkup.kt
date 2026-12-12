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
 * Starts the first line of every message the app delivers to a chat. The next send out of that
 * chat reads its hop from it, so a conversation between agents is counted, not guessed.
 */
internal const val AGENT_MESSAGE_MARK = "[agent-message hop="

internal fun agentMessageMark(hop: Int): String = "$AGENT_MESSAGE_MARK$hop/$MAX_HOPS]"

/** The message a chat receives: the mark, a note naming the sender, a blank line, then the agent's words. */
internal fun agentMessage(
    hop: Int,
    note: String,
    text: String,
): String = "${agentMessageMark(hop)}\n$note\n\n${text.trim()}"

/** The hop of a message the app delivered, or null for text that did not come from another agent. */
internal fun agentMessageHop(text: String): Int? {
    if (!text.startsWith(AGENT_MESSAGE_MARK)) return null
    val hop = text.substring(AGENT_MESSAGE_MARK.length).substringBefore('/').toIntOrNull() ?: return null
    return hop.takeIf { it > 0 }
}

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
