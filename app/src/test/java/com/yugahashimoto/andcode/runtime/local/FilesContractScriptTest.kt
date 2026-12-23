package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * What an agent relies on before it has made a successful call: the protocol answers a ping, the schema
 * describes every argument a call needs, a name may be written `Class.method` wherever one is taken, and
 * a reply that was cut, refused or invalid says so in a way the agent can see. Found by driving the
 * server as an agent does, over MCP stdio against a fixture of every language it knows. Skipped where
 * python3 is missing.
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
    fun `the tool list stays within its size, and every tool the skill names is there`() {
        val listed =
            python(
                "import json",
                "tools = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list'})['result']['tools']",
                "print(len(json.dumps(tools, separators=(',', ':'), ensure_ascii=False)), *(t['name'] for t in tools))",
            ).split(" ")
        val skill = File(script.parentFile?.parentFile, "$AGENT_SKILLS_ASSET_DIR/andcode-files/SKILL.md").readText()
        val named = Regex("""\bfiles_[a-z_]+""").findAll(skill).map { it.value }.toSet()

        // An agent gets the list with every request it makes: what a tool needs said only once belongs in the skill.
        assertTrue("the tool list has ${listed.first()} characters", listed.first().toInt() <= MAX_TOOL_LIST)
        assertEquals(emptySet<String>(), named - listed.drop(1).toSet())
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

        // A package's folders may qualify the class, as the call graph reads them.
        val packaged = tool("files_find_symbol", """{"name": "demo.Report.render"}""")

        assertTrue(packaged, packaged.startsWith("1 definition(s) of 'demo.Report.render'"))

        // A module's path may qualify a top-level function, as Python writes it.
        write("tools/report.py", "def render(rows):", "    return rows")

        val byModule = tool("files_find_symbol", """{"name": "tools.report.render"}""")

        assertTrue(byModule, byModule.startsWith("1 definition(s) of 'tools.report.render'"))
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

    @Test
    fun `find_references takes a qualified name and says which definition each use is or calls`() {
        write(
            "src/demo/More.kt",
            "package demo",
            "",
            "class Helper {",
            "    fun render(): String = \"helper\"",
            "}",
            "",
            "fun draw(other: Other) {",
            "    println(other.render())",
            "}",
        )

        // A use is written report.render(1), never Report.render: matching the whole name found none. Read by the
        // line patterns, as every host without tree-sitter reads it; the tree's answer is in
        // FilesSyntaxReferencesScriptTest.
        val reply = tool("files_find_references", """{"name": "Report.render"}""", mapOf("ANDCODE_SYNTAX" to "off"))

        assertTrue(reply, reply.startsWith("7 use(s) of 'render' (asked as Report.render) in 3 file(s)"))
        assertTrue(reply, reply.contains("  4: [definition] fun render(x: Int): String {"))
        assertTrue(reply, reply.contains("[definition of Other.render] fun render(): String = \"other\""))
        assertTrue(reply, reply.contains("[definition of Helper.render]"))
        assertTrue(reply, reply.contains("println(report.render(1))  — calls Report.render"))
        assertTrue(reply, reply.contains("println(Other().render())  — calls Other.render"))
        assertTrue(reply, reply.contains("println(other.render())  — calls Other.render"))
        assertTrue(reply, reply.contains("name matches, comments and strings included"))

        val unknown = tool("files_find_references", """{"name": "Nowhere.render"}""")

        assertTrue(unknown, unknown.contains("The symbol index has no definition of 'Nowhere.render'; every use of 'render' is listed."))
    }

    @Test
    fun `impact names the uses of another symbol with the name as possible callers when asked for any confidence`() {
        write(
            "src/demo/More.kt",
            "package demo",
            "",
            "class Helper {",
            "    fun render(): String = \"helper\"",
            "}",
            "",
            "fun draw(other: Other) {",
            "    println(other.render())",
            "}",
        )

        val likely = tool("files_impact", """{"symbol": "Report.render"}""")

        assertTrue(likely, likely.contains("Left out: 2 use(s) below min_confidence."))

        val possible = tool("files_impact", """{"symbol": "Report.render", "min_confidence": "possible"}""")

        assertTrue(possible, possible.contains("8 possible: draw — println(other.render())"))
    }

    @Test
    fun `a Python file that does not parse says so, and the outline keeps to max_chars`() {
        write("broken.py", "def good():", "    return 1", "", "def broken(:", "    pass")

        val outline = tool("files_outline", """{"path": "broken.py"}""")

        assertTrue(outline, outline.startsWith("broken.py (2 symbols); python syntax error at line 4: symbols read by line pattern"))
        assertTrue(outline, outline.contains("function broken  [4-5]  def broken(:"))
        assertTrue(
            tool(
                "files_project_map",
                """{"path": "."}""",
            ).contains("broken.py (python syntax error at line 4: symbols read by line pattern"),
        )

        write("many.py", *Array(40) { "def function_number_$it(argument_one, argument_two):\n    return argument_one + argument_two\n" })
        val cut = tool("files_outline", """{"path": "many.py", "max_chars": 500}""")

        assertTrue(cut, cut.endsWith("… cut at 500 characters; narrow the path or raise max_chars"))
        assertTrue(cut, cut.lines().size < 12)
        assertFalse(tool("files_outline", """{"path": "many.py", "max_chars": 5000}""").contains("cut at"))
    }

    @Test
    fun `the profile says its file count is of tracked and new files alike`() {
        assertTrue(tool("files_repo_profile", "{}").contains("Files: 2 (tracked and new, not ignored);"))

        write("notes.txt", "untracked or not, a file")

        assertTrue(tool("files_repo_profile", "{}").contains("Files: 3 (tracked and new, not ignored);"))
    }

    companion object {
        /** Characters of the compact JSON of all tools; a tool that needs more says so here. */
        private const val MAX_TOOL_LIST = 33_000
    }
}
