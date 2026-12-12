package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

private const val UNREAD_HINT = "the chat's messages did not arrive in time; try again"

/**
 * The chats an agent may reach, and what it takes to reach one: which runtimes are on this
 * device, what the user allows for each chat, whether it can take a message now, and how to get
 * through to its agent.
 */
internal class AgentChats(
    private val registry: RuntimeRegistry,
    private val catalog: AgentChatCatalog,
    private val access: AgentChatAccessStore,
    private val activity: AgentChatActivity,
    private val agentText: AgentChatAgentText,
    private val now: () -> Long,
) {
    private val lock = Any()

    /**
     * When each chat last had a message delivered: the rate limit reads it, and such a message's
     * reply may come back out.
     */
    private val deliveredAt = mutableMapOf<String, MutableList<Long>>()

    fun localTargets(): List<RuntimeTarget> = registry.targets.value.filter { it.type == RuntimeType.LOCAL }

    /** A local agent by its target id, or by the short id its agent goes by (`claude-code`). */
    fun target(runtimeId: String): RuntimeTarget =
        localTargets().firstOrNull { it.id == runtimeId || it.agent?.id == runtimeId }
            ?: throw AgentChatRefused("unknown runtimeId \"$runtimeId\" for this device; sessions_list reports the ones there are")

    fun chat(
        target: RuntimeTarget,
        sessionId: String,
    ): RuntimeSessionRef {
        val ref = catalog.sessions().firstOrNull { it.runtimeId == target.id && it.session.id == sessionId }
        if (ref != null && ref.session.parentId != null) {
            throw AgentChatRefused("that chat belongs to a subagent; only its parent reaches it")
        }
        return ref ?: unknownChat(target, sessionId)
    }

    private fun unknownChat(
        target: RuntimeTarget,
        sessionId: String,
    ): Nothing {
        // It may only be newer than the list; the next call finds it.
        catalog.refresh()
        throw AgentChatRefused("chat not found: \"$sessionId\" on ${target.id}. Call sessions_list for the chats there are.")
    }

    /** Whether a turn is running in the chat as the app knows it; see [isBusy] for what the runtime adds. */
    fun isRunning(sessionId: String): Boolean = activity.isRunning(sessionId)

    fun refuseBlocked(ref: RuntimeSessionRef) {
        if (access.grants(ref.runtimeId, ref.session.id).blocked) {
            throw AgentChatRefused("the user blocked agents from reaching the chat \"${chatTitle(ref)}\"")
        }
    }

    /** A chat mid-turn cannot take a message: nothing is queued, so the caller is told to wait. */
    suspend fun ensureIdle(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ) {
        if (!isBusy(target, ref)) return
        throw AgentChatRefused(
            "busy: \"${chatTitle(ref)}\" is running a turn, so nothing was sent. Wait for it with session_wait" +
                " (runtimeId \"${ref.runtimeId}\", sessionId \"${ref.session.id}\"), then send again.",
        )
    }

    /** Running as the app knows it, or as the runtime itself reports; the three CLI agents cannot say. */
    suspend fun isBusy(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ): Boolean {
        if (activity.isRunning(ref.session.id)) return true
        val reported =
            try {
                withTimeoutOrNull(AgentChatLimits.BUSY_READ_TIMEOUT_MILLIS) { target.busySessionIds() }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
        return reported?.contains(ref.session.id) == true
    }

    /**
     * The hop a message from [sender] is on: one past the last one its chat received. A chat whose
     * latest message from the user came from an agent is answering it, so two agents that keep
     * answering each other stop at [MAX_HOPS].
     */
    suspend fun nextHop(sender: AgentChatSender): Int {
        val from = sender.ref ?: return AgentChatLimits.FIRST_HOP
        val target = registry.target(from.runtimeId) ?: return AgentChatLimits.FIRST_HOP
        val newestUser =
            try {
                withTimeoutOrNull(AgentChatLimits.HOP_LOOKUP_MILLIS) { target.listMessages(from.session.id) }
                    ?.lastOrNull { it.info.role == "user" }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
        val hop = (newestUser?.let { agentMessageHop(it.text) } ?: 0) + 1
        if (hop > MAX_HOPS) {
            throw AgentChatRefused(
                "this exchange between agents has reached its limit of $MAX_HOPS hops, so nothing was sent." +
                    " Summarize for the user in your reply and let them carry it on.",
            )
        }
        return hop
    }

    /** Refuses a chat that has had its fill of messages from agents in a short while. */
    fun admit(ref: RuntimeSessionRef) {
        val time = now()
        synchronized(lock) {
            val recent = deliveredAt[ref.session.id].orEmpty().filter { time - it < AgentChatLimits.RATE_LIMIT_WINDOW_MILLIS }
            if (recent.size >= AgentChatLimits.RATE_LIMIT_COUNT) {
                throw AgentChatRefused(
                    "the chat already got ${AgentChatLimits.RATE_LIMIT_COUNT} messages from agents in the last" +
                        " ${AgentChatLimits.RATE_LIMIT_WINDOW_MILLIS / 60_000} minutes, so nothing was sent." +
                        " Wait, or ask the user in your reply.",
                )
            }
        }
    }

    fun noteDelivered(sessionId: String) {
        synchronized(lock) { deliveredAt.getOrPut(sessionId) { mutableListOf() } += now() }
    }

    /** A chat an agent messaged lately may answer it: the user approved that message going there. */
    fun recentlyDelivered(sessionId: String): Boolean {
        val time = now()
        return synchronized(lock) { deliveredAt[sessionId].orEmpty().any { time - it < AgentChatLimits.DELIVERY_MEMORY_MILLIS } }
    }

    /** Brings a local agent to the point it can take a chat, or says why it cannot. */
    suspend fun connect(target: RuntimeTarget) {
        val result =
            attempted("${target.displayName} could not be reached") {
                withTimeoutOrNull(AgentChatLimits.CONNECT_TIMEOUT_MILLIS) { target.connect() }
            }
        val failure = result?.exceptionOrNull()
        if (result == null || failure != null) {
            throw AgentChatRefused(
                "${target.displayName} is not ready: ${failure?.let(::described) ?: "it did not answer in time"}." +
                    " The user may need to start or install it in AndCode.",
            )
        }
    }

    suspend fun readMessages(
        target: RuntimeTarget,
        sessionId: String,
    ): List<OpenCodeMessage> = readMessagesOrNull(target, sessionId) ?: throw AgentChatRefused(UNREAD_HINT)

    /** The chat's messages, or null when they do not come: a caller that can go on without them does. */
    suspend fun readMessagesOrNull(
        target: RuntimeTarget,
        sessionId: String,
    ): List<OpenCodeMessage>? =
        try {
            withTimeoutOrNull(AgentChatLimits.READ_TIMEOUT_MILLIS) { target.listMessages(sessionId) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    /**
     * Where an approval shows: the chat the call came from, where the agent waits on it; else the
     * chat it is about, so the user reviews what would arrive there; else no chat, which leaves the
     * inbox and the notification.
     */
    fun anchorFor(
        sender: AgentChatSender,
        target: RuntimeSessionRef?,
        fallbackRuntimeId: String,
    ): AgentChatAnchor =
        sender.ref?.let { AgentChatAnchor(it.session.id, it.runtimeId, chatTitle(it)) }
            ?: target?.let { AgentChatAnchor(it.session.id, it.runtimeId, chatTitle(it)) }
            ?: AgentChatAnchor(AgentChatLimits.NO_CHAT, fallbackRuntimeId, null)

    fun chatTitle(ref: RuntimeSessionRef): String = ref.session.title.ifBlank { ref.session.slug.orEmpty() }.ifBlank { agentText.newChat }
}
