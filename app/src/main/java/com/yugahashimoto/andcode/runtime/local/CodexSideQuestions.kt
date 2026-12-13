package com.yugahashimoto.andcode.runtime.local

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * What a side question's forked thread is told. The fork runs in a read-only sandbox with no
 * approvals, which inside PRoot means no command can run at all (Codex's own sandbox needs user
 * namespaces PRoot does not provide), so the model is asked not to try.
 */
internal const val CODEX_SIDE_QUESTION_INSTRUCTIONS =
    "The user is asking a side question while the task in this conversation carries on elsewhere. " +
        "Answer it directly and briefly from what the conversation already holds. Do not run " +
        "commands, read or change files, or carry on with the task: nothing done here reaches the " +
        "conversation. If the conversation does not hold the answer, say so."

/**
 * The `thread/fork` params for a side question about [threadId].
 *
 * The fork copies the thread's history under a new id. `ephemeral` keeps it in memory only (no
 * rollout file, so it never shows up in the chat list), the read-only sandbox and the `never`
 * approval policy keep it from changing anything or asking the user, and the fork's past turns are
 * left out of the response, which would otherwise carry the whole chat back over the pipe. This is
 * the same fork Codex's own `/side` makes. MCP tools run outside the sandbox, so the fork gets only
 * the read-only tools of the built-in files server ([CodexMcp.SIDE_QUESTION_FILES_TOOLS]), none of
 * the run server's (they start, stop and run commands, and the fork is not meant to run anything),
 * and none of the chat or watch servers': the fork's events never reach the chat, so a message it sent
 * the user would be acknowledged but never shown, and a watch it created could wake the parent chat.
 */
internal fun codexSideForkParams(threadId: String): JsonObject =
    buildJsonObject {
        put("threadId", JsonPrimitive(threadId))
        put("ephemeral", JsonPrimitive(true))
        put("sandbox", JsonPrimitive("read-only"))
        put("approvalPolicy", JsonPrimitive("never"))
        put("developerInstructions", JsonPrimitive(CODEX_SIDE_QUESTION_INSTRUCTIONS))
        put("excludeTurns", JsonPrimitive(true))
        put(
            "config",
            buildJsonObject {
                put(
                    "mcp_servers.${LocalRuntimeInstaller.FILES_MCP_NAME}.enabled_tools",
                    JsonArray(CodexMcp.SIDE_QUESTION_FILES_TOOLS.map(::JsonPrimitive)),
                )
                // Language servers can run the project's own programs (node_modules/.bin, build
                // scripts), so the read-only fork keeps to the name-based answers even when they are on.
                put("mcp_servers.${LocalRuntimeInstaller.FILES_MCP_NAME}.env.ANDCODE_LSP", JsonPrimitive("0"))
                put("mcp_servers.${LocalRuntimeInstaller.CHAT_MCP_NAME}.enabled", JsonPrimitive(false))
                put("mcp_servers.${LocalRuntimeInstaller.RUN_MCP_NAME}.enabled", JsonPrimitive(false))
                // Nor one to another chat: the fork must not message anything on the chat's behalf.
                put("mcp_servers.${LocalRuntimeInstaller.SESSIONS_MCP_NAME}.enabled", JsonPrimitive(false))
                put("mcp_servers.${LocalRuntimeInstaller.WATCH_MCP_NAME}.enabled", JsonPrimitive(false))
            },
        )
    }

/** One app-server request: a method and its params, answered with the result. */
internal typealias CodexCall = suspend (method: String, params: JsonObject) -> JsonObject

/** One app-server request whose result is not needed. */
internal typealias CodexNotify = suspend (method: String, params: JsonObject) -> Unit

/**
 * Side questions for [CodexRuntime], answered the way Codex's own `/side` does: the chat's thread is
 * forked (see [codexSideForkParams]) and the question is a turn on the fork, so it runs beside a
 * turn the chat already has in flight. The runtime hands every notification to [onNotification]
 * first; those of a fork go to its [CodexSideAnswer] and never reach the chat's events or message
 * store.
 */
internal class CodexSideQuestions(
    private val timeoutMillis: Long = SIDE_QUESTION_TIMEOUT_MS,
) {
    /** The questions being answered, by the id of the forked thread each runs on. */
    private val answers = ConcurrentHashMap<String, CodexSideAnswer>()

    /** What each chat's last turn was sent with, by thread id, so its side questions match it. */
    private val lastTurns = ConcurrentHashMap<String, TurnSettings>()

    /**
     * Records what a turn on [threadId] is sent with. The fork's turn is sent with the same model,
     * effort and tier, rather than whatever the fork would otherwise start with; a chat with no turn
     * since AndCode started sends none and leaves it to Codex's own defaults.
     */
    fun rememberTurn(
        threadId: String,
        model: String?,
        effort: String?,
        serviceTier: String?,
    ) {
        lastTurns[threadId] = TurnSettings(model, effort, serviceTier)
    }

    /** Drops what [threadId]'s last turn was sent with, once the chat is deleted. */
    fun forget(threadId: String) {
        lastTurns -= threadId
    }

    /** Whether [threadId] is a side question's fork. */
    fun isSideThread(threadId: String): Boolean = answers.containsKey(threadId)

    /** Takes a notification of [threadId] when it is a side question's fork, and says whether it did. */
    fun onNotification(
        threadId: String,
        method: String,
        body: JsonObject,
    ): Boolean {
        val answer = answers[threadId] ?: return false
        answer.onNotification(method, body)
        return true
    }

    /** Fails every question still waiting, because the app-server they run on has stopped. */
    fun failAll(message: String) {
        answers.values.forEach { it.fail(message) }
    }

    /**
     * Asks [question] about the thread [threadId] on a fork of it. [call] sends the fork and its
     * turn. However the question ends, the fork is closed through [callIfRunning], which reaches only
     * an app-server that is still up: a turn still running is interrupted, then the thread is
     * unsubscribed, which unloads an ephemeral thread for good. Fails with [CodexSideQuestionTimeout]
     * after [timeoutMillis] or when a request runs out its own time limit, with the reason given to
     * [failAll], or with the turn's own error.
     */
    suspend fun ask(
        threadId: String,
        question: String,
        call: CodexCall,
        callIfRunning: CodexNotify,
    ): String =
        timeoutsAsFailures {
            // Not cancellable: a fork made after the question was dropped would never be closed, and
            // would stay in the app-server's memory. The request has its own time limit.
            val fork = withContext(NonCancellable) { call("thread/fork", codexSideForkParams(threadId)) }
            val forkId =
                ((fork["thread"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                    ?: error("Codex did not return a thread")
            val answer = CodexSideAnswer()
            answers[forkId] = answer
            try {
                currentCoroutineContext().ensureActive()
                val turn = lastTurns[threadId]
                // Not withTimeout: its exception is a cancellation, which the chat passes on rather
                // than showing, and the sheet would wait for good.
                withTimeoutOrNull(timeoutMillis) {
                    val params = codexTurnStartParams(forkId, question, turn?.model, turn?.effort, turn?.serviceTier, emptyList())
                    val started = call("turn/start", params)
                    answer.turnId = ((started["turn"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                    answer.await()
                } ?: throw CodexSideQuestionTimeout()
            } finally {
                // Still registered while it closes: the interrupt ends the fork's turn with notifications
                // of its own, which must not reach the chat. None come after the unsubscribe.
                withContext(NonCancellable) {
                    try {
                        close(forkId, answer, callIfRunning)
                    } finally {
                        answers -= forkId
                    }
                }
            }
        }

    private suspend fun close(
        forkId: String,
        answer: CodexSideAnswer,
        callIfRunning: CodexNotify,
    ) {
        val turnId = answer.turnId
        if (!answer.isSettled && turnId != null) {
            closeStep("interrupt", forkId) { callIfRunning("turn/interrupt", codexTurnInterruptParams(forkId, turnId)) }
        }
        closeStep("close", forkId) { callIfRunning("thread/unsubscribe", buildJsonObject { put("threadId", JsonPrimitive(forkId)) }) }
    }

    /**
     * One step of closing a fork. Any failure is logged, a request timing out included: the answer is
     * settled either way, and this runs where nothing can cancel it, so there is nothing to pass on.
     */
    private suspend fun closeStep(
        step: String,
        forkId: String,
        block: suspend () -> Unit,
    ) {
        runCatching { block() }.onFailure { Log.w(TAG, "Could not $step side question thread $forkId", it) }
    }

    private data class TurnSettings(
        val model: String?,
        val effort: String?,
        val serviceTier: String?,
    )

    private companion object {
        const val TAG = "CodexSideQuestions"
        const val SIDE_QUESTION_TIMEOUT_MS = 180_000L
    }
}

/**
 * No answer came in the time a side question is given. It carries no message, so the sheet says the
 * agent gave no answer, in the app's language.
 */
internal class CodexSideQuestionTimeout : IllegalStateException()

/**
 * Runs [block] with a request that timed out inside it failing as [CodexSideQuestionTimeout]. Each
 * app-server request has its own time limit, and its timeout is a cancellation, which the chat passes
 * on rather than showing: the sheet would wait for good. A real cancellation still passes.
 */
internal suspend fun <T> timeoutsAsFailures(block: suspend () -> T): T =
    try {
        block()
    } catch (timedOut: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw CodexSideQuestionTimeout()
    }

/**
 * The answer to one side question, read from the notifications of its forked thread.
 *
 * The answer is the text of the last `agentMessage` item to complete, or the streamed deltas when
 * no item completed. A `turn/completed` settles it: a failed turn fails it with the turn's error,
 * any other end gives the text. A non-retrying `error` fails it too; a retrying one ("Reconnecting
 * 2/5") is left to settle later. Every other notification is ignored.
 */
internal class CodexSideAnswer {
    private val result = CompletableDeferred<String>()
    private val deltas = StringBuilder()
    private var lastMessage: String? = null

    /** The fork's turn, once `turn/start` has answered: what a cut-short question interrupts. */
    @Volatile var turnId: String? = null

    val isSettled: Boolean
        get() = result.isCompleted

    @Synchronized
    fun onNotification(
        method: String,
        body: JsonObject,
    ) {
        when (method) {
            "item/agentMessage/delta" -> body.text("delta")?.let(deltas::append)
            "item/completed" -> {
                val item = body["item"] as? JsonObject ?: return
                if (item.text("type") == "agentMessage") item.text("text")?.let { lastMessage = it }
            }
            "turn/completed" -> settle(body["turn"] as? JsonObject)
            "error" ->
                if ((body["willRetry"] as? JsonPrimitive)?.content != "true") {
                    fail((body["error"] as? JsonObject)?.text("message").orEmpty())
                }
        }
    }

    /** Fails the answer, for example because the app-server stopped. A settled answer stays as it is. */
    fun fail(message: String) {
        result.completeExceptionally(IllegalStateException(message))
    }

    suspend fun await(): String = result.await()

    private fun settle(turn: JsonObject?) {
        if (turn?.text("status") == "failed") {
            fail((turn["error"] as? JsonObject)?.text("message").orEmpty())
            return
        }
        result.complete((lastMessage ?: deltas.toString()).trim())
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
