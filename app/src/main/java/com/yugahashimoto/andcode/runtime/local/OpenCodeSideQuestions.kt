package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The agent's mode for the fork a side question runs on: it reads and plans, and its tools change
 * nothing. That is stronger than telling it not to. Were the mode to let it start a subagent, what
 * that reports is dropped as well ([OpenCodeSideQuestions]).
 */
internal const val OPENCODE_SIDE_QUESTION_MODE = "plan"

/** What a side question's fork is told before the question: the mode keeps it from changing anything, this keeps it to the question. */
internal const val OPENCODE_SIDE_QUESTION_INSTRUCTIONS =
    "The user is asking a side question while the task in this conversation carries on elsewhere. " +
        "Answer it directly and briefly from what the conversation already holds. Do not carry on " +
        "with the task and change nothing: nothing done here reaches the conversation. If the " +
        "conversation does not hold the answer, say so."

/** What a side question's fork is sent: the instruction above, then the question. */
internal fun openCodeSideQuestionPrompt(question: String): String = "$OPENCODE_SIDE_QUESTION_INSTRUCTIONS\n\n$question"

/**
 * Side questions for [LocalOpenCodeAcpRuntime], on the on-device OpenCode: the chat's session is
 * forked over ACP (`session/fork`, which brings no MCP server along), the fork is switched to the
 * agent's read-only mode, the question is a turn on it, and the fork is deleted whatever happens.
 * The fork's updates come in through [onUpdate] first and go to its answer; they, and what a
 * subagent it starts reports, never reach the chat's events or message store, and nothing the fork
 * asks for is put to the user.
 */
internal class OpenCodeSideQuestions(
    /** How long one question may take; its fork's turn is not waited for past it. */
    private val timeoutMillis: Long = SIDE_QUESTION_TIMEOUT_MS,
) {
    /** The questions being answered, by the id of the forked session each runs on. */
    private val answers = ConcurrentHashMap<String, OpenCodeSideAnswer>()

    /** Whether [sessionId] is the fork of a side question being answered, or a subagent it started, at any depth. */
    fun isSideSession(sessionId: String): Boolean = answerOf(sessionId) != null

    /** The answer of the fork [sessionId] is, or of a fork that started [sessionId], directly or through what it started. */
    private fun answerOf(sessionId: String): OpenCodeSideAnswer? =
        answers[sessionId] ?: answers.values.firstOrNull { sessionId in it.subagents }

    /** Takes an update of a side question's fork, so it never reaches the chat; says whether it was one. */
    fun onUpdate(update: AcpSessionUpdate): Boolean {
        val fork = answers[update.sessionId]
        if (fork != null) {
            fork.onUpdate(update)
            return true
        }
        return takesWhatASubagentReports(update)
    }

    /**
     * The same for a subagent the fork starts, were the plan mode to let it, or one that subagent
     * starts. Its session comes first, naming the fork, or its own parent, as its parent; what it
     * reports after that comes under its own id, so that id is kept with the fork's answer and goes
     * with it. What a subagent says is not the answer. An OpenCode that carries a subagent's update
     * on its parent's `session/update` instead is not told apart here, the parent's id being lost by
     * then; one that says it can fork sends `child_update`, and only such a one is asked beside a chat.
     */
    private fun takesWhatASubagentReports(update: AcpSessionUpdate): Boolean {
        val parent = (update as? AcpSessionUpdate.ChildSession)?.let { answerOf(it.parentSessionId) }
        if (parent != null) parent.subagents += update.sessionId
        return parent != null || answerOf(update.sessionId) != null
    }

    /**
     * Of the options a permission request offers, the one that says no, as the agent worded it;
     * null where it offered none, which cancels the request. The fork runs read-only and has no
     * business asking, and nobody would see a card raised for it.
     */
    fun rejectionOptionId(params: JsonObject?): String? {
        val options = params?.get("options") as? JsonArray ?: return null
        return options.asSequence()
            .filterIsInstance<JsonObject>()
            .firstOrNull { (it["kind"] as? JsonPrimitive)?.contentOrNull == "reject_once" }
            .let { (it?.get("optionId") as? JsonPrimitive)?.contentOrNull }
    }

    /**
     * Asks [question] on a fork of the chat. [fork] makes the fork and gives its session id,
     * [planOnly] switches a session to the read-only mode, [prompt] runs the question's turn on
     * one and returns once it ended, and [discard] deletes a fork, failing where it is still there.
     * However the question ends, the fork is discarded: a fork left behind would show as a chat.
     */
    suspend fun ask(
        fork: suspend () -> String,
        planOnly: suspend (sessionId: String) -> Unit,
        prompt: suspend (sessionId: String) -> Unit,
        discard: suspend (sessionId: String) -> Unit,
    ): String =
        asideWithoutTimeouts {
            // Not cancellable: a fork made after the question was dropped would never be deleted.
            val forkId = withContext(NonCancellable) { fork() }
            val answer = OpenCodeSideAnswer()
            answers[forkId] = answer
            try {
                currentCoroutineContext().ensureActive()
                // Not withTimeout: its exception is a cancellation, which the chat passes on rather
                // than showing, and the sheet would wait for good.
                withTimeoutOrNull(timeoutMillis) {
                    planOnly(forkId)
                    prompt(forkId)
                } ?: throw OpenCodeSideQuestionTimeout()
                answer.text()
            } finally {
                // Still registered while it goes: whatever the fork says as it is deleted is not the chat's.
                withContext(NonCancellable) {
                    try {
                        runCatching { discard(forkId) }
                    } finally {
                        answers -= forkId
                    }
                }
            }
        }

    private companion object {
        const val SIDE_QUESTION_TIMEOUT_MS = 180_000L
    }
}

/** The text a side question's fork said, from its `agent_message_chunk` updates; everything else it sends is ignored. */
internal class OpenCodeSideAnswer {
    private val text = StringBuilder()

    /** The sessions of the subagents the fork started: what they report is taken for the fork's, and is not the answer. */
    val subagents: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Synchronized
    fun onUpdate(update: AcpSessionUpdate) {
        if (update is AcpSessionUpdate.AgentMessageChunk) text.append(update.text)
    }

    @Synchronized
    fun text(): String = text.toString().trim()
}

/**
 * No answer came in the time a side question is given. It carries no message, so the sheet says the
 * agent gave no answer; [cause] is the request that ran out its time limit, where one did.
 */
internal class OpenCodeSideQuestionTimeout(
    cause: Throwable? = null,
) : IllegalStateException(null, cause)

/**
 * Runs [block] with a request that runs out its own time limit failing as [OpenCodeSideQuestionTimeout].
 * Such a timeout is a cancellation, which the chat passes on rather than showing. The ACP client
 * gives its requests no time limit today, so this is a guard for the day one does; a real
 * cancellation still passes.
 */
private suspend fun <T> asideWithoutTimeouts(block: suspend () -> T): T =
    try {
        block()
    } catch (timedOut: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw OpenCodeSideQuestionTimeout(timedOut)
    }

/**
 * The forks side questions made and may not have deleted, because the app was killed in between.
 * A fork left in the agent's store would show up as a chat at the next start, so the next start
 * deletes what is written here; nothing else is kept across a restart.
 */
internal class SideForkStore(private val file: File) {
    private val lock = Any()

    fun all(): Set<String> =
        synchronized(lock) {
            if (!file.isFile) return@synchronized emptySet()
            runCatching {
                (Json.parseToJsonElement(file.readText()) as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.toSet()
                    .orEmpty()
            }.getOrDefault(emptySet())
        }

    fun add(sessionId: String) = synchronized(lock) { write(all() + sessionId) }

    fun remove(sessionId: String) = synchronized(lock) { write(all() - sessionId) }

    private fun write(ids: Set<String>) {
        file.parentFile?.mkdirs()
        file.writeText(JsonArray(ids.map(::JsonPrimitive)).toString())
    }
}
