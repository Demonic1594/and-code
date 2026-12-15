package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudePermissionModeTest {
    @Test
    fun `accept edits pre-approves bash so common commands keep working, and AndCode's reading tools`() {
        assertEquals(listOf("Bash") + AndCodeReadTools.CLAUDE_TOOL_NAMES, ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        assertTrue("${FILES}files_search" in ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        assertTrue("${FILES}files_find_references" in ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        assertTrue("${RUN}run_logs" in ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        // Nothing that changes files, runs a command or starts a process.
        listOf("files_edit", "files_lint", "files_run_tests", "files_repo_note").forEach {
            assertFalse(it, filesTool(it) in ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        }
        listOf("run_shell", "run_start", "run_stop").forEach {
            assertFalse(it, runTool(it) in ClaudePermissionMode.ACCEPT_EDITS.allowedTools)
        }
    }

    @Test
    fun `AndCode's reading tools are the files and run servers' read-only ones, under Claude Code's names`() {
        assertEquals(
            CodexMcp.SIDE_QUESTION_FILES_TOOLS.map { filesTool(it) } +
                listOf("${RUN}run_environment", "${RUN}run_list", "${RUN}run_logs"),
            AndCodeReadTools.CLAUDE_TOOL_NAMES,
        )
        assertTrue(CodexMcp.SIDE_QUESTION_FILES_TOOLS.containsAll(AndCodeReadTools.LANGUAGE_SERVER_TOOLS))
    }

    @Test
    fun `ask mode uses default CLI permission mode and needs the bridge`() {
        assertEquals("default", ClaudePermissionMode.ASK.cliValue)
        assertTrue(ClaudePermissionMode.ASK.requiresBridge)
        assertTrue(ClaudePermissionMode.ASK.allowedTools.isEmpty())
    }

    @Test
    fun `plan approves only AndCode's reading tools that never run the project's code`() {
        val plan = ClaudePermissionMode.PLAN.allowedTools
        assertEquals(AndCodeReadTools.CLAUDE_TOOL_NAMES_WITHOUT_LANGUAGE_SERVERS, plan)
        assertTrue("${FILES}files_search" in plan)
        assertTrue("${FILES}files_read_symbol" in plan)
        // These can start a language server installed in the project once the user turns them on.
        AndCodeReadTools.LANGUAGE_SERVER_TOOLS.forEach { assertFalse(it, filesTool(it) in plan) }
        assertFalse("Bash" in plan)
        assertEquals(AndCodeReadTools.CLAUDE_TOOL_NAMES.size - AndCodeReadTools.LANGUAGE_SERVER_TOOLS.size, plan.size)
    }

    @Test
    fun `full access needs no allow list`() {
        assertTrue(ClaudePermissionMode.FULL_ACCESS.allowedTools.isEmpty())
        assertEquals("bypassPermissions", ClaudePermissionMode.FULL_ACCESS.cliValue)
    }

    @Test
    fun `an unknown stored value falls back to the default`() {
        assertEquals(ClaudePermissionMode.DEFAULT, ClaudePermissionMode.fromCliValue("nonsense"))
        assertEquals(ClaudePermissionMode.DEFAULT, ClaudePermissionMode.fromCliValue(null))
        assertEquals(ClaudePermissionMode.PLAN, ClaudePermissionMode.fromCliValue("plan"))
        assertEquals(ClaudePermissionMode.ASK, ClaudePermissionMode.fromCliValue("default"))
    }

    @Test
    fun `default remains accept edits until ask is opted in`() {
        assertEquals(ClaudePermissionMode.ACCEPT_EDITS, ClaudePermissionMode.DEFAULT)
    }

    private companion object {
        const val FILES = "mcp__and-code-files__"
        const val RUN = "mcp__and-code-run__"

        fun filesTool(tool: String) = FILES + tool

        fun runTool(tool: String) = RUN + tool
    }
}
