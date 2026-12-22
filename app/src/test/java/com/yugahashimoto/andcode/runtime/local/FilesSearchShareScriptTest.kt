package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
    fun `a match of several lines has the lines after its last one with it`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        write("a.kt", "zero", "fun a(", "  x,", ") {", "after 1", "after 2", "after 3", "", "", "fun a(y)")

        val all = tool(SEARCH, """{"pattern": "fun a\\([^)]*\\)", "multiline": true, "context": 2}""")
        val first = tool(SEARCH, """{"pattern": "fun a\\([^)]*\\)", "multiline": true, "context": 2, "max_results": 1}""")

        assertTrue(all, all.contains("  5- after 1\n  6- after 2\n  --\n  8- \n  9- \n  10: fun a(y)"))
        assertTrue(first, first.endsWith("  5- after 1\n  6- after 2"))
    }

    @Test
    fun `what a tool wrote comes last, whatever its name`() {
        write("lib/needle.min.js", needles(9))
        write(SOURCE, needles(3))

        val shown = tool(SEARCH, """{"pattern": "needle", "max_results": 5}""").lines()
        val listed = tool(SEARCH, """{"pattern": "needle", "output": "files", "max_results": 1}""").lines()

        assertEquals(SOURCE, shown[1])
        assertEquals(SOURCE, listed[1])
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
        val even = structural(12, "docs/a.kt" to 8, "lib/b.kt" to 8)
        val uneven = structural(30, "a.kt" to 40, "b.kt" to 9, "c.kt" to 3, "d.kt" to 12, "e.kt" to 7)

        assertEquals("16 match(es), first 12 shown (at most 6 a file, source code first)", even[0])
        assertEquals(mapOf("docs/a.kt" to 6, "lib/b.kt" to 6), even.drop(1).groupingBy { it.substringBefore(":") }.eachCount())
        // No share fills the 30 lines: the first line says how many there are.
        assertEquals("71 match(es), first ${uneven.size - 1} shown (at most 6 a file, source code first)", uneven[0])
    }

    /** The reply's lines to a structural search for [most] results, whose program finds so many in each of [files]. */
    private fun structural(
        most: Int,
        vararg files: Pair<String, Int>,
    ): List<String> {
        val bin = folder.newFolder()
        val rows =
            files.flatMap { (file, count) ->
                List(count) { """{"file": "$file", "range": {"start": {"line": $it}}, "text": "log(x)"}""" }
            }
        File(bin, "rows").writeText(rows.joinToString("\n", postfix = "\n"))
        File(bin, "ast-grep").apply {
            writeText("#!/bin/sh\ncat '${bin.path}/rows'\n")
            setExecutable(true)
        }
        return tool(
            "files_structural_search",
            """{"pattern": "log($A)", "language": "kotlin", "max_results": $most}""",
            mapOf("PATH" to "${bin.path}:${System.getenv("PATH")}"),
        ).lines()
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
        const val SOURCE = "src/b.kt"
        const val A = "\$A"
    }
}
