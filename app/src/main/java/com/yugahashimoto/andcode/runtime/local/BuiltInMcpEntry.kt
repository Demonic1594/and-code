package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import org.json.JSONArray
import org.json.JSONObject

/**
 * The built-in servers that read [BridgeChat.AGENT_ENV], and so are told which agent they serve
 * when they are registered for Antigravity; every other server is registered exactly as before.
 */
private val TOLD_THEIR_AGENT = setOf(LocalRuntimeInstaller.WATCH_MCP_NAME)

/** The key of the program an entry starts, which every agent's shape has in common. */
private const val COMMAND = "command"

/**
 * What the installer writes for one built-in server into one agent's list, in the shape that agent
 * keeps: an entry of the `mcp` object in OpenCode's `opencode.json`, a `stdio` server in Claude
 * Code's `.claude.json`, a server in Antigravity's `mcp_config.json`. Codex gets the same servers
 * as command-line overrides instead (`CodexMcp.BUILT_IN_OVERRIDES`).
 *
 * Every built-in server is registered through [LocalRuntimeInstaller.LAZY_MCP_BIN], which answers
 * `initialize` and `tools/list` from a cache and starts the Python server only when a tool is first
 * called, so the servers an agent never uses in a chat cost a small shell each instead of a Python
 * interpreter.
 */
internal fun builtInMcpEntry(
    agent: String,
    name: String,
    bin: String,
    timeoutMillis: Int,
): JSONObject =
    when (agent) {
        "claude" ->
            JSONObject()
                .put("type", "stdio")
                .put(COMMAND, LocalRuntimeInstaller.LAZY_MCP_BIN)
                .put("args", JSONArray(listOf(bin)))
        "antigravity" -> {
            val entry = JSONObject().put(COMMAND, LocalRuntimeInstaller.LAZY_MCP_BIN).put("args", JSONArray(listOf(bin)))
            // One process serves all of Antigravity's chats and passes no chat along, so a server that
            // needs to know the chat is told which agent it serves instead, and the app takes the one
            // chat of that agent that is working to have asked. Only those servers get the block:
            // whether agy hands an entry's env to the server is unconfirmed, and if it does not, or
            // leaves such an entry out, no more should be missing than the servers that needed it.
            if (name in TOLD_THEIR_AGENT) {
                entry.put("env", JSONObject().put(BridgeChat.AGENT_ENV, LocalAgent.ANTIGRAVITY.targetId))
            }
            entry
        }
        else ->
            JSONObject()
                .put("type", "local")
                .put(COMMAND, JSONArray(listOf(LocalRuntimeInstaller.LAZY_MCP_BIN, bin)))
                .put("enabled", true)
                .put("timeout", timeoutMillis)
    }
