package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The editing tools (`andcode-files-edit.py`) the `and-code-files` MCP server loads, run under the
 * host's python3: batch edits with loose matching, the rename across files that leans on the call
 * graph, and ast-grep rewrites where ast-grep is installed. How `files_apply_patch` treats a file's
 * text is in FilesPatchScriptTest. Every tool writes all of its files or none.
 */
class FilesEditScriptTest : FilesScriptProject() {
    @Test
    fun `edits in several files are applied together, matching loosely and re-indenting`() {
        val reply =
            tool(
                "files_edit",
                """{"edits": [
                    {"path": "src/demo/Report.kt", "old_text": "fun render(x: Int): String {\n  return \"r${'$'}x\"\n}",
                     "new_text": "fun render(x: Int): String {\n  val y = x * 2\n  return \"r${'$'}y\"\n}"},
                    {"path": "src/demo/Main.kt", "old_text": "Other().render()", "new_text": "Other().render().uppercase()"},
                    {"path": "src/demo/New.kt", "old_text": "", "new_text": "package demo\n"}
                ]}""",
            )

        assertTrue(reply, reply.startsWith("3 edit(s) applied."))
        assertTrue(reply, reply.contains("old_text matched by trimmed lines at line 4"))
        assertEquals(
            listOf("    fun render(x: Int): String {", "        val y = x * 2", "        return \"r\$y\"", "    }"),
            read("src/demo/Report.kt").lines().subList(3, 7),
        )
        assertTrue(read("src/demo/Main.kt").contains("Other().render().uppercase()"))
        assertEquals("package demo\n", read("src/demo/New.kt"))
        assertTrue(reply, reply.contains("+++ b/src/demo/New.kt"))
    }

    @Test
    fun `one failing edit leaves every file as it was, and a dry run writes nothing`() {
        val before = read("src/demo/Main.kt")

        val failed =
            callTool(
                "files_edit",
                """{"edits": [
                    {"path": "src/demo/Main.kt", "old_text": "val report", "new_text": "val summary"},
                    {"path": "src/demo/Report.kt", "old_text": "return \"nothing like this\"", "new_text": "x"}
                ]}""",
            )
        val ambiguous = callTool("files_edit", """{"edits": [{"path": "src/demo/Main.kt", "old_text": "println", "new_text": "print"}]}""")
        val preview =
            tool(
                "files_edit",
                """{"edits": [{"path": "src/demo/Main.kt", "old_text": "println", "new_text": "print", "replace_all": true}],
                    "dry_run": true}""",
            )

        assertTrue(failed, failed.startsWith("ERROR edit 2 of 2 failed, nothing was written."))
        assertTrue(ambiguous, ambiguous.contains("old_text matches 2 places"))
        assertTrue(preview, preview.contains("Preview only, nothing written."))
        assertTrue(preview, preview.contains("+    print(Other().render())"))
        assertEquals(before, read("src/demo/Main.kt"))
    }

    @Test
    fun `a write that fails part way puts back the files already written`() {
        val report = read("src/demo/Report.kt")
        val main = read("src/demo/Main.kt")

        val reply =
            python(
                "import json, os",
                "real = os.replace",
                "def flaky(source, target):",
                "    if str(target).endswith('Report.kt') and not failed:",
                "        failed.append(target)",
                "        raise OSError('disk full')",
                "    real(source, target)",
                "failed = []",
                "os.replace = flaky",
                "request = {'name': 'files_edit', 'arguments': {'edits': [",
                "    {'path': 'src/demo/Main.kt', 'old_text': 'val report', 'new_text': 'val summary'},",
                "    {'path': 'src/demo/Report.kt', 'old_text': 'class Report {', 'new_text': 'class Report { // summary'}]}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
            )

        assertTrue(reply, reply.contains("disk full"))
        assertTrue(reply, reply.contains("the 1 file(s) already written were restored"))
        assertEquals(main, read("src/demo/Main.kt"))
        assertEquals(report, read("src/demo/Report.kt"))
    }

    @Test
    fun `Windows line endings are kept`() {
        File(project, WINDOWS).writeText("one\r\ntwo\r\nthree\r\n")

        tool("files_edit", """{"edits": [{"path": "crlf.txt", "old_text": "two", "new_text": "2"}]}""")
        tool("files_apply_patch", """{"patch": "--- a/crlf.txt\n+++ b/crlf.txt\n@@ -1,3 +1,3 @@\n one\n 2\n-three\n+3\n"}""")
        assertEquals("one\r\n2\r\n3\r\n", File(project, WINDOWS).readText())

        // A replacement of several lines, written with plain newlines, ends its lines as the file does.
        tool("files_edit", """{"edits": [{"path": "crlf.txt", "old_text": "3", "new_text": "3a\n3b"}]}""")
        assertEquals("one\r\n2\r\n3a\r\n3b\r\n", File(project, WINDOWS).readText())
    }

    @Test
    fun `a several-line old_text that starts partway through a line is found in a Windows file`() {
        File(project, WINDOWS).writeText("one\r\nval x = compute(1)\r\nval y = 2\r\nlog(x, y)\r\n")

        val reply =
            tool(
                "files_edit",
                """{"edits": [{"path": "crlf.txt", "old_text": "x = compute(1)\nval y = 2\nlog(x, y)",
                    "new_text": "x = compute(2)\nval y = 3\nlog(x, y)"}]}""",
            )

        assertEquals("one\r\nval x = compute(2)\r\nval y = 3\r\nlog(x, y)\r\n", read(WINDOWS))
        assertTrue(reply, reply.startsWith("1 edit(s) applied."))
        assertFalse(reply, reply.contains("check the diff"))
    }

    @Test
    fun `a block whose blank lines differ still matches by its first and last lines`() {
        write("src/demo/Blank.kt", "fun blank() {", FIRST, "", SECOND, "}")

        val reply =
            tool(
                "files_edit",
                """{"edits": [{"path": "src/demo/Blank.kt", "old_text": "fun blank() {\n    first()\n    second()\n}",
                    "new_text": "fun blank() {\n    first()\n    second(2)\n}"}]}""",
            )

        assertTrue(reply, reply.contains("old_text matched by first and last lines at line 1; check the diff"))
        assertEquals("fun blank() {\n    first()\n    second(2)\n}\n", read("src/demo/Blank.kt"))
    }

    @Test
    fun `an old_text that starts with a line break takes the whole break of a Windows file`() {
        File(project, WINDOWS).writeText("one\r\nfoo\r\ntwo\r\n")
        File(project, "lf.txt").writeText("one\nfoo\nbar\ntwo\n")

        tool("files_edit", """{"edits": [{"path": "crlf.txt", "old_text": "\nfoo", "new_text": "\nbar"}]}""")
        // The other way round: old_text with Windows line breaks for a file without.
        tool("files_edit", """{"edits": [{"path": "lf.txt", "old_text": "ne\r\nfoo\r\nbar", "new_text": "ne\r\nbar"}]}""")

        assertEquals("one\r\nbar\r\ntwo\r\n", read(WINDOWS))
        assertEquals("one\nbar\ntwo\n", read("lf.txt"))
    }

    @Test
    fun `two blocks that differ from old_text in blank lines alone are named, or both replaced when asked`() {
        write("src/demo/Two.kt", "run {", FIRST, "", SECOND, "}", "run {", "", FIRST, SECOND, "}")
        val edit = """"path": "src/demo/Two.kt", "old_text": "run {\n    first()\n    second()\n}", "new_text": "run()""""

        val refused = callTool("files_edit", """{"edits": [{$edit}]}""")
        assertTrue(refused, refused.startsWith("ERROR edit 1 of 1 failed, nothing was written."))
        assertTrue(refused, refused.contains("2 places"))

        tool("files_edit", """{"edits": [{$edit, "replace_all": true}]}""")
        assertEquals("run()\nrun()\n", read("src/demo/Two.kt"))
    }

    @Test
    fun `a long block that differs far down is shown from there`() {
        val lines = (1..60).map { "    step$it()" }
        File(project, "long.kt").writeText((listOf("fun long() {") + lines + "}").joinToString("\n", postfix = "\n"))
        val old = (listOf("fun long() {") + lines + "}").joinToString("\\n").replace("step52()", "stale()")

        val reply = callTool("files_edit", """{"edits": [{"path": "long.kt", "old_text": "$old", "new_text": "x"}]}""")

        val shown = "Lines 1-62 start and end like old_text but differ inside, first at line 53:\n    ... 22 more\n    23: "
        assertTrue(reply, reply.contains(shown))
        assertTrue(reply, reply.contains("\n    53:     step52()\n"))
    }

    @Test
    fun `a block that holds its own closing line inside is taken whole, and a blank line alone may differ`() {
        write("src/demo/Nested.kt", "    fun outer() {\n        run {\n            work()\n    }\n\n        after()\n    }")
        write("lib.py", "import os", "import sys", "print(os, sys)")

        val nested =
            tool(
                "files_edit",
                """{"edits": [{"path": "src/demo/Nested.kt",
                    "old_text": "    fun outer() {\n        run {\n            work()\n    }\n        after()\n    }",
                    "new_text": "    fun outer() {\n        after()\n    }"}]}""",
            )
        tool("files_edit", """{"edits": [{"path": "lib.py", "old_text": "import os\n\nimport sys", "new_text": "import os, sys"}]}""")

        assertTrue(nested, nested.contains("matched by first and last lines at line 1"))
        assertEquals("    fun outer() {\n        after()\n    }\n", read("src/demo/Nested.kt"))
        assertEquals("import os, sys\nprint(os, sys)\n", read("lib.py"))
    }

    @Test
    fun `an edit that writes back what it matched asks for no write roots`() {
        val reply =
            python(
                "asked = []",
                "m._git_root = lambda path: asked.append(1) or None",
                "m.MODULES['andcode_files_edit']._commit([])",
                "print(asked)",
            )

        assertEquals("[]", reply)
    }

    @Test
    fun `a block that starts and ends like old_text but holds other lines is left as it is`() {
        val block =
            listOf(
                "fun block() {",
                "    step1()",
                "    step2()",
                "    step3()",
                "    step4()",
                "    step5()",
                "    step6()",
                "}",
            )
        val ten = File(project, "src/demo/Ten.kt").apply { writeText(block.joinToString("\n", postfix = "\n")) }
        val stale = File(project, "src/demo/Stale.kt").apply { writeText("fun work() {\n    do_b()\n    keep()\n}\n") }
        val before = listOf(ten.readText(), stale.readText())

        // old_text lists some of the lines between its first and last: taking the block would delete the rest.
        val listed =
            callTool(
                "files_edit",
                """{"edits": [{"path": "src/demo/Ten.kt", "old_text": "fun block() {\n    step1()\n    step3()\n    step5()\n}",
                    "new_text": "fun block() {\n    done()\n}"}]}""",
            )
        // A line of the block has changed since it was read: new_text, which keeps the old one, would write it back.
        val changed =
            callTool(
                "files_edit",
                """{"edits": [{"path": "src/demo/Stale.kt", "old_text": "fun work() {\n    do_a()\n    keep()\n}",
                    "new_text": "fun work() {\n    do_a()\n    keep()\n    extra()\n}"}]}""",
            )

        assertTrue(listed, listed.startsWith("ERROR edit 1 of 1 failed, nothing was written."))
        val numbered = block.indices.joinToString("") { "\n    ${it + 1}: ${block[it]}" }
        assertTrue(listed, listed.endsWith("Lines 1-8 start and end like old_text but differ inside:$numbered"))
        val staleBlock = "Lines 1-4 start and end like old_text but differ inside:\n    1: fun work() {\n    2:     do_b()"
        assertTrue(changed, changed.contains(staleBlock))
        assertEquals(before, listOf(ten.readText(), stale.readText()))
    }

    @Test
    fun `the block shown is the one meant among many of one shape, wherever in the file it is`() {
        val item = { id: Int, size: Int -> "  {\n    \"id\": $id,\n    \"tags\": [\n      \"a\"\n    ],\n    \"size\": $size\n  }," }
        File(project, "items.json").writeText((1..300).joinToString("\n", "[\n", "\n]\n") { item(it, 1) })
        // Items 280 to 284 as they were before the size of the third changed.
        val stale = (280..284).joinToString("\n") { item(it, if (it == 282) 2 else 1) }
        val edits = JSONArray().put(JSONObject().put("path", "items.json").put("old_text", stale).put("new_text", "x"))

        // Once with every block looked at, and once with far fewer than the file has.
        listOf("100_000", "1200").forEach { most ->
            val reply =
                python(
                    "m.MODULES['andcode_files_edit'].ALIKE_BLOCKS = $most",
                    "edits = m.json.loads(r'''$edits''')",
                    "call = {'name': 'files_edit', 'arguments': {'edits': edits}}",
                    "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})['result']['content'][0]['text'])",
                )
            assertTrue(reply, reply.contains("Lines 1955-1989 start and end like old_text but differ inside"))
        }
    }

    @Test
    fun `among thousands of blocks that start and end like old_text the most alike is shown, few being compared`() {
        val other = "{\n    other()\n}\n"
        val near = "{\n    first()\n    changed()\n    third()\n}\n"
        File(project, "blocks.kt").writeText(other.repeat(1500) + near + other.repeat(1500))

        val reply =
            python(
                "edit = m.MODULES['andcode_files_edit']",
                "compared, similar = [], edit._similar",
                "edit._similar = lambda a, b: compared.append(1) or similar(a, b)",
                "edits = [{'path': 'blocks.kt', 'old_text': '{\\n    first()\\n    second()\\n    third()\\n}', 'new_text': 'x'}]",
                "request = {'name': 'files_edit', 'arguments': {'edits': edits}}",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "print(result['content'][0]['text'])",
                "print(len(compared) <= 8)",
            )

        assertTrue(
            reply,
            reply.contains("Lines 4501-4505 start and end like old_text but differ inside:\n    4501: {\n    4502:     first()"),
        )
        assertTrue(reply, reply.endsWith("True"))
    }

    @Test
    fun `where the tools may write is read once for a call, not once per file`() {
        val reply =
            python(
                "import json",
                "asked = []",
                "m._git_root = lambda path: asked.append(1) or None",
                "edits = [{'path': 'new%d.txt' % number, 'old_text': '', 'new_text': 'x'} for number in range(5)]",
                "for dry_run in (True, False):",
                "    request = {'name': 'files_edit', 'arguments': {'edits': edits, 'dry_run': dry_run}}",
                "    result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "    asked.append(result['content'][0]['text'].startswith('ERROR'))",
                "print(asked)",
            )

        assertEquals("[1, False, 1, False]", reply)
    }

    @Test
    fun `a rename follows the call graph and leaves same-named code, comments and other files alone`() {
        write("README.md", "Report.render is documented here")

        val preview = tool("files_rename_symbol", """{"symbol": "Report.render", "new_name": "draw"}""")

        assertTrue(preview, preview.startsWith("Rename method Report.render (src/demo/Report.kt:4) to draw: 2 occurrence(s) in 2 file(s)"))
        assertTrue(preview, preview.contains("1 mention(s) in comments or strings left alone"))
        assertTrue(preview, preview.contains("Non-source files that mention render, not changed: README.md"))
        assertTrue(preview, preview.contains("Preview only, nothing written."))
        assertFalse(read("src/demo/Report.kt").contains("draw"))

        tool("files_rename_symbol", """{"symbol": "Report.render", "new_name": "draw", "dry_run": false}""")

        assertTrue(read("src/demo/Report.kt").contains("fun draw(x: Int)"))
        val main = read("src/demo/Main.kt")
        assertTrue(main, main.contains("println(report.draw(1))"))
        assertTrue(main, main.contains("fun render(): String = \"other\""))
        assertTrue(main, main.contains("println(Other().render())"))
        assertTrue(main, main.contains("// render() prints the report"))
    }

    @Test
    fun `a Python rename changes imports and module-qualified calls but not another module's function`() {
        write("pkg/__init__.py", "")
        write("pkg/util.py", "def helper(x):", "    return x + 1")
        write("pkg/other.py", "def helper(x):", "    return x - 1")
        write("app.py", "from pkg.util import helper", "import pkg.other as other", "", "print(helper(1), other.helper(2))")
        write("tools.py", "from pkg import util", "", "def run():", "    return util.helper(3)")

        val reply =
            tool("files_rename_symbol", """{"symbol": "helper", "file": "pkg/util.py", "new_name": "increment", "dry_run": false}""")

        assertTrue(reply, reply.contains("4 occurrence(s) in 3 file(s) (4 exact"))
        assertEquals("def increment(x):\n    return x + 1\n", read("pkg/util.py"))
        assertEquals("def helper(x):\n    return x - 1\n", read("pkg/other.py"))
        assertEquals("from pkg.util import increment\nimport pkg.other as other\n\nprint(increment(1), other.helper(2))\n", read("app.py"))
        assertTrue(read("tools.py").contains("return util.increment(3)"))
    }

    @Test
    fun `a rename refuses a name the scope already has`() {
        write("src/demo/Twice.kt", "package demo", "", "class Twice {", "    fun a() = 1", "    fun b() = 2", "}")

        val reply = callTool("files_rename_symbol", """{"symbol": "Twice.a", "new_name": "b"}""")

        assertTrue(reply, reply.startsWith("ERROR src/demo/Twice.kt:5 already defines b in the same scope"))
    }

    @Test
    fun `a structural replace previews an ast-grep rewrite and then writes it`() {
        val pattern = """{"pattern": "println(${'$'}A)", "rewrite": "log(${'$'}A)", "language": "kotlin"}"""
        if (!starts("ast-grep", "--version")) {
            val missing = callTool("files_structural_replace", pattern)
            assertTrue(missing, missing.startsWith("ERROR ast-grep is not installed"))
            return
        }

        val preview = tool("files_structural_replace", pattern)
        val wrongCount = callTool("files_structural_replace", pattern.dropLast(1) + """, "expected_count": 5, "dry_run": false}""")

        assertTrue(preview, preview.startsWith("2 replacement(s) of the kotlin pattern"))
        assertTrue(preview, preview.contains("+    log(report.render(1))"))
        assertTrue(wrongCount, wrongCount.contains("expected 5 replacement(s) but the pattern matched 2"))
        assertTrue(read("src/demo/Main.kt").contains("println(report.render(1))"))

        tool("files_structural_replace", pattern.dropLast(1) + """, "dry_run": false}""")

        val main = read("src/demo/Main.kt")
        assertTrue(main, main.contains("log(report.render(1))"))
        assertTrue(main, main.contains("// render() prints the report"))
    }

    @Test
    fun `a loose match that starts partway through a line keeps the added lines at the code's indentation`() {
        write("graph.py", DEF_G, "    for u, v in G.edges():    # each edge", "        if u == v:", "            continue")
        write("tabs.py", DEF_G, "\tfor u, v in G.edges():\t# each edge", "\t\tif u == v:", "\t\t\tcontinue")

        // old_text starts at the comment, after the code on its line, with more whitespace in front of it than the file has.
        val spaces =
            tool(
                "files_edit",
                """{"edits": [{"path": "graph.py",
                    "old_text": "        # each edge\n        if u == v:\n            continue",
                    "new_text": "        # each edge\n        if u == v:\n            continue\n        seen.add(u)\n    count += 1"}]}""",
            )
        val tabs =
            tool(
                "files_edit",
                """{"edits": [{"path": "tabs.py",
                    "old_text": "\t\t# each edge\n\t\tif u == v:\n\t\t\tcontinue",
                    "new_text": "\t\t# each edge\n\t\tif u == v:\n\t\t\tcontinue\n\t\tseen.add(u)\n\tcount += 1"}]}""",
            )

        assertTrue(spaces, spaces.contains("old_text matched by trimmed text at line 2"))
        assertEquals(
            listOf(
                DEF_G,
                "    for u, v in G.edges():    # each edge",
                "        if u == v:",
                "            continue",
                "        seen.add(u)",
                "    count += 1",
                "",
            ),
            read("graph.py").lines(),
        )
        assertTrue(tabs, tabs.contains("old_text matched by trimmed text at line 2"))
        assertEquals(
            listOf(
                DEF_G,
                "\tfor u, v in G.edges():\t# each edge",
                "\t\tif u == v:",
                "\t\t\tcontinue",
                "\t\tseen.add(u)",
                "\tcount += 1",
                "",
            ),
            read("tabs.py").lines(),
        )
    }

    @Test
    fun `an exact match that starts after part of a line's indentation shifts the added lines to the line's indentation`() {
        write("check.py", DEF_X, IF_X, RETURN_X)
        write("tabs.py", DEF_X, "\tif x:", "\t\treturn x")
        write("plain.py", DEF_X, IF_X, RETURN_X)
        write("outer.py", DEF_X, IF_X, RETURN_X)

        // old_text holds only the last four of the line's eight spaces (the last of its two tabs), as if the line had no more.
        val reply =
            tool(
                "files_edit",
                """{"edits": [
                    {"path": "check.py", "old_text": "    return x", "new_text": "    if x > 1:\n        return x"},
                    {"path": "tabs.py", "old_text": "\treturn x", "new_text": "\tif x > 1:\n\t\treturn x"},
                    {"path": "plain.py", "old_text": "return x", "new_text": "return x\n        log(x)"},
                    {"path": "outer.py", "old_text": "    return x", "new_text": "    return x\n\ndef g():\n    pass"}
                ]}""",
            )

        assertTrue(reply, reply.contains("check.py: new_text re-indented to fit line 3"))
        assertEquals(listOf(DEF_X, IF_X, "        if x > 1:", "            return x", ""), read("check.py").lines())
        assertEquals(listOf(DEF_X, "\tif x:", "\t\tif x > 1:", "\t\t\treturn x", ""), read("tabs.py").lines())
        // old_text with no whitespace of its own says nothing about the line's indentation: new_text is written as given.
        assertEquals(listOf(DEF_X, IF_X, RETURN_X, "        log(x)", ""), read("plain.py").lines())
        assertFalse(reply, reply.contains("plain.py: new_text re-indented"))
        // A later line less indented than old_text shows new_text uses the file's own indentation: it is written as given.
        assertEquals(listOf(DEF_X, IF_X, RETURN_X, "", "def g():", "    pass", ""), read("outer.py").lines())
        assertFalse(reply, reply.contains("outer.py: new_text re-indented"))
    }

    @Test
    fun `text after a form feed or a no-break space is not indentation, so new_text is written as given`() {
        File(project, "feed.py").writeText("\u000cx = 1  # c\n")
        File(project, "total.txt").writeText("\u00a0Total:    42\n")

        val reply =
            tool(
                "files_edit",
                """{"edits": [{"path": "feed.py", "old_text": "  # c", "new_text": "  # c\n  y = 2"}, """ +
                    """{"path": "total.txt", "old_text": "    42", "new_text": "    42\n    43"}]}""",
            )

        assertEquals("\u000cx = 1  # c\n  y = 2\n", File(project, "feed.py").readText())
        assertEquals("\u00a0Total:    42\n    43\n", File(project, "total.txt").readText())
        assertFalse(reply, reply.contains("re-indented"))
    }

    @Test
    fun `replace_all re-indents every match that starts after part of the indentation, in a Windows file`() {
        File(project, "many.py").writeText("def f(x):\r\n    if x:\r\n        return x\r\n    else:\r\n        return x\r\n")

        val reply =
            tool(
                "files_edit",
                """{"edits": [{"path": "many.py", "old_text": "    return x", """ +
                    """"new_text": "    y = x\n    return y", "replace_all": true}]}""",
            )

        assertTrue(reply, reply.contains("re-indented to fit line 3"))
        assertEquals(
            "def f(x):\r\n    if x:\r\n        y = x\r\n        return y\r\n    else:\r\n        y = x\r\n        return y\r\n",
            File(project, "many.py").readText(),
        )
    }

    @Test
    fun `a single-line new_text that replaces text partway through a line stays as written`() {
        write("call.py", "def g(first):", "    second = first + 1", "    return h(first,  second)")
        write("check.py", DEF_X, IF_X, RETURN_X)

        tool(
            "files_edit",
            """{"edits": [
                {"path": "call.py", "old_text": "   second)", "new_text": "   second, third)"},
                {"path": "check.py", "old_text": "    return x", "new_text": "    return -x"}
            ]}""",
        )

        assertEquals("    return h(first,  second, third)", read("call.py").lines()[2])
        assertEquals("        return -x", read("check.py").lines()[2])
    }

    @Test
    fun `an edit through a symlink changes the file it names, and nothing outside the project is written`() {
        write("AGENTS.md", "rules")
        java.nio.file.Files.createSymbolicLink(File(project, "CLAUDE.md").toPath(), File(project, "AGENTS.md").toPath())

        tool("files_edit", """{"edits": [{"path": "CLAUDE.md", "old_text": "rules", "new_text": "new rules"}]}""")

        assertTrue(java.nio.file.Files.isSymbolicLink(File(project, "CLAUDE.md").toPath()))
        assertEquals("new rules\n", read("AGENTS.md"))

        val outside = folder.newFile("outside.txt").apply { writeText("keep\n") }
        val refused =
            callTool(
                "files_edit",
                """{"edits": [{"path": "${outside.canonicalPath}", "old_text": "keep", "new_text": "changed"}]}""",
            )
        assertTrue(refused, refused.startsWith("ERROR ") && refused.contains("is outside the project"))
        assertEquals("keep\n", outside.readText())

        write(".git/hooks/pre-commit", "exit 0")
        val hook =
            callTool("files_edit", """{"edits": [{"path": ".git/hooks/pre-commit", "old_text": "exit 0", "new_text": "exit 1"}]}""")
        assertTrue(hook, hook.startsWith("ERROR ") && hook.contains("agent or system configuration"))
        assertEquals("exit 0\n", read(".git/hooks/pre-commit"))

        // A preview says up front what applying would refuse.
        val preview =
            tool(
                "files_edit",
                """{"edits": [{"path": ".git/hooks/pre-commit", "old_text": "exit 0", "new_text": "exit 1"}], "dry_run": true}""",
            )
        assertTrue(preview, preview.contains("Would be refused") && preview.contains("agent or system configuration"))
    }

    @Test
    fun `an agent's settings inside the project are not edited`() {
        // A .claude folder is the agent's wherever it sits in the project.
        val settings =
            listOf(
                ".claude/settings.json",
                ".claude/skills/x/SKILL.md",
                ".mcp.json",
                "sub/.claude/settings.json",
                "sub/.mcp.json",
                "docs/.claude/notes.md",
                ".git/config",
            )
        for (path in settings) {
            write(path, "old")
            val reply = callTool("files_edit", """{"edits": [{"path": "$path", "old_text": "old", "new_text": "new"}]}""")
            assertTrue("$path was open to the tool: $reply", reply.startsWith("ERROR "))
            assertEquals("$path was changed", "old\n", read(path))
        }

        // An ordinary file is still edited.
        write("src/plain.txt", "old")
        tool("files_edit", """{"edits": [{"path": "src/plain.txt", "old_text": "old", "new_text": "new"}]}""")
        assertEquals("new\n", read("src/plain.txt"))
    }

    @Test
    fun `a rename of an interface method renames the override inside an object expression`() {
        write(
            "src/demo/Shapes.kt",
            "package demo",
            "",
            "interface Shape {",
            "    fun area(): Double",
            "}",
            "",
            "fun shapes(): Double {",
            "    val unit = object : Shape {",
            "        override fun area(): Double = 1.0",
            "    }",
            "    return unit.area()",
            "}",
        )

        val refused = callTool("files_rename_symbol", """{"symbol": "Shape.area", "new_name": "size", "dry_run": false}""")
        assertTrue(refused, refused.startsWith("ERROR Nothing was written.") && refused.contains("Shapes.kt:11: return unit.area()"))
        assertFalse(read("src/demo/Shapes.kt").contains("size"))

        val reply = tool("files_rename_symbol", """{"symbol": "Shape.area", "new_name": "size", "dry_run": false, "leave_unsure": true}""")
        val text = read("src/demo/Shapes.kt")

        // The override has the enclosing function as its scope, not a class known as a subtype of Shape.
        assertTrue(reply, reply.contains("2 occurrence(s) in 1 file(s) (2 exact, 0 likely)"))
        assertTrue(text, text.contains("    fun size(): Double") && text.contains("override fun size(): Double = 1.0"))
        assertFalse("a left-behind override of a method that no longer exists would not compile: $text", text.contains("fun area"))
        // The call through the object is a name match only at this confidence, and is listed once for its line.
        assertTrue("the call through the object stays: $text", text.contains("unit.area()"))
        assertTrue(reply, reply.contains("Shapes.kt:11"))
    }

    @Test
    fun `a rename of a method renames the calls made on a subclass`() {
        write(
            "src/demo/Shapes.kt",
            "package demo",
            "",
            "abstract class Shape {",
            "    abstract fun area(): Double",
            "}",
            "",
            "class Circle(val r: Double) : Shape() {",
            "    override fun area(): Double = 3.14 * r * r",
            "}",
            "",
            "fun main() {",
            "    val c = Circle(2.0)",
            "    println(c.area())",
            "}",
        )

        tool("files_rename_symbol", """{"symbol": "Shape.area", "new_name": "surfaceArea", "dry_run": false}""")
        val text = read("src/demo/Shapes.kt")

        // The override is renamed, so a call left on the subclass would name a method that no longer exists.
        assertTrue(text, text.contains("override fun surfaceArea(): Double"))
        assertTrue("the call on the Circle was left behind: $text", text.contains("println(c.surfaceArea())"))
        assertFalse(text, text.contains("area()"))
    }
}

private const val DEF_G = "def f(G):"
private const val DEF_X = "def f(x):"
private const val FIRST = "    first()"
private const val IF_X = "    if x:"
private const val RETURN_X = "        return x"
private const val SECOND = "    second()"
private const val WINDOWS = "crlf.txt"
