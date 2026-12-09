package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.data.settings.SavedPrompt
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A side question asked with `/btw` in the chat [sessionId], and once it comes, its answer or why
 * there is none. A blank [question] is `/btw` with nothing after it, which the sheet explains. A
 * null [sessionId] is a chat that has not started, which has nothing to ask about yet; the sheet says
 * so and nothing is asked.
 */
data class SideQuestion(
    val sessionId: String?,
    val question: String,
    val answer: String? = null,
    /** Set when no answer came: the reason the agent gave, blank when it gave none. */
    val failure: String? = null,
) {
    val isAnswering: Boolean get() = sessionId != null && question.isNotEmpty() && answer == null && failure == null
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
     * send path then sends nothing. Only an agent that answers side questions takes one, and not
     * when it has a `/btw` command of its own, which then runs as the command it is. In a chat that
     * has not started the sheet explains there is nothing to ask about yet, rather than `/btw`
     * becoming the chat's first message.
     */
    fun ask(text: String): Boolean {
        val question = questionIn(text) ?: return false
        val state = uiState.value
        val sessionId = state.sessionId
        val currentBackend = backend
        if (currentBackend == null || !offered(state.sideQuestionsAvailable, state.slashCommands)) return false
        job?.cancel()
        val asked = ++request
        uiState.update { it.copy(sideQuestion = SideQuestion(sessionId, question)) }
        if (sessionId == null || question.isEmpty()) return true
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
         * Whether `/btw` asks a side question: the agent answers them ([available]), and neither it
         * ([backendCommands], an OpenCode plugin or a Claude Code custom command) nor a saved prompt
         * has a `/btw` of its own. Those are the user's and win: a saved prompt is expanded before
         * the message is sent, and a backend command runs as the command it is.
         */
        fun offered(
            available: Boolean,
            backendCommands: List<OpenCodeCommand>,
            savedPrompts: List<SavedPrompt> = emptyList(),
        ): Boolean =
            available &&
                backendCommands.none { "/${it.name}" == COMMAND } &&
                savedPrompts.none { it.command == COMMAND }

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
