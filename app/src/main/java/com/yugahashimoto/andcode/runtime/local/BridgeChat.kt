package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject

/**
 * The chat a guest bridge request comes from: the `chat` field that the shared bridge module
 * (`assets/scripts/andcode_bridge.py`) adds to every request when it can tell. It takes it from the
 * tool call itself (OpenCode's `ai.opencode/sessionID` and Codex's `x-codex-turn-metadata` in
 * `_meta`), else from [SESSION_ENV], which Claude Code sets on each chat's process.
 *
 * The guest writes the request, so the value is only a claim: [among] accepts it only for a chat
 * that is running, and never guesses one when the claim is missing or unknown, because a server
 * process can be shared by several chats and a guess could act on the wrong one.
 *
 * Antigravity passes nothing along, so a server registered for it that needs the chat carries
 * [AGENT_ENV] instead, which names the agent it serves.
 */
object BridgeChat {
    const val KEY = "chat"

    /** Set on each chat's agent process; keep in step with `SESSION_ENV` in andcode_bridge.py. */
    const val SESSION_ENV = "ANDCODE_ANDROID_SESSION_ID"

    /** Set on the built-in servers that need the chat when they are registered for Antigravity; keep in step with `AGENT_ENV` there. */
    const val AGENT_ENV = "ANDCODE_AGENT"

    /** Keep in step with `MAX_CHAT_LENGTH` in andcode_bridge.py. */
    const val MAX_LENGTH = 200

    /** The chat [request] names, or null when it names none or the value is not a plausible id. */
    fun of(request: JSONObject): String? {
        if (!request.has(KEY) || request.isNull(KEY)) return null
        val value = request.opt(KEY) as? String ?: return null
        return value.trim().takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH && it.none { char -> char < ' ' } }
    }

    /** The chat [request] names when it is one of [running], else null. */
    fun among(
        request: JSONObject,
        running: Collection<String>,
    ): String? = of(request)?.takeIf { it in running }
}
