package com.yugahashimoto.andcode.runtime.local

/**
 * The tools of the built-in `and-code-sessions` MCP server
 * (assets/scripts/andcode-sessions-mcp.py), through which an agent reaches the user's other chats.
 * The app side, and the approvals behind them, is `feature.agentchat.AgentChatService`.
 */
object AgentChatTools {
    const val LIST = "sessions_list"
    const val READ = "session_read"
    const val SEND = "session_send"
    const val WAIT = "session_wait"
    const val CREATE = "session_create"
    const val ASK = "session_ask"

    val ALL: List<String> = listOf(LIST, READ, SEND, WAIT, CREATE, ASK)

    /** The four that change nothing: list, read, wait, and a question asked beside a chat. */
    val READ_ONLY: List<String> = listOf(LIST, READ, WAIT, ASK)

    /** Each as Claude Code names it, for `--allowedTools`. */
    val CLAUDE_TOOL_NAMES: List<String> = ALL.map { "mcp__${LocalRuntimeInstaller.SESSIONS_MCP_NAME}__$it" }

    /** The read-only ones as Claude Code names them: what Plan mode is handed, since it only plans. */
    val CLAUDE_READ_ONLY_TOOL_NAMES: List<String> = READ_ONLY.map { "mcp__${LocalRuntimeInstaller.SESSIONS_MCP_NAME}__$it" }
}
