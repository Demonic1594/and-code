package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.data.settings.SavedPrompt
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
    fun `a saved prompt named btw keeps working, and wins where side questions are offered`() {
        val saved = SavedPrompt(id = "1", name = "btw", text = "Summarize: \$ARGUMENTS")

        // Not reserved: agents that answer no side questions never had a /btw to protect.
        assertFalse("/btw" in SlashCommandRegistry.builtInCommandNames)
        assertEquals("Summarize: hi", SlashCommandRegistry.expandSavedPrompt("/btw hi", listOf(saved)))
        assertTrue(ChatSideQuestions.offered(available = true, backendCommands = emptyList()))
        assertFalse(ChatSideQuestions.offered(available = true, backendCommands = emptyList(), savedPrompts = listOf(saved)))

        val listed = SlashCommandRegistry.suggestions("/b", emptyList(), emptyList(), listOf(saved), sideQuestions = true)
        assertTrue(listed.none { it is SlashSuggestion.App && it.name == "/btw" })
        assertTrue(listed.any { it is SlashSuggestion.Saved })
    }

    @Test
    fun `mid-turn, a side question keeps the send action whatever the send setting`() {
        assertEquals(RunningSendAction.NONE, runningSendAction("interrupt", forcesQueue = false, sideQuestion = false))
        assertEquals(RunningSendAction.QUEUE, runningSendAction("queue", forcesQueue = false, sideQuestion = false))
        assertEquals(RunningSendAction.QUEUE, runningSendAction("interrupt", forcesQueue = true, sideQuestion = false))
        // Neither interrupting nor queued, so it is not marked Queued either.
        assertEquals(RunningSendAction.SIDE_QUESTION, runningSendAction("interrupt", forcesQueue = false, sideQuestion = true))
        assertEquals(RunningSendAction.SIDE_QUESTION, runningSendAction("queue", forcesQueue = false, sideQuestion = true))
        assertEquals(RunningSendAction.SIDE_QUESTION, runningSendAction("interrupt", forcesQueue = true, sideQuestion = true))
    }

    @Test
    fun `mid-turn, steer keeps the send action where the runtime can steer and queues elsewhere`() {
        assertEquals(
            RunningSendAction.STEER,
            runningSendAction("steer", forcesQueue = false, sideQuestion = false, supportsSteering = true),
        )
        assertEquals(
            RunningSendAction.QUEUE,
            runningSendAction("steer", forcesQueue = false, sideQuestion = false, supportsSteering = false),
        )
        assertEquals(RunningSendAction.QUEUE, runningSendAction("steer", forcesQueue = true, sideQuestion = false, supportsSteering = true))
        assertEquals(
            RunningSendAction.NONE,
            runningSendAction("interrupt", forcesQueue = false, sideQuestion = false, supportsSteering = true),
        )
    }
}
