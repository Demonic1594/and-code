package com.yugahashimoto.andcode.core.notification

import com.yugahashimoto.andcode.core.api.QuestionOption
import com.yugahashimoto.andcode.core.api.QuestionPrompt
import com.yugahashimoto.andcode.core.api.QuestionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class QuestionShadeAnswerTest {
    @Test
    fun `one question with one pick can be answered from the shade`() {
        val prompt = prompt(options = listOf("Yes", "No"))
        assertSame(prompt, QuestionShadeAnswer.answerablePrompt(request(prompt)))
    }

    @Test
    fun `several questions, several picks or nothing to give stay in the app`() {
        assertNull(QuestionShadeAnswer.answerablePrompt(request(prompt(), prompt())))
        assertNull(QuestionShadeAnswer.answerablePrompt(request(prompt(options = listOf("a", "b"), multiple = true))))
        assertNull(QuestionShadeAnswer.answerablePrompt(request(prompt(options = emptyList(), custom = false))))
    }

    @Test
    fun `own answers allowed keeps one action for the text field`() {
        assertEquals(
            QuestionShadeLayout(buttons = listOf("Yes", "No"), typed = true, choices = emptyList()),
            QuestionShadeAnswer.layout(prompt(options = listOf("Yes", "No"))),
        )
        assertEquals(
            QuestionShadeLayout(buttons = emptyList(), typed = true, choices = emptyList()),
            QuestionShadeAnswer.layout(prompt(options = emptyList())),
        )
        assertEquals(
            QuestionShadeLayout(buttons = emptyList(), typed = true, choices = listOf("a", "b", "c")),
            QuestionShadeAnswer.layout(prompt(options = listOf("a", "b", "c"))),
        )
    }

    @Test
    fun `options only fills all three buttons, then falls back to the text field`() {
        assertEquals(
            QuestionShadeLayout(buttons = listOf("a", "b", "c"), typed = false, choices = emptyList()),
            QuestionShadeAnswer.layout(prompt(options = listOf("a", "b", "c"), custom = false)),
        )
        assertEquals(
            QuestionShadeLayout(buttons = emptyList(), typed = true, choices = listOf("a", "b", "c", "d")),
            QuestionShadeAnswer.layout(prompt(options = listOf("a", "b", "c", "d"), custom = false)),
        )
    }

    @Test
    fun `blank and repeated labels get no button`() {
        assertEquals(
            listOf("a", "b"),
            QuestionShadeAnswer.layout(prompt(options = listOf("a", " ", "a", "b"), custom = false)).buttons,
        )
    }

    @Test
    fun `typed text matches an option by name or number`() {
        val prompt = prompt(options = listOf("Main", "Develop", "Release", "Hotfix"), custom = false)
        assertEquals("Develop", QuestionShadeAnswer.resolveTyped(prompt, "  develop "))
        assertEquals("Release", QuestionShadeAnswer.resolveTyped(prompt, "3"))
        assertNull(QuestionShadeAnswer.resolveTyped(prompt, "5"))
        assertNull(QuestionShadeAnswer.resolveTyped(prompt, "feature"))
        assertNull(QuestionShadeAnswer.resolveTyped(prompt, "   "))
    }

    @Test
    fun `typed text is its own answer when the question takes one`() {
        val prompt = prompt(options = listOf("Main", "Develop"))
        assertEquals("Main", QuestionShadeAnswer.resolveTyped(prompt, "MAIN"))
        assertEquals("feature/login", QuestionShadeAnswer.resolveTyped(prompt, " feature/login "))
    }

    @Test
    fun `a number is the answer itself when the options are buttons`() {
        // No numbered list is shown here, so "2" cannot mean the second option.
        val prompt = prompt(options = listOf("1", "4"))
        assertEquals("2", QuestionShadeAnswer.resolveTyped(prompt, "2"))
        assertEquals("4", QuestionShadeAnswer.resolveTyped(prompt, "4"))
        assertEquals("1", QuestionShadeAnswer.resolveTyped(prompt(options = listOf("Default", "None")), "1"))
    }

    private fun prompt(
        options: List<String> = listOf("src"),
        multiple: Boolean = false,
        custom: Boolean = true,
    ) = QuestionPrompt(
        question = "Which branch?",
        options = options.map(::QuestionOption),
        multiple = multiple,
        custom = custom,
    )

    private fun request(vararg prompts: QuestionPrompt) = QuestionRequest(id = "q-1", sessionId = "s-1", questions = prompts.toList())
}
