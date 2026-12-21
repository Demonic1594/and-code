package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A message the agent sends the user in the middle of its turn, through the built-in
 * `and-code-chat` server's one tool (assets/scripts/andcode-chat-mcp.py).
 *
 * Without it an agent reaches the user only by ending its turn. The server just acknowledges the
 * call: every runtime already streams its tool calls to the app, tagged with the chat they belong
 * to, so the app reads the message from that call. The chat shows it as the agent's own text where
 * it was sent, and [com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository] reports it
 * so it can be posted as a notification while AndCode is in the background.
 */
object AgentMessages {
    /** The tool's own name, which Codex reports as is. */
    const val TOOL_NAME = "andcode_message_user"

    /** How Claude Code names the tool, for `--allowedTools`: `mcp__<server>__<tool>`. */
    const val CLAUDE_TOOL_NAME = "mcp__${LocalRuntimeInstaller.CHAT_MCP_NAME}__$TOOL_NAME"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * True when [toolName] is this tool as any runtime names it: `andcode_message_user` (Codex,
     * Antigravity), `and-code-chat_andcode_message_user` (OpenCode) or
     * `mcp__and-code-chat__andcode_message_user` (Claude Code).
     */
    fun isMessageTool(toolName: String?): Boolean {
        val normalized = toolName?.lowercase()?.replace(NON_WORD, "_") ?: return false
        return normalized == TOOL_NAME || normalized.endsWith("_$TOOL_NAME")
    }

    /**
     * The message a call of this tool carries, trimmed, or null when [toolName] is another tool or
     * the call has no message yet (OpenCode's first, still-pending update has no input). [input] is
     * the call's arguments as the runtime reported them: an object, or that object as JSON text.
     */
    fun messageText(
        toolName: String?,
        input: JsonElement?,
    ): String? {
        if (!isMessageTool(toolName)) return null
        val arguments =
            when (input) {
                is JsonObject -> input
                is JsonPrimitive -> input.contentOrNull?.let(::parseObject)
                else -> null
            } ?: return null
        return (arguments["message"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
    }

    /**
     * A call a tool part made in its turn, as OpenCode's Code Mode reports it (see [nestedCalls]).
     * [at] is where it stands among the calls the part made, which it keeps while the part's updates go on.
     */
    data class NestedCall(
        val tool: String?,
        val input: JsonElement?,
        val failed: Boolean,
        val at: Int,
    )

    /**
     * The calls a tool part made in its turn. With Code Mode OpenCode's model calls few tools of its
     * own: it writes `tools["and-code-chat"].andcode_message_user({ message })` inside the `execute`
     * tool, whose part keeps each call it made under `state.metadata.toolCalls`, as `{tool, status,
     * input}` with the input an object or JSON text; one that failed is told apart (see [failed]).
     * Empty for a part that wraps no call.
     */
    fun nestedCalls(state: Map<String, JsonElement>): List<NestedCall> {
        val calls = (state["metadata"] as? JsonObject)?.get("toolCalls") as? JsonArray ?: return emptyList()
        return calls.mapIndexedNotNull { at, element ->
            val call = element as? JsonObject ?: return@mapIndexedNotNull null
            NestedCall(
                tool = (call["tool"] as? JsonPrimitive)?.contentOrNull,
                input = call["input"],
                failed = failed((call["status"] as? JsonPrimitive)?.contentOrNull),
                at = at,
            )
        }
    }

    /**
     * Whether a call with the status OpenCode gave it reached nobody: it errored, or the turn was stopped before it
     * ran. Any other status (`pending`, `running`, `completed`) may have carried its message already.
     */
    fun failed(status: String?): Boolean = status == "error" || status == "interrupted"

    private fun parseObject(text: String): JsonObject? = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject

    private val NON_WORD = Regex("[^a-z0-9]+")
}
