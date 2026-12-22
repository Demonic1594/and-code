package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** What files_search reads of ripgrep's output, for patterns that match a few lines and for ones that match most. */
class FilesSearchScriptTest : FilesScriptProject() {
    @Test
    fun `a long line is shown around its match, the same without ripgrep`() {
        write("long.txt", "é".repeat(1000) + " needle " + "y".repeat(1000), "a needle " + "z".repeat(1000))

        for (path in listOf(System.getenv("PATH"), folder.newFolder("none").path)) {
            val lines = tool(SEARCH, """{"pattern": "needle"}""", mapOf("PATH" to path)).lines()

            assertEquals("2 match(es) in 1 file(s)", lines[0])
            assertTrue(lines[2], lines[2].startsWith("  1: …ééé") && " needle yyy" in lines[2])
            assertTrue(lines[3], lines[3].startsWith("  2: a needle zzz"))
            assertTrue(lines.drop(2).all { it.length <= "  1: ".length + 300 })
        }
    }

    @Test
    fun `a pattern that matches more lines than are kept gives the same reply`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        for (file in listOf("b/two.txt", "a/one.txt", "c.md")) write(file, (1..40).joinToString("\n") { "row $it\n}" })
        val both =
            python(
                "import json",
                "broad, runs = m._broad_search, []",
                "m._broad_search = lambda *args: runs.append(1) or broad(*args)",
                "def search(rows, **more):",
                "    m.SEARCH_ROWS = rows",
                "    params = {'name': 'files_search', 'arguments': more}",
                "    request = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params}",
                "    return m.handle(request)['result']['content'][0]['text']",
                "asked = [",
                "    dict(pattern='row'), dict(pattern='row', output='files'), dict(pattern='row', output='count'),",
                "    dict(pattern='row', max_results=50), dict(pattern='row \\\\d*5', context=1, max_results=3),",
                "    dict(pattern='row', max_chars=300), dict(pattern='row', glob=['*.md', '!a/*'], output='count'),",
                "    dict(pattern='row', path='c.md'), dict(pattern='row [0-9]+\\\\n', multiline=True, output='count'),",
                // Matches that touch are one block of lines, in the count as well: too few here to be a broad search.
                "    dict(pattern='row.*\\\\n\\\\}\\\\n', multiline=True, output='count'),",
                "]",
                "few = [search(10, **args) for args in asked]",
                "ran = len(runs)",
                "print(json.dumps([few == [search(5000, **args) for args in asked], ran, len(runs), few[2]]))",
            )

        assertEquals("""[true, 9, 9, "120 match(es) in 3 file(s)\na/one.txt: 40\nb/two.txt: 40\nc.md: 40"]""", both)
    }

    @Test
    fun `a cut reply is never longer than asked for`() {
        write("many.txt", List(120) { "row" }.joinToString("\n"))

        val replies = (250..270).associateWith { tool(SEARCH, """{"pattern": "row", "max_chars": $it}""") }

        assertEquals(emptyMap<Int, String>(), replies.filter { (budget, reply) -> reply.length > budget || ", first " !in reply })
    }

    @Test
    fun `ripgrep is stopped once it has written more than a reply can hold`() {
        // Its matches have no end: only a search that stops it answers.
        val path =
            ripgrep(
                "#!/usr/bin/env python3",
                "import itertools, json, sys",
                "if '--json' not in sys.argv:",
                "    print('a.txt', '7' if '--count' in sys.argv else '', sep='\\0')",
                "    sys.exit()",
                "for line in itertools.count(1):",
                "    data = {'path': {'text': 'a.txt'}, 'lines': {'text': 'needle\\n'}, 'line_number': line, 'submatches': []}",
                "    print(json.dumps({'type': 'match', 'data': data}))",
            )

        val reply = tool(SEARCH, """{"pattern": "needle", "max_results": 2}""", mapOf("PATH" to path))

        assertEquals("7 match(es) in 1 file(s), first 2 shown\na.txt\n  1: needle\n  2: needle", reply)
    }

    @Test
    fun `a ripgrep that cannot be started leaves the search to the server`() {
        val path = ripgrep("#!/no/such/program")

        val reply = tool(SEARCH, """{"pattern": "class \\w+", "output": "count"}""", mapOf("PATH" to path))

        assertEquals("2 match(es) in 2 file(s)\nsrc/demo/Main.kt: 1\nsrc/demo/Report.kt: 1", reply)
    }

    @Test
    fun `what comes before a NUL byte far into a file is counted, and so is text that is not UTF-8`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        File(project, "late.log").writeText("hit\n".repeat(100_000) + "\u0000\n")
        File(project, "latin.txt").writeBytes("un caf\u00e9, hit\n".toByteArray(Charsets.ISO_8859_1))

        assertEquals(
            "100001 match(es) in 2 file(s)\nlate.log: 100000\nlatin.txt: 1",
            tool(SEARCH, """{"pattern": "hit", "output": "count"}"""),
        )
        assertTrue(tool(SEARCH, """{"pattern": "caf"}""").endsWith("latin.txt\n  1: un caf\uFFFD, hit"))
    }

    /** A PATH on which `rg` is a program of [lines], before what the host has. */
    private fun ripgrep(vararg lines: String): String {
        val bin = folder.newFolder("bin")
        File(bin, "rg").apply {
            writeText(lines.joinToString("\n", postfix = "\n"))
            setExecutable(true)
        }
        return "${bin.absolutePath}:${System.getenv("PATH")}"
    }

    private companion object {
        const val SEARCH = "files_search"
    }
}
