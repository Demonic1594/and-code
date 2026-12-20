package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

private const val UNREAD_HINT = "the chat's messages did not arrive in time; try again"

/** One message the app delivered into a chat: when, and the ticket its sender was given for the reply. */
private data class Delivery(
    val at: Long,
    val ticket: String,
)

/** The chat is running a turn and nothing was sent; see [AgentChats.ensureIdle]. */
internal class AgentChatBusy(
    message: String,
) : AgentChatRefused(message)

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
     * The messages the app delivered into each chat. The rate limit reads them, and each one's
     * ticket lets its sender fetch the reply without a separate allow to read the chat.
     */
    private val deliveries = mutableMapOf<String, MutableList<Delivery>>()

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

    /** A chat mid-turn cannot take a message: the caller is told to wait, or to hold it; see [AgentChatHolds]. */
    suspend fun ensureIdle(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ) {
        if (!isBusy(target, ref)) return
        throw AgentChatBusy(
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
     * The hop a message from [sender] into [ref]'s chat is on: one past the deepest the two chats
     * are already on. A chat whose latest message from the user came from another agent is
     * answering it, so agents that keep answering each other stop at the limit the user set
     * ([AgentChatAccessStore.maxHops]), whichever agent they are and whether or not the caller
     * names its own chat.
     */
    suspend fun nextHop(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        sender: AgentChatSender,
    ): Int {
        val fromSender = sender.ref?.let { hopOf(registry.target(it.runtimeId), it.session.id, askedBy = null) } ?: 0
        val fromTarget = hopOf(target, ref.session.id, askedBy = sender)
        val hop = maxOf(fromSender, fromTarget) + 1
        val maxHops = access.maxHops
        if (hop > maxHops) {
            throw AgentChatRefused(
                "this exchange between agents has passed its limit of $maxHops messages, so nothing was sent." +
                    " Summarize for the user in your reply and let them carry it on.",
            )
        }
        return hop
    }

    /**
     * The hop of the latest message the app delivered into [sessionId], so long as nothing the user
     * typed came after it (the user stepped in, and the exchange starts over) and it was not
     * delivered by [askedBy] itself, by its chat or by its own word for itself where its chat is
     * not known: the same sender asking again is a new question, not an answer going back and forth.
     */
    private suspend fun hopOf(
        target: RuntimeTarget?,
        sessionId: String,
        askedBy: AgentChatSender?,
    ): Int {
        if (target == null) return 0
        val newestUser =
            try {
                withTimeoutOrNull(AgentChatLimits.HOP_LOOKUP_MILLIS) { target.listMessages(sessionId) }
                    ?.lastOrNull { it.info.role == "user" }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }
        val text = newestUser?.text ?: return 0
        val sameChat = agentMessageSender(text)?.let { it == askedBy?.ref?.session?.id } == true
        val sameAgent = agentMessageCaller(text)?.let { it == askedBy?.caller } == true
        return if (sameChat || sameAgent) 0 else agentMessageHop(text) ?: 0
    }

    /** Refuses a chat that has had its fill of messages from agents in a short while; see [AgentChatLimits.rateLimitFor]. */
    fun admit(ref: RuntimeSessionRef) {
        val time = now()
        val limit = AgentChatLimits.rateLimitFor(access.maxHops)
        synchronized(lock) {
            val recent = deliveries[ref.session.id].orEmpty().filter { time - it.at < AgentChatLimits.RATE_LIMIT_WINDOW_MILLIS }
            if (recent.size >= limit) {
                throw AgentChatRefused(
                    "the chat already got $limit messages from agents in the last" +
                        " ${AgentChatLimits.RATE_LIMIT_WINDOW_MILLIS / 60_000} minutes, so nothing was sent." +
                        " Wait, or ask the user in your reply.",
                )
            }
        }
    }

    /**
     * Records a message delivered into [sessionId], and gives the ticket its sender fetches the
     * reply with. A message that was held keeps the [ticket] its sender already has.
     */
    fun noteDelivered(
        sessionId: String,
        ticket: String = UUID.randomUUID().toString(),
    ): String {
        synchronized(lock) { deliveries[sessionId] = live(sessionId).toMutableList().also { it += Delivery(now(), ticket) } }
        return ticket
    }

    /**
     * Whether [ticket] was given for a message delivered into [sessionId] lately and not yet used.
     * That reply is the caller's own, sent for after the user approved the message, so it goes
     * back without a separate allow to read the chat.
     */
    fun holdsTicket(
        sessionId: String,
        ticket: String,
    ): Boolean = ticket.isNotEmpty() && synchronized(lock) { live(sessionId).any { it.ticket == ticket } }

    /** Spends [ticket]: it fetched the reply to its message once, and later replies are not its sender's to read. */
    fun useTicket(
        sessionId: String,
        ticket: String,
    ) {
        synchronized(lock) {
            deliveries[sessionId]?.let { list ->
                val spent = list.indexOfFirst { it.ticket == ticket }
                if (spent >= 0) list[spent] = list[spent].copy(ticket = "")
            }
        }
    }

    /** The deliveries into [sessionId] that still count; the rest are dropped, so the map does not grow for good. */
    private fun live(sessionId: String): List<Delivery> {
        val time = now()
        val kept = deliveries[sessionId].orEmpty().filter { time - it.at < AgentChatLimits.DELIVERY_MEMORY_MILLIS }
        if (kept.size != deliveries[sessionId]?.orEmpty()?.size) deliveries[sessionId] = kept.toMutableList()
        return kept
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
