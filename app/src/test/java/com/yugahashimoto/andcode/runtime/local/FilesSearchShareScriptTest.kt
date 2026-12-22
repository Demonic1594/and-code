package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Which results the search tools show where a reply has no room for all: the first hundred by path were often those of
 * one file in the first folder, and the files that matter never showed.
 */
class FilesSearchShareScriptTest : FilesScriptProject() {
    @Test
    fun `a search with more matches than it shows takes some of each file, source code first`() {
        writeFiles()

        for (path in listOf(System.getenv("PATH"), folder.newFolder("none").path)) {
            val reply = tool(SEARCH, """{"pattern": "needle", "max_results": 20}""", mapOf("PATH" to path))
            val lines = reply.lines()

            assertEquals("95 match(es) in 6 file(s), first 20 shown (at most 5 a file, source code first)", lines[0])
            assertEquals(
                listOf("app/a.kt (40 matches)", SHORT, "app/src/test/ATest.kt (12 matches)") +
                    listOf("README.md (20 matches)", "docs/z.md (15 matches)"),
                lines.filter { it.startsWith("a") || it.startsWith("R") || it.startsWith("d") },
            )
        }
    }

    @Test
    fun `a file named after the word that is searched for comes first`() {
        writeFiles()
        write("app/zz/Needle.kt", "class Needle")

        val shown = tool(SEARCH, """{"pattern": "needle", "max_results": 8}""").lines().filter { it.endsWith(".kt") }
        val listed = tool(SEARCH, """{"pattern": "needle", "output": "files", "max_results": 2}""")

        assertEquals("app/zz/Needle.kt", shown.first())
        assertEquals("96 match(es) in 7 file(s), first 2 listed, source code first\napp/zz/Needle.kt\napp/a.kt", listed)
    }

    @Test
    fun `one file has the whole reply, with the lines around its matches`() {
        write("one.txt", List(60) { if (it % 3 == 0) "needle $it" else "line $it" }.joinToString("\n"))

        val lines = tool(SEARCH, """{"pattern": "needle", "max_results": 7, "context": 1}""").lines()

        assertEquals("20 match(es) in 1 file(s), first 7 shown", lines[0])
        assertEquals("one.txt (20 matches)", lines[1])
        assertEquals("  19: needle 18", lines[lines.size - 2])
        assertEquals("  20- line 19", lines.last())
    }

    @Test
    fun `what fits is shown whole and in the order of the paths`() {
        writeFiles()

        val reply = tool(SEARCH, """{"pattern": "needle", "max_results": 95}""")

        assertTrue(reply, reply.startsWith("95 match(es) in 6 file(s)\nREADME.md\n  1: needle"))
        assertFalse(reply, "matches)" in reply)
    }

    @Test
    fun `files_find lists source code first when it cannot list all`() {
        writeFiles()

        val reply = tool("files_find", """{"path": ".", "extension": ["md", "kt"], "max_results": 4}""").lines()

        assertTrue(reply[0], reply[0].endsWith(", first 4 shown, source code first"))
        assertEquals(listOf("app/a.kt", SHORT), reply.subList(1, 3).map { it.substringBefore("  ") })
        assertFalse(reply.joinToString(), reply.any { it.startsWith("README.md") || it.startsWith("docs") })
    }

    @Test
    fun `a structural search shares its room between the files too`() {
        val bin = folder.newFolder("ast")
        val row = "'{\"file\": \"%s\", \"range\": {\"start\": {\"line\": %d}}, \"text\": \"log(x)\"}\\n'"
        File(bin, "ast-grep").apply {
            writeText("#!/bin/sh\nfor f in docs/a.kt lib/b.kt; do for n in 1 2 3 4 5 6 7 8; do printf $row \"\$f\" \"\$n\"; done; done\n")
            setExecutable(true)
        }

        val reply =
            tool(
                "files_structural_search",
                """{"pattern": "log($A)", "language": "kotlin", "max_results": 12}""",
                mapOf("PATH" to "${bin.path}:${System.getenv("PATH")}"),
            ).lines()

        assertEquals("16 match(es), first 12 shown (at most 6 a file, source code first)", reply[0])
        assertEquals(mapOf("docs/a.kt" to 6, "lib/b.kt" to 6), reply.drop(1).groupingBy { it.substringBefore(":") }.eachCount())
    }

    private fun writeFiles() {
        write("app/a.kt", needles(40))
        write(SHORT, needles(3))
        write("app/src/test/ATest.kt", needles(12))
        write("README.md", needles(20))
        write("docs/z.md", needles(15))
        write("yarn.lock", needles(5))
    }

    private fun needles(count: Int) = List(count) { "needle" }.joinToString("\n")

    private companion object {
        const val SEARCH = "files_search"
        const val SHORT = "app/b.kt"
        const val A = "\$A"
    }
}
