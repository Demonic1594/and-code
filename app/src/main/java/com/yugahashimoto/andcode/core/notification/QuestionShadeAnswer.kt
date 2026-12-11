package com.yugahashimoto.andcode.core.notification

import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest

/**
 * How a question notification can be answered without opening the app: a button per option, a
 * typed answer, or both. Android shows at most three actions on a notification, so a question with
 * more options than fit offers them as the typed answer's ready choices instead (chips under the
 * notification on Android 9 and later, a list on a watch).
 *
 * Only a request with one question and one pick qualifies. Several questions, or several picks,
 * need the card's own layout, and the notification then only opens the chat, as before.
 */
internal data class QuestionShadeLayout(
    /** Option labels, each its own button, in the agent's order. */
    val buttons: List<String>,
    /** Whether an Answer action with a text field is offered. */
    val typed: Boolean,
    /** Ready answers offered with the text field; empty when every option already has a button. */
    val choices: List<String>,
)

internal object QuestionShadeAnswer {
    /** The most actions Android shows on one notification. */
    const val MAX_ACTIONS = 3

    /** The one prompt the notification can answer, or null when only the app can. */
    fun answerablePrompt(request: QuestionRequest): QuestionPrompt? {
        val prompt = request.questions.singleOrNull() ?: return null
        if (prompt.multiple) return null
        if (prompt.options.isEmpty() && !prompt.custom) return null
        return prompt
    }

    fun layout(prompt: QuestionPrompt): QuestionShadeLayout {
        val labels = prompt.options.map { it.label }.filter(String::isNotBlank).distinct()
        return if (prompt.custom) {
            // One action is kept for the text field.
            if (labels.size <= MAX_ACTIONS - 1) {
                QuestionShadeLayout(buttons = labels, typed = true, choices = emptyList())
            } else {
                QuestionShadeLayout(buttons = emptyList(), typed = true, choices = labels)
            }
        } else if (labels.size <= MAX_ACTIONS) {
            QuestionShadeLayout(buttons = labels, typed = false, choices = emptyList())
        } else {
            // Typed text is still taken here, but only as one of the options (see resolveTyped):
            // the system may not show the choices as chips, and a field that takes nothing would
            // leave the question unanswerable from the shade.
            QuestionShadeLayout(buttons = emptyList(), typed = true, choices = labels)
        }
    }

    /**
     * The answer typed text stands for: an option named in any case, or an option's number as the
     * notification lists them (from 1), else the text itself where the question takes its own
     * answers. Null when the question only takes its options and the text names none of them.
     *
     * A number stands for an option only when the notification lists the options by number (see
     * [layout]): where they are buttons and the question takes its own answers, "2" is the answer
     * "2", not the second option.
     */
    fun resolveTyped(
        prompt: QuestionPrompt,
        typed: String,
    ): String? {
        val text = typed.trim()
        if (text.isEmpty()) return null
        val labels = prompt.options.map { it.label }.filter(String::isNotBlank).distinct()
        labels.firstOrNull { it.trim().equals(text, ignoreCase = true) }?.let { return it }
        if (layout(prompt).choices.isNotEmpty()) {
            text.toIntOrNull()?.let { number -> labels.getOrNull(number - 1)?.let { return it } }
        }
        return text.takeIf { prompt.custom }
    }
}

/** Why an answer given from a question notification was not taken, shown when it is put back. */
enum class QuestionAnswerFailure {
    /** The runtime refused or could not be reached. */
    NOT_SENT,

    /** The question takes only its options, and the typed text named none of them. */
    NOT_AN_OPTION,
}
