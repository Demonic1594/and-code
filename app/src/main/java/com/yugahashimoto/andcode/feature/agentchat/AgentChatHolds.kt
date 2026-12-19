package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private const val STATUS = "status"
private const val TICKET = "replyTicket"
private const val HELD = "held"
private const val RUNNING = "running"
private const val ASK_RUNNING_HINT =
    "The chat's agent is still thinking. Call session_wait again with the replyTicket; nothing else is needed."
private const val HELD_HINT =
    "The chat is working on a turn, so the message waits in AndCode and goes in when the chat is free," +
        " for up to 30 minutes. Call session_wait with the replyTicket: it waits for the message to be" +
        " sent and answered."
private const val STEERED_HINT =
    "The message joined the chat's running turn, so there is no turn of its own to wait for. Call session_wait with" +
        " the replyTicket: it returns when that turn ends, with the chat's latest reply."

/** What a call about a message that is not in the chat answers: how that message stands, and the ticket its sender keeps. */
private fun JSONObject.statused(
    status: String,
    ticket: String,
): JSONObject = put(STATUS, status).put(TICKET, ticket)

/** `session_send` for a message the app keeps for a busy chat; [note] says what else happened, where something did. */
internal fun heldResult(
    runs: AgentChatRuns,
    ref: RuntimeSessionRef,
    ticket: String,
    note: String? = null,
): JSONObject {
    val held = runs.resultOf(ref).statused(HELD, ticket).put("hint", HELD_HINT)
    if (note != null) held.put("note", note)
    return held
}

/** `session_wait` for a message that still waits for its chat. */
internal fun stillHeldResult(
    runs: AgentChatRuns,
    ref: RuntimeSessionRef,
    ticket: String,
): JSONObject = runs.resultOf(ref).statused(HELD, ticket).put("hint", HELD_HINT)

/** `session_wait` for an answer still coming to a question asked beside the chat: the ticket brings it. */
internal fun stillComingResult(
    runs: AgentChatRuns,
    ref: RuntimeSessionRef,
    ticket: String,
): JSONObject = runs.resultOf(ref).statused(RUNNING, ticket).put("hint", ASK_RUNNING_HINT)

/** `session_wait` for a message that was kept and then not sent; its sender is told why. */
internal fun droppedResult(
    runs: AgentChatRuns,
    ref: RuntimeSessionRef,
    ticket: String,
    why: String,
): JSONObject = runs.resultOf(ref).statused("dropped", ticket).put("error", why)

/**
 * Hands [text] to the turn running in [ref]'s chat, as the chat screen does for a message the
 * user steers in: the call the target makes of it, where it can take one. Nothing is started, so
 * nothing is watched and the chat was running already; the ticket lets the sender wait for that
 * turn to end and read what the agent last said. Null where the running turn cannot take it just
 * then, as in the moment it ends: nothing was sent, and the message is held like any other.
 */
internal suspend fun steerIntoRunningTurn(
    target: RuntimeTarget,
    ref: RuntimeSessionRef,
    text: String,
    chats: AgentChats,
    runs: AgentChatRuns,
): JSONObject? {
    val prompt =
        attempted("the chat's last settings could not be read, so nothing was sent") {
            followUpPrompt(target, ref.session.id, text)
        }
    val intoTurn = target.prepareSteer(ref.session.id, prompt) ?: return null
    attempted("the message could not be sent") { intoTurn() }
    return runs.resultOf(ref).statused("steered", chats.noteDelivered(ref.session.id)).put("hint", STEERED_HINT)
}

/** A message an agent sent to a chat that was busy, kept by the app until the chat is free. */
internal class HeldMessage(
    /** What its sender fetches the reply with, the same before and after the message went in. */
    val ticket: String,
    val target: RuntimeTarget,
    val ref: RuntimeSessionRef,
    val heldAt: Long,
    /** Sends the message into the chat. It refuses by itself what is no longer allowed; a busy chat is [AgentChatBusy]. */
    val send: suspend () -> JSONObject,
) {
    @Volatile
    private var whyDropped: String? = null

    /** Completed once the message left the hold, sent or dropped. */
    private val leftHold = CompletableDeferred<Unit>()

    /** Why it never went in, once it will not; null while it waits and after it went in. */
    val dropped: String?
        get() = whyDropped

    /** The message will not go in: why is kept for its sender, and what waits for it is let go. */
    fun drop(why: String) {
        whyDropped = why
        leftHold.complete(Unit)
    }

    /** The message went in: what waits for it is let go. */
    fun wentIn() = leftHold.complete(Unit)

    /** Waits, up to [timeoutMillis], for the message to leave the hold. False when it is still waiting. */
    suspend fun awaitRelease(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) { leftHold.await() } != null
}

/**
 * The messages agents sent to chats that were running a turn, each kept until its chat is free.
 *
 * The app keeps them and the guest keeps nothing, so nothing survives a restart: each sender is
 * alive and is told through its ticket. For each chat the oldest goes in first and one per turn,
 * so two agents cannot talk over each other in one chat; and each goes in only once the turn the
 * chat screen may start on the same signal, with what the user queued there, is over too.
 */
internal class AgentChatHolds(
    private val chats: AgentChats,
    private val runs: AgentChatRuns,
    private val scope: CoroutineScope,
    private val timing: AgentChatTiming,
) {
    private val lock = Any()

    /** Per chat, oldest first, the messages still waiting. */
    private val waiting = mutableMapOf<String, MutableList<HeldMessage>>()

    /** Per chat, the messages dropped whose sender has not been told yet; each is told once, then forgotten. */
    private val untold = mutableMapOf<String, MutableList<HeldMessage>>()

    /** The chats a watcher is working on at the moment. */
    private val watched = mutableSetOf<String>()

    /** Keeps [message] for its chat until that is free; refuses one more than [AgentChatLimits.HELD_PER_CHAT] waiting for it. */
    fun hold(message: HeldMessage) {
        val watch =
            synchronized(lock) {
                val queue = waiting.getOrPut(message.ref.session.id) { mutableListOf() }
                // Looked at again here, since more may have come in while the user was asked.
                if (queue.size >= AgentChatLimits.HELD_PER_CHAT) {
                    throw AgentChatRefused(
                        fullReason(chats.chatTitle(message.ref), queue.size),
                    )
                }
                queue += message
                watched.add(message.ref.session.id)
            }
        if (watch) watch(message.ref.session.id)
    }

    /**
     * The message [ticket] was given for: while it waits in [sessionId], and once it was dropped,
     * until its sender has been told ([told]). Null once it went in, or was never held: once it is
     * in, the chat's own record of deliveries knows its ticket.
     */
    fun find(
        sessionId: String,
        ticket: String,
    ): HeldMessage? =
        synchronized(lock) {
            pruneTold()
            waiting[sessionId]?.firstOrNull { it.ticket == ticket } ?: untold[sessionId]?.firstOrNull { it.ticket == ticket }
        }

    /** Its sender has been told that [message] was dropped; it is not spoken of again. */
    fun told(message: HeldMessage) {
        synchronized(lock) { untold[message.ref.session.id]?.remove(message) }
    }

    /** Whether a full [AgentChatLimits.HELD_PER_CHAT] messages already wait for [sessionId]. */
    fun isFull(sessionId: String): Boolean = synchronized(lock) { (waiting[sessionId]?.size ?: 0) >= AgentChatLimits.HELD_PER_CHAT }

    /** Why a further message for the chat titled [title] was not kept. */
    fun fullReason(
        title: String,
        waitingAlready: Int,
    ): String =
        "\"$title\" already has $waitingAlready messages from agents waiting for it, so this one was not kept." +
            " Wait for the chat with session_wait, then send again."

    /** Drops what was dropped and not asked about for as long as a message may wait: nothing here grows for good. */
    private fun pruneTold() {
        val time = timing.now()
        untold.entries.removeAll { (_, list) ->
            list.removeAll { time - it.heldAt > 2 * AgentChatLimits.HOLD_MAX_MILLIS }
            list.isEmpty()
        }
    }

    private fun watch(sessionId: String) {
        scope.launch {
            try {
                freeUp(sessionId)
            } finally {
                // A message that came in while the last one was leaving has a watcher of its own.
                val again =
                    synchronized(lock) {
                        watched -= sessionId
                        !waiting[sessionId].isNullOrEmpty()
                    }
                if (again) watch(sessionId)
            }
        }
    }

    /** Sends what waits for [sessionId], oldest first, each once the chat is free; returns when nothing waits. */
    private suspend fun freeUp(sessionId: String) {
        while (true) {
            val message = synchronized(lock) { waiting[sessionId]?.firstOrNull() } ?: return
            val busy = chats.isBusy(message.target, message.ref)
            if (busy) runs.awaitOthersTurn(message.target, message.ref)
            // The chat screen sends what the user queued on the signal that just came: theirs goes first.
            delay(timing.holdSettleMillis)
            val waited = timing.now() - message.heldAt
            val title = chats.chatTitle(message.ref)
            when {
                waited > AgentChatLimits.HOLD_MAX_MILLIS ->
                    drop(
                        message,
                        "The message waited ${waited / 60_000} minutes for \"$title\" to be free, so it was not sent." +
                            " Send it again when the chat is free.",
                    )
                !chats.isBusy(message.target, message.ref) -> send(message)
            }
        }
    }

    private suspend fun send(message: HeldMessage) {
        val failure = runCatching { message.send() }.exceptionOrNull()
        when (failure) {
            null -> {
                forget(message)
                message.wentIn()
            }
            is CancellationException -> {
                // The watch itself cancelled, as when the app stops: what is held lives in memory and goes
                // with it. A cancellation out of the send while the watch lives is the send's own failure:
                // the message is dropped, not left to be sent twice.
                currentCoroutineContext().ensureActive()
                drop(message, "The message was not sent: ${described(failure)}")
            }
            // A turn began in the meantime, the user's own as like as not: it is waited for like the first.
            is AgentChatBusy -> Unit
            else -> drop(message, "The message was not sent: ${described(failure)}")
        }
    }

    /** The message will not go in: its sender is told why, once, by its ticket. */
    private fun drop(
        message: HeldMessage,
        why: String,
    ) {
        synchronized(lock) {
            waiting[message.ref.session.id]?.remove(message)
            untold.getOrPut(message.ref.session.id) { mutableListOf() } += message
        }
        message.drop(why)
    }

    private fun forget(message: HeldMessage) {
        synchronized(lock) { waiting[message.ref.session.id]?.remove(message) }
    }
}
