package com.yugahashimoto.andcode.feature.watch

/**
 * Finds the chat that is setting up a watch among the chats that are working right now: a watch
 * is created in the middle of the agent's turn, so its chat is busy at that moment.
 *
 * Claude Code's tools know their chat (it is in their environment), and that claim is taken when
 * it names a working chat. The other agents share one tools server between chats, so without a
 * claim the one working chat is taken, and with several none is: a follow-up sent to the wrong
 * chat would be worse than none.
 */
class ActiveSessionResolver(
    private val activeSessionIds: () -> Set<String>,
    private val runtimeId: () -> String?,
) : WatchSessionResolver {
    override fun resolve(claimedSessionId: String?): SessionResolution {
        val active = activeSessionIds()
        val claimed = claimedSessionId?.trim()?.takeIf(String::isNotEmpty)
        return when {
            claimed != null && claimed in active -> SessionResolution(WatchSession(claimed, runtimeId()))
            active.size == 1 -> SessionResolution(WatchSession(active.single(), runtimeId()))
            active.isEmpty() ->
                SessionResolution(null, "AndCode sees no chat working right now, so it will not send a chat a message when the watch ends")
            else ->
                SessionResolution(
                    null,
                    "Several chats are working, so AndCode cannot tell which one set up this watch and will not send a chat a message; " +
                        "use watch_wait or watch_list instead",
                )
        }
    }
}
