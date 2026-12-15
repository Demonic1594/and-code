package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * What an agent relies on before it has made a successful call: the protocol answers a ping, the schema
 * describes every argument a call needs, a name may be written `Class.method`, and a reply that was cut,
 * refused or invalid says so in a way the agent can see. Found by driving the server as an agent does,
 * over MCP stdio against a fixture of every language it knows. Skipped where python3 is missing.
 */
class FilesContractScriptTest : FilesScriptProject() {
    @Test
    fun `ping is answered, and every argument a call needs is described`() {
        val reply =
            python(
                "import json",
                "print(json.dumps(m.handle({'jsonrpc': '2.0', 'id': 7, 'method': 'ping'})))",
                "tools = m.handle({'jsonrpc': '2.0', 'id': 8, 'method': 'tools/list'})['result']['tools']",
                "schema = lambda t: t['inputSchema']",
                "blank = [t['name'] + '.' + name for t in tools for name in schema(t).get('required', [])",
                "    if not schema(t)['properties'][name].get('description')]",
                "print(len(tools), sorted(set(blank)))",
            )

        // A client pings to learn whether a server lives; "method not found" reads as a dead one.
        assertEquals("{\"jsonrpc\": \"2.0\", \"id\": 7, \"result\": {}}\n25 []", reply)
    }

    @Test
    fun `find_symbol takes a Class-dot-method name and, with exact false, any symbol containing the name in any case`() {
        val qualified = tool("files_find_symbol", """{"name": "Report.render"}""")
        assertTrue(qualified, qualified.startsWith("1 definition(s) of 'Report.render'"))
        assertTrue(qualified, qualified.contains("src/demo/Report.kt:4: method render in Report"))

        // Not a prefix and not the name's case: the files looked at used to be found case-sensitively,
        // so a match the comparison allowed never reached it.
        val cased = tool("files_find_symbol", """{"name": "EPORT", "exact": false}""")
        assertTrue(cased, cased.startsWith("1 definition(s) of 'EPORT'"))
        assertTrue(cased, cased.contains("src/demo/Report.kt:3: class Report"))
    }

    @Test
    fun `find_symbol sees tracked files a gitignore matches and ignores ripgrep's own ignore files`() {
        assumeTrue("needs git", starts("git", "--version"))
        write(".gitignore", "gen/")
        write(".ignore", "src/")
        write("gen/Made.kt", "package gen", "", "class Made")
        val git = listOf("git", "-c", "user.name=t", "-c", "user.email=t@t")
        val commands = listOf(listOf("init", "-q"), listOf("add", "-A"), listOf("add", "-f", "gen/Made.kt"), listOf("commit", "-qm", "x"))
        for (command in commands) {
            check(ProcessBuilder(git + command).directory(project).start().waitFor() == 0) { command.toString() }
        }
        assertTrue(tool("files_find_symbol", """{"name": "Made"}""").contains("gen/Made.kt:3: class Made"))
        assertTrue(tool("files_find_symbol", """{"name": "Report"}""").contains("src/demo/Report.kt:3: class Report"))
    }

    @Test
    fun `a reply cut to its budget counts the lines it kept, not the ones there were`() {
        write("big.txt", *Array(300) { "line $it ${"x".repeat(60)}" })

        val cut =
            tool("files_search", """{"pattern": "line", "path": "big.txt", "max_results": 200, "max_chars": 1500, "output": "content"}""")
        var results = 0
        cut.lines().forEach {
            if (it.startsWith("  ") && it.contains(": line ")) results++
        }

        assertTrue(cut, cut.contains("cut at 1500 characters"))
        assertTrue(cut, cut.lines()[0].endsWith(", first $results shown"))
    }

    @Test
    fun `a slice set where nothing could be read is an error result`() {
        val refused = callTool("files_read_slices", """{"slices": ["missing.kt:3"]}""")
        assertTrue(refused, refused.startsWith("ERROR ") && refused.contains("missing.kt: no such file or directory"))

        // Next to a slice that was read, the refused one is a note in the reply.
        val mixed = tool("files_read_slices", """{"slices": ["src/demo/Report.kt:1", "missing.kt:3"]}""")
        assertTrue(mixed, mixed.contains("package demo") && mixed.contains("missing.kt: no such file or directory"))
    }

    @Test
    fun `a dry run of edits that would all be refused does not ask for the call that applies them`() {
        val preview =
            tool(
                "files_edit",
                """{"edits": [{"path": "${folder.root.canonicalPath}/outside.txt", "old_text": "", "new_text": "x"}], "dry_run": true}""",
            )

        assertTrue(preview, preview.contains("every change would be refused, so there is nothing to apply"))
        assertFalse(preview, preview.contains("Call again"))
        assertFalse(File(folder.root, "outside.txt").exists())
    }

    @Test
    fun `an ast-grep pattern that does not parse is an error, not an empty search`() {
        assumeTrue("needs ast-grep", starts("ast-grep", "--version"))
        assertEquals(
            "1 match(es)\nsrc/demo/Main.kt:10: println(report.render(1))",
            tool("files_structural_search", """{"pattern": "println(report.render(${'$'}${'$'}${'$'}))", "language": "kotlin"}"""),
        )

        val reply = callTool("files_structural_search", """{"pattern": "def ($$$ broken syntax", "language": "python"}""")

        assertTrue(reply, reply.startsWith("ERROR ") && reply.contains("cannot parse"))
    }

    @Test
    fun `a rewrite with an unnamed triple-dollar is refused, a named one is expanded`() {
        // Refused before ast-grep runs: an unnamed one would be written into the file as it is.
        val unnamed =
            callTool(
                "files_structural_replace",
                """{"pattern": "println(${'$'}${'$'}${'$'})", "rewrite": "log(${'$'}${'$'}${'$'})", "language": "kotlin"}""",
            )
        assertTrue(unnamed, unnamed.startsWith("ERROR ") && unnamed.contains("${'$'}${'$'}${'$'}ARGS"))

        assumeTrue("needs ast-grep", starts("ast-grep", "--version"))
        val named =
            tool(
                "files_structural_replace",
                """{"pattern": "println(${'$'}${'$'}${'$'}ARGS)", "rewrite": "log(${'$'}${'$'}${'$'}ARGS)", "language": "kotlin"}""",
            )
        assertTrue(named, named.contains("+    log(report.render(1))"))
    }
}
