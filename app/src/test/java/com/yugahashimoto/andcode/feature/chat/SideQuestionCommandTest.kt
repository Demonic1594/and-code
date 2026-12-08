package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SideQuestionCommandTest {
    @Test
    fun `the question is what follows btw`() {
        assertEquals("what is this?", ChatSideQuestions.questionIn("/btw what is this?"))
        assertEquals("two\nlines", ChatSideQuestions.questionIn("  /btw   two\nlines  "))
        assertEquals("", ChatSideQuestions.questionIn("/btw"))
        assertEquals("", ChatSideQuestions.questionIn("/btw   "))
    }

    @Test
    fun `anything else is no side question`() {
        assertNull(ChatSideQuestions.questionIn("/btwx what"))
        assertNull(ChatSideQuestions.questionIn("btw what"))
        assertNull(ChatSideQuestions.questionIn("by the way /btw what"))
        assertNull(ChatSideQuestions.questionIn("/review"))
    }

    @Test
    fun `btw is offered only where a side question can be asked`() {
        fun offered(
            sideQuestions: Boolean,
            commands: List<OpenCodeCommand> = emptyList(),
        ) = SlashCommandRegistry.suggestions("/b", commands, emptyList(), sideQuestions = sideQuestions)
            .filterIsInstance<SlashSuggestion.App>()
            .any { it.name == "/btw" }

        assertTrue(offered(sideQuestions = true))
        assertFalse(offered(sideQuestions = false))
        // The agent's own /btw is listed with the backend's commands instead.
        assertFalse(offered(sideQuestions = true, commands = listOf(OpenCodeCommand("btw", "Side chat", "template"))))
    }

    @Test
    fun `a saved prompt cannot take the btw name`() {
        assertTrue("/btw" in SlashCommandRegistry.builtInCommandNames)
        assertEquals("/btw hi", SlashCommandRegistry.expandSavedPrompt("/btw hi", emptyList()))
    }
}
