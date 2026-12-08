package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A side question asked with `/btw` in the chat [sessionId], and once it comes, its answer or why
 * there is none. A blank [question] is `/btw` with nothing after it, which the sheet explains.
 */
data class SideQuestion(
    val sessionId: String,
    val question: String,
    val answer: String? = null,
    /** Set when no answer came: the reason the agent gave, blank when it gave none. */
    val failure: String? = null,
) {
    val isAnswering: Boolean get() = question.isNotEmpty() && answer == null && failure == null
}

/**
 * Side questions for [ChatViewModel]: `/btw <question>` asks the agent about the chat without adding
 * to it, the way Claude Code's own `/btw` does. The agent answers from the conversation so far and
 * uses no tools, while a turn may still be running; the answer shows in a sheet and never joins the
 * transcript. One at a time: asking again, closing the sheet or leaving the chat drops the one
 * before. Launches on the view model's scope and writes into its state.
 */
internal class ChatSideQuestions(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
) {
    private var job: Job? = null

    /** Bumped by every [ask] and [dismiss], so only the latest question's answer fills the sheet. */
    private var request = 0L

    /**
     * Asks [text] as a side question when it is one this chat takes, and says whether it was: the
     * send path then sends nothing. Only a chat that exists, on an agent that answers side
     * questions, takes one, and not when the agent has a `/btw` command of its own (an OpenCode
     * plugin), which then runs as the command it is.
     */
    fun ask(text: String): Boolean {
        val question = questionIn(text) ?: return false
        val state = uiState.value
        val sessionId = state.sessionId
        val currentBackend = backend
        if (sessionId == null || currentBackend == null || !takesSideQuestions(state)) return false
        job?.cancel()
        val asked = ++request
        uiState.update { it.copy(sideQuestion = SideQuestion(sessionId, question)) }
        if (question.isEmpty()) return true
        job =
            scope.launch {
                val result =
                    runCatching { currentBackend.askAside(sessionId, question).trim() }
                        .onFailure { if (it is CancellationException) throw it }
                uiState.update { current ->
                    val open = current.sideQuestion
                    // Closed meanwhile, or another question asked since: not this answer's sheet.
                    if (asked != request || open == null) return@update current
                    current.copy(
                        sideQuestion =
                            result.fold(
                                onSuccess = { answer -> if (answer.isEmpty()) open.copy(failure = "") else open.copy(answer = answer) },
                                onFailure = { error -> open.copy(failure = error.message?.trim().orEmpty()) },
                            ),
                    )
                }
            }
        return true
    }

    private fun takesSideQuestions(state: ChatUiState): Boolean =
        state.sideQuestionsAvailable && state.slashCommands.none { "/${it.name}" == COMMAND }

    /** Closes the sheet, and stops the agent answering a question nobody is waiting for any more. */
    fun dismiss() {
        request++
        job?.cancel()
        job = null
        if (uiState.value.sideQuestion != null) uiState.update { it.copy(sideQuestion = null) }
    }

    companion object {
        const val COMMAND = "/btw"

        /**
         * The question in [text] when it is a side question: what follows `/btw`, blank for `/btw`
         * alone. Null for anything else, `/btwx` included.
         */
        fun questionIn(text: String): String? {
            val trimmed = text.trim()
            if (!trimmed.startsWith(COMMAND)) return null
            val rest = trimmed.removePrefix(COMMAND)
            if (rest.isNotEmpty() && !rest.first().isWhitespace()) return null
            return rest.trim()
        }
    }
}
