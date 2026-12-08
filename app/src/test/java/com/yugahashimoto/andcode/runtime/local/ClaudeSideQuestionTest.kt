package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeSideQuestionTest {
    @Test
    fun `a side question forks the chat's conversation without saving the fork, with no tools`() {
        val arguments = claudeSideQuestionArguments("claude-1", "opus", "what does loadConfig return?")

        assertEquals(listOf("--resume", "claude-1", "--fork-session"), arguments.window("--resume", 3))
        assertTrue("--no-session-persistence" in arguments)
        assertEquals(listOf("--tools", ""), arguments.window("--tools", 2))
        assertTrue("--strict-mcp-config" in arguments)
        assertEquals(listOf("--model", "opus"), arguments.window("--model", 2))
        assertEquals(listOf("--append-system-prompt", SIDE_QUESTION_PROMPT), arguments.window("--append-system-prompt", 2))
        // Last, after the end of the options.
        assertEquals(listOf("--", "what does loadConfig return?"), arguments.takeLast(2))
    }

    @Test
    fun `a question that starts with a dash is still the question`() {
        val arguments = claudeSideQuestionArguments("claude-1", null, "-v means verbose?")

        assertEquals(listOf("--", "-v means verbose?"), arguments.takeLast(2))
    }

    @Test
    fun `a chat that never ran is asked fresh, and no model leaves the CLI's own`() {
        val arguments = claudeSideQuestionArguments(null, null, "hi")

        assertFalse("--resume" in arguments)
        assertFalse("--fork-session" in arguments)
        assertFalse("--model" in arguments)
        assertTrue("--no-session-persistence" in arguments)
    }

    private fun List<String>.window(
        first: String,
        size: Int,
    ): List<String> = drop(indexOf(first)).take(size)
}
