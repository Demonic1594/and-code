package com.yugahashimoto.andcode.feature.watch

/**
 * Finds the chat that asked for a watch.
 *
 * [claimedSessionId] is what the agent's tools say their chat is, when they can tell: OpenCode and
 * Codex put it in each call, Claude Code in the environment of the process it starts. It is a
 * claim, so the app only takes it for a chat that is working right now, since a watch is created
 * in the middle of a turn. A subagent's session counts as the chat that started it.
 *
 * Antigravity passes nothing along: one process serves all its chats. Its watch tools are told
 * which agent they serve ([fromRuntime]), and when exactly one of that agent's chats is working,
 * that chat asked. That is no guess, since the request came from that agent.
 *
 * Anything else owns nothing. There used to be a guess, the one chat working at the time, and it
 * put a result into a chat that had not asked for it whenever the asking chat was not the one
 * counted as working; a watch whose chat cannot be told now has no owner, and the reply says so.
 */
class ActiveSessionResolver(
    private val activeSessionIds: () -> Set<String>,
    /** The runtime that runs a chat, or null when the app does not know the chat. */
    private val runtimeOf: (String) -> String?,
    /** The session that started a subagent's session, or null for a chat. */
    private val parentOf: (String) -> String? = { null },
) : WatchSessionResolver {
    override fun resolve(
        claimedSessionId: String?,
        fromRuntime: String?,
    ): SessionResolution {
        val working = activeSessionIds().map(::chatOf).distinct()
        val claimed = claimedSessionId?.trim()?.takeIf(String::isNotEmpty)?.let(::chatOf)
        val agent = fromRuntime?.trim()?.takeIf(String::isNotEmpty)
        return when {
            claimed != null && claimed in working -> SessionResolution(WatchSession(claimed, runtimeOf(claimed)))
            claimed != null -> notWorking(claimed)
            agent != null -> ofAgent(agent, working)
            working.isEmpty() ->
                SessionResolution(null, "AndCode sees no chat working right now, so it will not send a chat a message when the watch ends")
            else ->
                SessionResolution(
                    null,
                    "AndCode could not tell which chat set up this watch, so it will not send a chat a message when the watch ends; " +
                        "use watch_wait or watch_list instead",
                )
        }
    }

    /** The chat a session belongs to: itself, or the chat that started the subagent it belongs to. */
    private fun chatOf(sessionId: String): String = generateSequence(sessionId, parentOf).take(DEPTH).last()

    private fun notWorking(chat: String): SessionResolution =
        SessionResolution(
            null,
            "The chat this call names, $chat, is not working right now, so AndCode will not send it a message when the watch " +
                "ends; use watch_wait or watch_list instead",
        )

    /** The one chat of [agent] that is working asked; with none or several there is no telling. */
    private fun ofAgent(
        agent: String,
        working: List<String>,
    ): SessionResolution {
        val ofThisAgent = working.filter { runtimeOf(it) == agent }
        return when (ofThisAgent.size) {
            0 ->
                SessionResolution(
                    null,
                    "AndCode sees no chat of this agent working right now, so it will not send a chat a message when the watch ends",
                )
            1 -> SessionResolution(WatchSession(ofThisAgent.single(), agent))
            else ->
                SessionResolution(
                    null,
                    "Several chats of this agent are working, so AndCode cannot tell which one set up this watch and will not send a " +
                        "chat a message; use watch_wait or watch_list instead",
                )
        }
    }

    private companion object {
        /** Subagents of subagents do not go deeper than this, and a cycle ends here too. */
        const val DEPTH = 8
    }
}
