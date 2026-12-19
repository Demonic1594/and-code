package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/** One question an agent asked beside a chat, and what its agent answered once it did. */
private class Ask(
    val ref: RuntimeSessionRef,
    private val askedAt: Long,
) {
    /** Completed with the answer, once the chat's agent gave it or failed to. */
    private val settled = CompletableDeferred<JSONObject>()

    @Volatile
    private var answeredAt: Long? = null

    /** Keeps [answer] for whoever fetches it, and lets what waits for it go; outside any lock, as it lets go. */
    fun settle(
        answer: JSONObject,
        at: Long,
    ) {
        answeredAt = at
        settled.complete(answer)
    }

    /** The answer, waited for up to [timeoutMillis]: null while it is still coming. */
    suspend fun await(timeoutMillis: Long): JSONObject? = withTimeoutOrNull(timeoutMillis) { settled.await() }

    /** Whether the time an answer is kept has run out: since it came, or since it was asked where none came. */
    fun isForgotten(time: Long): Boolean = time - (answeredAt ?: askedAt) > AgentChatLimits.RESULT_TTL_MILLIS
}

/** How an answer to a question asked beside a chat is shaped: as the latest reply of a chat is. */
private fun answered(text: String): JSONObject =
    JSONObject()
        .put("status", "answered")
        .put("reply", JSONObject().put("role", "assistant").put("text", text).put("completed", true).put("error", JSONObject.NULL))

/**
 * The questions agents asked beside a chat (`session_ask`). Each is answered on a copy of the chat
 * (`OpenCodeBackend.askAside`), so the chat itself is not touched and need not be free. An answer
 * can take longer than a call may wait, so each question has a ticket, and `session_wait` with it
 * brings the answer. An answer is kept for as long as an approval's result is, then forgotten;
 * so is a question that got none in that time, whatever became of its agent.
 */
internal class AgentChatAsks(
    private val runs: AgentChatRuns,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    private val lock = Any()
    private val asks = LinkedHashMap<String, Ask>()

    /** Starts asking [ask] about [ref]'s chat, and gives the ticket the answer is fetched with. */
    fun start(
        ref: RuntimeSessionRef,
        ask: suspend () -> String,
    ): String {
        val ticket = UUID.randomUUID().toString()
        val entry = Ask(ref, now())
        synchronized(lock) {
            forgetOld()
            asks[ticket] = entry
        }
        scope.launch {
            val answer =
                runCatching { ask().trim() }.fold(
                    onSuccess = { text ->
                        if (text.isEmpty()) failure("the agent gave no answer") else answered(text)
                    },
                    onFailure = ::failed,
                )
            entry.settle(answer, now())
        }
        return ticket
    }

    /** Whether [ticket] was given for a question about [sessionId]'s chat that is still one an answer comes by. */
    fun knows(
        sessionId: String,
        ticket: String,
    ): Boolean =
        synchronized(lock) {
            forgetOld()
            asks[ticket]?.ref?.session?.id == sessionId
        }

    /**
     * The answer to the question [ticket] was given for, waited for up to [timeoutMillis]: null
     * while it is still being answered. The same answer each time, until it is forgotten.
     */
    suspend fun await(
        sessionId: String,
        ticket: String,
        timeoutMillis: Long,
    ): JSONObject? {
        val entry =
            synchronized(lock) {
                forgetOld()
                asks[ticket]?.takeIf { it.ref.session.id == sessionId }
            } ?: return null
        return entry.await(timeoutMillis)?.let { onChat(entry.ref, it) }
    }

    /**
     * Forgets what the time an answer is kept has run out on: answers nobody fetched in time, and
     * questions that got none in it. What is still being answered within that time stays.
     */
    private fun forgetOld() {
        val time = now()
        asks.entries.removeAll { (_, ask) -> ask.isForgotten(time) }
    }

    /** [answer] on the chat's own record, as every answer about a chat to its sender is. */
    private fun onChat(
        ref: RuntimeSessionRef,
        answer: JSONObject,
    ): JSONObject {
        val result = runs.resultOf(ref)
        answer.keys().forEach { key -> result.put(key, answer.get(key)) }
        return result
    }

    private fun failed(failure: Throwable): JSONObject =
        failure(
            when (failure) {
                // The app stopped while the answer was coming.
                is CancellationException -> "AndCode stopped before the answer came"
                // A side question that ran out of its time carries no message of its own.
                else -> failure.message?.takeIf(String::isNotBlank) ?: "the agent gave no answer in the time allowed"
            },
        )

    private fun failure(error: String): JSONObject = JSONObject().put("status", "failed").put("error", error)
}
