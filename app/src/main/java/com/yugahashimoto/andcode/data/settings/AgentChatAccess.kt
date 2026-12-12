package com.yugahashimoto.andcode.data.settings

/**
 * One thing an agent may do with a chat without asking the user first. Kept apart because reading
 * a chat and starting a turn in it are different favours: "Always allow" on an approval to read
 * grants [READ] alone, and says so.
 */
enum class AgentChatGrant(
    val encoded: String,
) {
    READ("read"),
    SEND("send"),
    BLOCK("block"),
}

/** How agents may reach one chat: ask each time (the default), without asking, or not at all. */
enum class AgentChatAccess {
    ASK,
    ALLOW,
    BLOCK,
}

/**
 * What agents may do with one chat without asking. [blocked] wins over the other two, and a chat
 * with nothing stored asks ([ASKING]).
 */
data class AgentChatGrants(
    val blocked: Boolean = false,
    val read: Boolean = false,
    val send: Boolean = false,
) {
    /** The one state a chat is in for the user; a chat allowed to be read but not messaged still asks. */
    val access: AgentChatAccess
        get() =
            when {
                blocked -> AgentChatAccess.BLOCK
                read && send -> AgentChatAccess.ALLOW
                else -> AgentChatAccess.ASK
            }

    fun allows(grant: AgentChatGrant): Boolean =
        !blocked &&
            when (grant) {
                AgentChatGrant.READ -> read
                AgentChatGrant.SEND -> send
                AgentChatGrant.BLOCK -> false
            }

    fun encode(): Set<AgentChatGrant> =
        buildSet {
            if (blocked) add(AgentChatGrant.BLOCK)
            if (read) add(AgentChatGrant.READ)
            if (send) add(AgentChatGrant.SEND)
        }

    companion object {
        val ASKING = AgentChatGrants()

        fun of(grants: Set<AgentChatGrant>): AgentChatGrants =
            AgentChatGrants(
                blocked = AgentChatGrant.BLOCK in grants,
                read = AgentChatGrant.READ in grants,
                send = AgentChatGrant.SEND in grants,
            )

        fun of(access: AgentChatAccess): AgentChatGrants =
            when (access) {
                AgentChatAccess.ASK -> ASKING
                AgentChatAccess.ALLOW -> AgentChatGrants(read = true, send = true)
                AgentChatAccess.BLOCK -> AgentChatGrants(blocked = true)
            }
    }
}

/** The stored form of every chat's grants: one `runtimeId/sessionId:grant` entry each. */
object AgentChatGrantCodec {
    /** A chat's key: its runtime and its id, which only mean something together. */
    fun chatKey(
        runtimeId: String,
        sessionId: String,
    ): String = "$runtimeId/$sessionId"

    fun encode(grants: Map<String, Set<AgentChatGrant>>): Set<String> =
        grants.flatMap { (key, set) -> set.map { grant -> "$key:${grant.encoded}" } }.toSet()

    /** The stored entries back to grants per chat. An entry that is not one of ours is left out. */
    fun decode(entries: Set<String>): Map<String, Set<AgentChatGrant>> {
        val grants = mutableMapOf<String, MutableSet<AgentChatGrant>>()
        entries.mapNotNull(::entryOf).forEach { (key, grant) -> grants.getOrPut(key) { mutableSetOf() } += grant }
        return grants
    }

    /** The chat and the grant an entry names, or null for one that is not ours. */
    private fun entryOf(entry: String): Pair<String, AgentChatGrant>? {
        val separator = entry.lastIndexOf(':')
        if (separator <= 0) return null
        val grant = AgentChatGrant.entries.firstOrNull { it.encoded == entry.substring(separator + 1) } ?: return null
        return entry.substring(0, separator) to grant
    }
}
