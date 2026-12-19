package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.feature.schedule.ScheduleCompletion
import com.yugahashimoto.andcode.feature.schedule.scheduleCompletionOf
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** How the turn a delivered message started came to an end. */
private sealed interface TurnEnd {
    data object Done : TurnEnd

    data class Failed(
        val message: String?,
        val aborted: Boolean,
    ) : TurnEnd
}

/** Thrown inside the event collector to leave it once the turn has ended. */
private class TurnSignal : RuntimeException()

private fun ScheduleCompletion.toTurnEnd(): TurnEnd =
    when (this) {
        ScheduleCompletion.Completed -> TurnEnd.Done
        is ScheduleCompletion.Failed -> TurnEnd.Failed(message, silent)
    }

private const val RUNNING_HINT =
    "The chat is still working on it. Call session_wait for it with the replyTicket; each call waits up to" +
        " 60 seconds and the reply comes back when the turn ends."
private const val IDLE_HINT =
    "The chat was not running, so this is its latest reply. Sent it a message only just now? It may not have started yet:" +
        " call session_wait again."
private const val WAITING_HINT = "The chat is still running. Call session_wait again; nothing else is needed."

/**
 * The turn a delivered message starts in another chat: sending it, watching it to its end, and
 * telling the user about it where its runtime is not the one on screen (the app's event stream
 * follows only that one, so nothing else would show its approvals or say it finished).
 */
internal class AgentChatRuns(
    private val chats: AgentChats,
    private val registry: RuntimeRegistry,
    private val activity: AgentChatActivity,
    private val notifier: AgentChatNotifier,
    private val scope: CoroutineScope,
) {
    /**
     * Puts [text] into [ref]'s chat and, when asked, waits for the turn it starts. The message
     * goes out with the agent and model the chat last used ([carrySettings]), as a reply from the
     * notification shade does; a chat that has just been made has none to carry.
     *
     * When the caller is still on the line ([callDeadline]) the wait for the reply is cut to what
     * is left of its call, so the agent hears `running` from the app, not a timeout from the guest.
     * A message that waited for the chat ([AgentChatHolds]) comes with the [heldTicket] its sender
     * was already given, so that is the one its reply is fetched with.
     */
    suspend fun deliver(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        text: String,
        carrySettings: Boolean,
        waitForReply: Boolean,
        replyTimeoutMillis: Long,
        callDeadline: AgentChatDeadline?,
        heldTicket: String? = null,
    ): JSONObject {
        // It may have started a turn while the user thought about the approval.
        chats.ensureIdle(target, ref)
        chats.connect(target)
        val prompt =
            attempted("the chat's last settings could not be read, so nothing was sent") {
                if (carrySettings) followUpPrompt(target, ref.session.id, text) else PromptRequest(text = text)
            }
        markRunning(ref)
        // Subscribed before sending: a fast chat can end its turn inside sendMessage itself.
        val watcher = scope.async(start = CoroutineStart.UNDISPATCHED) { awaitTurnEnd(target, ref) }
        try {
            target.sendMessage(ref.session.id, prompt)
        } catch (cancellation: CancellationException) {
            abandon(ref, watcher)
            throw cancellation
        } catch (failure: Exception) {
            abandon(ref, watcher)
            throw AgentChatRefused("the message could not be sent: ${described(failure)}")
        }
        val ticket = chats.noteDelivered(ref.session.id, heldTicket ?: UUID.randomUUID().toString())
        if (!waitForReply) {
            settleLater(target, ref, watcher)
            return resultOf(ref).put("status", "sent").put("replyTicket", ticket)
        }
        val waitMillis =
            minOf(replyTimeoutMillis, callDeadline?.remainingMillis() ?: replyTimeoutMillis)
        val end = awaitReply(ref, watcher, waitMillis)
        if (end == null) {
            settleLater(target, ref, watcher)
            return resultOf(ref).put("status", "running").put("replyTicket", ticket).put("hint", RUNNING_HINT)
        }
        settleRun(target, ref, end)
        return replyJson(ref, end, target, status = "replied")
    }

    /** Records the turn on the chat's own runtime, so the app follows that agent's stream for its end. */
    private fun markRunning(ref: RuntimeSessionRef) {
        activity.markRunning(ref.session.id, ref.runtimeId)
    }

    /** The message never went, or its caller was cancelled: nothing is left watching, and the chat is not running. */
    private fun abandon(
        ref: RuntimeSessionRef,
        watcher: Deferred<TurnEnd?>,
    ) {
        watcher.cancel()
        activity.markFinished(ref.session.id, unread = false)
    }

    /** The turn's end within [waitMillis]; a caller cancelled meanwhile abandons the run, as above. */
    private suspend fun awaitReply(
        ref: RuntimeSessionRef,
        watcher: Deferred<TurnEnd?>,
        waitMillis: Long,
    ): TurnEnd? =
        try {
            withTimeoutOrNull(waitMillis) { watcher.await() }
        } catch (cancellation: CancellationException) {
            abandon(ref, watcher)
            throw cancellation
        }

    /** The caller has stopped waiting; the turn is still seen to its end. */
    private fun settleLater(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        watcher: Deferred<TurnEnd?>,
    ) {
        scope.launch {
            val end = watcher.await()
            if (end != null) settleRun(target, ref, end) else releaseRun(target, ref)
        }
    }

    /**
     * Ends the run for a runtime that is not the one on screen: nothing else would say the chat
     * finished, or stop counting it as running, which holds the device awake.
     */
    private fun settleRun(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        end: TurnEnd,
    ) {
        if (target.id == registry.selected.value?.id) return
        activity.markFinished(ref.session.id, unread = true)
        when (end) {
            TurnEnd.Done -> notifier.finished(ref.session.id, chats.chatTitle(ref), ref.runtimeId)
            is TurnEnd.Failed -> if (!end.aborted) notifier.failed(ref.session.id, end.message, ref.runtimeId)
        }
    }

    /** The run outlived the watch, or its stream and transcript both went quiet: it must not count as running for good. */
    private fun releaseRun(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ) {
        if (target.id == registry.selected.value?.id) return
        activity.markFinished(ref.session.id, unread = false)
    }

    /**
     * Waits for the turn in [ref]'s chat to end, for a caller that started no turn of its own and
     * only needs to know when it is over ([AgentChatHolds]): a chat it kept a message for is free
     * once the turn someone else started has ended.
     */
    suspend fun awaitOthersTurn(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ) {
        awaitTurnEnd(target, ref)
    }

    /**
     * Waits for the turn in [ref]'s chat to end, from the target's own event stream, and gives up
     * after [AgentChatLimits.SUPERVISION_MAX_MILLIS]. Null when neither the stream nor the
     * transcript ever showed the end.
     */
    private suspend fun awaitTurnEnd(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
    ): TurnEnd? =
        coroutineScope {
            val sessionId = ref.session.id
            val fromStream =
                async(start = CoroutineStart.UNDISPATCHED) {
                    var end: TurnEnd? = null
                    try {
                        target.events().collect { event ->
                            when (event) {
                                is OpenCodeEvent.PermissionAsked ->
                                    if (event.request.sessionId == sessionId) tellUser(target, event.request, chats.chatTitle(ref))
                                is OpenCodeEvent.QuestionAsked ->
                                    if (event.request.sessionId == sessionId) tellUser(target, event.request, chats.chatTitle(ref))
                                is OpenCodeEvent.SessionError ->
                                    if (event.sessionId == null || event.sessionId == sessionId) {
                                        end = TurnEnd.Failed(event.message, event.isAbort)
                                    }
                                is OpenCodeEvent.SessionIdle -> if (event.sessionId == sessionId) end = TurnEnd.Done
                                else -> Unit
                            }
                            if (end != null) throw TurnSignal()
                        }
                    } catch (signal: TurnSignal) {
                        // The turn ended; the stream goes with this coroutine.
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        // The stream ended or failed before the turn did; the transcript takes over.
                    }
                    end
                }
            val end = withTimeoutOrNull(AgentChatLimits.SUPERVISION_MAX_MILLIS) { awaitSettled(target, ref, fromStream) }
            fromStream.cancel()
            end
        }

    /**
     * The stream is immediate but can end before the run does, and a runtime whose idle is not
     * reliable may never send it; the transcript outlives both. It is read only once the message
     * has had time to be in it, and the same finished message must still be the newest one one
     * read later, as a turn can finish one message and open another.
     */
    private suspend fun awaitSettled(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        fromStream: Deferred<TurnEnd?>,
    ): TurnEnd? {
        var settling: ScheduleCompletion? = null
        while (true) {
            if (!fromStream.isCompleted) {
                val streamed = withTimeoutOrNull(AgentChatLimits.TRANSCRIPT_POLL_MILLIS) { fromStream.await() }
                if (streamed != null) return streamed
                // While the stream is up and the runtime reports idle on its own, the transcript has nothing to add.
                if (target.capabilities.reliableIdleEvents) continue
            } else {
                delay(AgentChatLimits.TRANSCRIPT_POLL_MILLIS)
            }
            val outcome = transcriptOutcome(target, ref.session.id)
            if (outcome != null && settling == outcome) return outcome.toTurnEnd()
            settling = outcome
        }
    }

    private suspend fun transcriptOutcome(
        target: RuntimeTarget,
        sessionId: String,
    ): ScheduleCompletion? =
        try {
            withTimeoutOrNull(AgentChatLimits.READ_TIMEOUT_MILLIS) { target.listMessages(sessionId) }?.let(::scheduleCompletionOf)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    /** Its runtime's stream is not the one on show, so the card the app would raise is a notification instead. */
    private fun tellUser(
        target: RuntimeTarget,
        request: PermissionRequest,
        title: String,
    ) {
        if (target.id != registry.selected.value?.id) notifier.asked(request, title, target.id)
    }

    private fun tellUser(
        target: RuntimeTarget,
        request: QuestionRequest,
        title: String,
    ) {
        if (target.id != registry.selected.value?.id) notifier.asked(request, title, target.id)
    }

    /** The end of the turn and, whatever it was, the latest thing the agent said. */
    private suspend fun replyJson(
        ref: RuntimeSessionRef,
        end: TurnEnd,
        target: RuntimeTarget,
        status: String,
    ): JSONObject {
        val result = resultOf(ref).put("status", status)
        if (end is TurnEnd.Failed) {
            result.put("status", "failed").put("error", end.message ?: "the chat's turn failed")
        }
        return result.put("reply", chats.readMessagesOrNull(target, ref.session.id)?.let { latestReplyJson(it) } ?: JSONObject.NULL)
    }

    fun resultOf(ref: RuntimeSessionRef): JSONObject = JSONObject().put("runtimeId", ref.runtimeId).put("sessionId", ref.session.id)

    /**
     * For a caller that asks how a chat is rather than one that messaged it: the latest reply at
     * once when the chat is idle, else the end of its turn, waited for up to [timeoutMillis].
     */
    suspend fun awaitChat(
        target: RuntimeTarget,
        ref: RuntimeSessionRef,
        timeoutMillis: Long,
    ): JSONObject {
        if (!chats.isBusy(target, ref)) {
            return resultOf(ref)
                .put("status", "idle")
                .put("reply", latestReply(target, ref.session.id) ?: JSONObject.NULL)
                .put("hint", IDLE_HINT)
        }
        val end = withTimeoutOrNull(timeoutMillis) { awaitTurnEnd(target, ref) }
        if (end == null) return resultOf(ref).put("status", "running").put("hint", WAITING_HINT)
        settleRun(target, ref, end)
        return replyJson(ref, end, target, status = "replied")
    }

    /** The latest thing the agent said in a chat; null when the chat never answered or cannot be read. */
    suspend fun latestReply(
        target: RuntimeTarget,
        sessionId: String,
    ): JSONObject? = chats.readMessagesOrNull(target, sessionId)?.let { latestReplyJson(it) }
}
