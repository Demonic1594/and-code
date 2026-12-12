package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The editing tools (`andcode-files-edit.py`) the `and-code-files` MCP server loads, run under the
 * host's python3: batch edits with loose matching, unified diffs placed by their text, the rename
 * across files that leans on the call graph, and ast-grep rewrites where ast-grep is installed.
 * Every tool writes all of its files or none. Skipped where python3 is missing.
 */
class FilesEditScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        write(
            "src/demo/Report.kt",
            "package demo",
            "",
            "class Report {",
            "    fun render(x: Int): String {",
            "        return \"r\$x\"",
            "    }",
            "}",
        )
        write(
            "src/demo/Main.kt",
            "package demo",
            "",
            "class Other {",
            "    fun render(): String = \"other\"",
            "}",
            "",
            "fun main() {",
            "    val report = Report()",
            "    // render() prints the report",
            "    println(report.render(1))",
            "    println(Other().render())",
            "}",
        )
    }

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
                "import json",
                "edit = m.MODULES['andcode_files_edit']",
                "real = edit._write_atomic",
                "def flaky(path, text, mode_from=None, mode=None):",
                "    if str(path).endswith('Report.kt') and 'summary' in text:",
                "        raise OSError('disk full')",
                "    real(path, text, mode_from, mode)",
                "edit._write_atomic = flaky",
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
        File(project, "crlf.txt").writeText("one\r\ntwo\r\nthree\r\n")

        tool("files_edit", """{"edits": [{"path": "crlf.txt", "old_text": "two", "new_text": "2"}]}""")
        tool("files_apply_patch", """{"patch": "--- a/crlf.txt\n+++ b/crlf.txt\n@@ -1,3 +1,3 @@\n one\n 2\n-three\n+3\n"}""")

        assertEquals("one\r\n2\r\n3\r\n", File(project, "crlf.txt").readText())
    }

    @Test
    fun `a patch is placed by its text, creates and deletes files, and fails as a whole`() {
        write("notes.md", "old notes")
        val patch =
            listOf(
                "diff --git a/src/demo/Main.kt b/src/demo/Main.kt",
                "--- a/src/demo/Main.kt",
                "+++ b/src/demo/Main.kt",
                "@@ -40,3 +40,3 @@ fun main() {",
                "     val report = Report()",
                "-  // render() prints the report",
                "+    // prints the report",
                "     println(report.render(1))",
                "--- /dev/null",
                "+++ b/src/demo/Extra.kt",
                "@@ -0,0 +1,2 @@",
                "+package demo",
                "+val extra = 1",
                "--- a/notes.md",
                "+++ /dev/null",
                "@@ -1 +0,0 @@",
                "-old notes",
            ).joinToString("\n")

        val reply = tool("files_apply_patch", JSONObject().put("patch", patch).toString())

        assertTrue(reply, reply.contains("Changed 3 file(s), 1 new, 1 deleted:"))
        assertTrue(reply, reply.contains("hunk 1 placed ignoring whitespace at line 8"))
        assertTrue(read("src/demo/Main.kt").contains("    // prints the report\n"))
        assertEquals("package demo\nval extra = 1\n", read("src/demo/Extra.kt"))
        assertFalse(File(project, "notes.md").exists())

        val main = read("src/demo/Main.kt")
        val broken =
            callTool(
                "files_apply_patch",
                JSONObject()
                    .put(
                        "patch",
                        "--- a/src/demo/Main.kt\n+++ b/src/demo/Main.kt\n@@ -1 +1 @@\n-package demo\n+package demo2\n" +
                            "--- a/src/demo/Report.kt\n+++ b/src/demo/Report.kt\n@@ -1 +1 @@\n-no such line\n+x\n",
                    ).toString(),
            )
        val outside = callTool("files_apply_patch", """{"patch": "--- a/../x.txt\n+++ b/../x.txt\n@@ -0,0 +1 @@\n+x\n"}""")

        assertTrue(broken, broken.startsWith("ERROR src/demo/Report.kt: hunk 1 (at line 1) does not match the file."))
        assertEquals(main, read("src/demo/Main.kt"))
        assertTrue(outside, outside.contains("is outside"))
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

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    private fun read(path: String) = File(project, path).readText()

    @Test
    fun `a patch keeps the line endings and characters it did not touch`() {
        // A form feed and a Unicode line separator are not newlines; splitlines() would cut the file
        // at them and join it back with the file's newline, changing every one.
        val formFeed = "alpha\u000Cbeta\ngamma\n"
        File(project, "ff.txt").writeText(formFeed)
        tool(
            "files_apply_patch",
            """{"patch": "--- a/ff.txt\n+++ b/ff.txt\n@@ -1,3 +1,3 @@\n alpha\u000Cbeta\n-gamma\n+GAMMA\n"}""",
        )
        assertEquals("alpha\u000Cbeta\nGAMMA\n", File(project, "ff.txt").readText())

        val separator = "a\u2028b\nc\n"
        File(project, "sep.txt").writeText(separator)
        tool("files_apply_patch", """{"patch": "--- a/sep.txt\n+++ b/sep.txt\n@@ -1,2 +1,2 @@\n a\u2028b\n-c\n+C\n"}""")
        assertEquals("a\u2028b\nC\n", File(project, "sep.txt").readText())

        // One CRLF line among LF lines keeps its CR; the others keep theirs.
        File(project, "mixed.txt").writeBytes("one\ntwo\r\nthree\n".toByteArray())
        tool("files_apply_patch", """{"patch": "--- a/mixed.txt\n+++ b/mixed.txt\n@@ -1,3 +1,3 @@\n one\n-two\n+TWO\n three\n"}""")
        assertEquals("one\nTWO\r\nthree\n", File(project, "mixed.txt").readBytes().decodeToString())

        // An edit of one line in a CRLF file leaves no LF line inside it.
        File(project, "crlf.txt").writeBytes("a\r\nb\r\nc\r\n".toByteArray())
        tool("files_apply_patch", """{"patch": "--- a/crlf.txt\n+++ b/crlf.txt\n@@ -1,3 +1,4 @@\n a\n-b\n+B1\n+B2\n c\n"}""")
        assertEquals("a\r\nB1\r\nB2\r\nc\r\n", File(project, "crlf.txt").readBytes().decodeToString())
    }

    @Test
    fun `a patch adds or removes a final newline only when it says so`() {
        fun patchOf(old: String,
            new: String,
        ): String {
            // As git writes it, on a line of its own right after the last line it refers to.
            val marker = "\\ No newline at end of file\n"
            val body =
                if (old.endsWith("\n") && !new.endsWith("\n")) {
                    " one\n-two\n+two\n$marker"
                } else if (!old.endsWith("\n") && new.endsWith("\n")) {
                    " one\n-two\n$marker+two\n"
                } else {
                    " one\n-two\n+TWO\n$marker"
                }
            return "--- a/f.txt\n+++ b/f.txt\n@@ -1,2 +1,2 @@\n$body"
        }

        File(project, "f.txt").writeText("one\ntwo\n")
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(patchOf("one\ntwo\n", "one\ntwo"))}}""")
        assertEquals("one\ntwo", File(project, "f.txt").readText())

        File(project, "f.txt").writeText("one\ntwo")
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(patchOf("one\ntwo", "one\ntwo\n"))}}""")
        assertEquals("one\ntwo\n", File(project, "f.txt").readText())

        File(project, "f.txt").writeText("one\ntwo")
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(patchOf("one\ntwo", "one\nTWO"))}}""")
        assertEquals("one\nTWO", File(project, "f.txt").readText())

        // A file that ends with a newline and whose hunk does not touch the end keeps it.
        File(project, "f.txt").writeText("one\ntwo\nthree\n")
        tool("files_apply_patch", """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -1,3 +1,3 @@\n one\n-two\n+TWO\n three\n"}""")
        assertEquals("one\nTWO\nthree\n", File(project, "f.txt").readText())
    }

    @Test
    fun `a patch that reaches the end of a file keeps its line endings and final newline`() {
        // A line added at the end of a CRLF file ends with CRLF as well.
        File(project, "crlf.txt").writeBytes("a\r\nb\r\n".toByteArray())
        tool("files_apply_patch", """{"patch": "--- a/crlf.txt\n+++ b/crlf.txt\n@@ -1,2 +1,3 @@\n a\n b\n+bb\n"}""")
        assertEquals("a\r\nb\r\nbb\r\n", File(project, "crlf.txt").readBytes().decodeToString())

        // Lines added after a last line that had no newline: that line gets one, the new last one has none.
        File(project, "crlf.txt").writeBytes("a\r\nb".toByteArray())
        val grown =
            listOf(
                "--- a/crlf.txt",
                "+++ b/crlf.txt",
                "@@ -1,2 +1,3 @@",
                " a",
                "-b",
                "\\ No newline at end of file",
                "+b",
                "+bb",
                "\\ No newline at end of file",
            ).joinToString("\n")
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(grown)}}""")
        assertEquals("a\r\nb\r\nbb", File(project, "crlf.txt").readBytes().decodeToString())

        // The final newline is added when the hunk grows, not only when it keeps its size.
        File(project, "f.txt").writeText("one\ntwo")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -1,2 +1,3 @@\n one\n-two\n\\ No newline at end of file\n+two\n+three\n"}""",
        )
        assertEquals("one\ntwo\nthree\n", read("f.txt"))

        // Deleting the last line of a file without a final newline leaves no blank line.
        File(project, "f.txt").writeText("one\ntwo")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -1,2 +1 @@\n one\n-two\n\\ No newline at end of file\n"}""",
        )
        assertEquals("one\n", read("f.txt"))

        // An empty line appended is a line of its own, not the final newline.
        File(project, "f.txt").writeText("one\ntwo")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -1,2 +1,3 @@\n one\n-two\n\\ No newline at end of file\n+two\n+\n"}""",
        )
        assertEquals("one\ntwo\n\n", read("f.txt"))
    }

    @Test
    fun `a hunk with no context lands after the line its header names`() {
        File(project, "f.txt").writeText("a\nb\nc\n")

        // "-1,0": the old count of 0 says the hunk removes nothing and comes after the first line.
        tool("files_apply_patch", """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -1,0 +2 @@\n+x\n"}""")
        assertEquals("a\nx\nb\nc\n", read("f.txt"))
        tool("files_apply_patch", """{"patch": "--- a/f.txt\n+++ b/f.txt\n@@ -4,0 +5 @@\n+y\n"}""")
        assertEquals("a\nx\nb\nc\ny\n", read("f.txt"))

        // The same at the end of a CRLF file without a final newline: the line that was last gets its ending.
        File(project, "crlf.txt").writeBytes("a\r\nb".toByteArray())
        tool("files_apply_patch", """{"patch": "--- a/crlf.txt\n+++ b/crlf.txt\n@@ -2,0 +3,2 @@\n+x\n+y\n"}""")
        assertEquals("a\r\nb\r\nx\r\ny\r\n", File(project, "crlf.txt").readBytes().decodeToString())
    }

    @Test
    fun `a file with no line ending of its own takes the one the patch carries`() {
        // A file of one line without a newline has no line ending to copy: the "\r" on the patch's own
        // lines, where git puts it, says the new ones end with CRLF.
        File(project, "bare.txt").writeText("a")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/bare.txt\n+++ b/bare.txt\n@@ -1 +1,2 @@\n-a\n\\ No newline at end of file\n+a\r\n+b\r\n"}""",
        )
        assertEquals("a\r\nb\r\n", File(project, "bare.txt").readBytes().decodeToString())

        // And for a file the patch creates.
        tool("files_apply_patch", """{"patch": "--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1,2 @@\n+one\r\n+two\r\n"}""")
        assertEquals("one\r\ntwo\r\n", File(project, "new.txt").readBytes().decodeToString())

        // A patch whose own lines all end with CRLF carries none: an LF file stays LF.
        File(project, "lf.txt").writeText("a\nb\n")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/lf.txt\r\n+++ b/lf.txt\r\n@@ -1,2 +1,3 @@\r\n a\r\n b\r\n+c\r\n"}""",
        )
        assertEquals("a\nb\nc\n", read("lf.txt"))
    }

    @Test
    fun `a patch renames files and keeps their modes`() {
        File(project, "f.txt").writeText("line one\nline two\n")
        File(project, "run.sh").writeText("echo hi\n")
        File(project, "run.sh").setExecutable(true)
        File(project, "g.txt").writeText("line one\nline two\n")

        // A rename that changed no line has no hunks: git writes only its header and the rename lines.
        val pureRename = "diff --git a/f.txt b/renamed.txt\nsimilarity index 100%\nrename from f.txt\nrename to renamed.txt\n"
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(pureRename)}}""")
        assertFalse(File(project, "f.txt").exists())
        assertEquals("line one\nline two\n", read("renamed.txt"))

        // The same rename next to another file's hunks is not dropped from the patch.
        val renameNextToHunks =
            "diff --git a/g.txt b/g.txt\n--- a/g.txt\n+++ b/g.txt\n@@ -1,2 +1,3 @@\n line one\n line two\n" +
                "+line three\ndiff --git a/run.sh b/go.sh\nsimilarity index 100%\nrename from run.sh\nrename to go.sh\n"
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(renameNextToHunks)}}""")
        assertEquals("line one\nline two\nline three\n", read("g.txt"))
        assertTrue("a renamed script stays executable", File(project, "go.sh").canExecute())
        assertFalse(File(project, "run.sh").exists())

        // A file the patch creates gets the mode the patch names, not the private one of a new file.
        val newScript =
            "diff --git a/added.sh b/added.sh\nnew file mode 100755\n--- /dev/null\n+++ b/added.sh\n" +
                "@@ -0,0 +1,1 @@\n+echo new\n"
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(newScript)}}""")
        assertTrue(File(project, "added.sh").canExecute())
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

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
    ): String {
        val reply = callTool(name, arguments)
        check(!reply.startsWith("ERROR ")) { reply }
        return reply
    }

    /** A tool's reply text, prefixed with "ERROR " when the tool reported an error. */
    private fun callTool(
        name: String,
        arguments: String,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val output =
            python(
                "import json",
                "request = json.loads(r'''$request''')",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "text = result['content'][0]['text']",
                "print(json.dumps(('ERROR ' if result.get('isError') else '') + text))",
            )
        return JSONObject("{\"v\": $output}").getString("v")
    }

    /** Loads the files server, which loads the graph and edit scripts beside it, as module `m` and runs [lines]. */
    private fun python(vararg lines: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util, os",
                            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${folder.root.canonicalPath}/graph'''",
                            "os.chdir(r'''${project.canonicalPath}''')",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
