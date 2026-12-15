package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ToolClassRulesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `an allowed kind is saved for the hook and survives a restart`() {
        val rules = ToolClassRules(folder.root)

        rules.set(ToolClassRules.Kind.READING, allow = true)

        assertEquals("""{"allow":["read"]}""", File(folder.root, ToolClassRules.FILE_NAME).readText())
        assertEquals(setOf(ToolClassRules.Kind.READING), ToolClassRules(folder.root).allowed.value)
    }

    @Test
    fun `turning the last kind off removes the file the hook reads`() {
        val rules = ToolClassRules(folder.root)
        rules.set(ToolClassRules.Kind.EDITING, allow = true)

        rules.set(ToolClassRules.Kind.EDITING, allow = false)

        assertFalse(File(folder.root, ToolClassRules.FILE_NAME).exists())
        assertTrue(rules.allowed.value.isEmpty())
    }

    @Test
    fun `a file that cannot be removed fails rather than showing off while still allowing`() {
        val rules = ToolClassRules(folder.root)
        rules.set(ToolClassRules.Kind.READING, allow = true)
        // A directory in the way of the delete stands for a file that will not go.
        val file = File(folder.root, ToolClassRules.FILE_NAME)
        file.delete()
        file.mkdir()
        File(file, "child").writeText("x")

        val failed = runCatching { rules.set(ToolClassRules.Kind.READING, allow = false) }.isFailure

        assertTrue(failed)
        assertEquals(setOf(ToolClassRules.Kind.READING), rules.allowed.value)
    }

    @Test
    fun `the hook knows the same tools for each kind as the app`() {
        // A long pattern list goes on over lines ending in a backslash; joined, each case is one line.
        val hook = File("src/main/assets/scripts/and-code-claude-permission-hook.sh").readText().replace(Regex("""\\\n\s*"""), "")
        ToolClassRules.Kind.entries.forEach { kind ->
            val tools =
                Regex("""^\s*([A-Za-z0-9_|-]+)\) TOOL_KIND="${kind.key}" ;;""", RegexOption.MULTILINE)
                    .findAll(hook)
                    .flatMap { it.groupValues[1].split('|') }
                    .toSet()
            assertEquals(kind.name, kind.tools, tools)
        }
        assertTrue(ToolClassRules.Kind.READING.tools.containsAll(AndCodeReadTools.CLAUDE_TOOL_NAMES))
        // The tools the hook keeps out of reading while language servers are on: a pattern list of its own.
        val languageServerCase =
            Regex("""^\s*((?:mcp__and-code-files__[a-z_]+\|?)+)\)\s*$""", RegexOption.MULTILINE).findAll(hook).toList()
        assertEquals(1, languageServerCase.size)
        assertEquals(
            AndCodeReadTools.LANGUAGE_SERVER_TOOLS.map { "mcp__and-code-files__$it" }.toSet(),
            languageServerCase.single().groupValues[1].split('|').toSet(),
        )
    }

    @Test
    fun `an unreadable file allows nothing`() {
        File(folder.root, ToolClassRules.FILE_NAME).writeText("not json")

        assertTrue(ToolClassRules(folder.root).allowed.value.isEmpty())
    }
}
