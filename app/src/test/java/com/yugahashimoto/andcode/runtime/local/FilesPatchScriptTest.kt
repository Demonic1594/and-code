package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `files_apply_patch` of the editing tools (`andcode-files-edit.py`) the `and-code-files` MCP server
 * loads, run under the host's python3: a patch placed by its text, and how it keeps a file's line
 * endings, its final newline and its permissions. Every tool writes all of its files or none.
 */
class FilesPatchScriptTest : FilesScriptProject() {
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
        fun patchOf(
            old: String,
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

        // A rename that comes before a block with no `diff` line of its own is an entry in its own right.
        File(project, "run.sh").writeText("echo hi\n")
        File(project, "run.sh").setExecutable(true)
        val renameFirst =
            "diff --git a/run.sh b/go2.sh\nsimilarity index 100%\nrename from run.sh\nrename to go2.sh\n" +
                "--- a/g.txt\n+++ b/g.txt\n@@ -1,3 +1,4 @@\n line one\n line two\n line three\n+line four\n"
        tool("files_apply_patch", """{"patch": ${JSONObject.quote(renameFirst)}}""")
        assertFalse(File(project, "run.sh").exists())
        assertTrue(File(project, "go2.sh").canExecute())
        assertEquals("line one\nline two\nline three\nline four\n", read("g.txt"))
    }

    @Test
    fun `blank lines that separate a patch are not lines of the file, and a hunk is not placed past its end`() {
        write("a.txt", "one", "two", "three")
        write("b.txt", "alpha", "beta", "gamma")

        // As a copy or a model may hand it over: the files separated by a blank line.
        val separated =
            listOf(
                "--- a/a.txt",
                "+++ b/a.txt",
                "@@ -1 +1 @@",
                "-one",
                "+ONE",
                "",
                "--- a/b.txt",
                "+++ b/b.txt",
                "@@ -2 +2 @@",
                "-beta",
                "+BETA",
            ).joinToString("\n")

        tool("files_apply_patch", """{"patch": ${JSONObject.quote(separated)}}""")

        assertEquals("ONE\ntwo\nthree\n", read("a.txt"))
        assertEquals("alpha\nBETA\ngamma\n", read("b.txt"))

        // An empty line inside a hunk is a line of the file.
        write("c.txt", "start", "", "end")
        tool("files_apply_patch", """{"patch": "--- a/c.txt\n+++ b/c.txt\n@@ -1,3 +1,3 @@\n start\n\n-end\n+END\n"}""")
        assertEquals("start\n\nEND\n", read("c.txt"))

        // A hunk with no context is placed by its line number, which may be past the end of the file.
        write("d.txt", "a", "b")
        tool("files_apply_patch", """{"patch": "--- a/d.txt\n+++ b/d.txt\n@@ -5,0 +3 @@\n+x\n"}""")
        assertEquals("a\nb\nx\n", read("d.txt"))

        // Blank lines before the marker of the file's end separate too, and the marker still counts.
        File(project, "e.txt").writeText("x\ny")
        tool(
            "files_apply_patch",
            """{"patch": "--- a/e.txt\n+++ b/e.txt\n@@ -1,2 +1,2 @@\n x\n-y\n+Y\n\n\\ No newline at end of file\n"}""",
        )
        assertEquals("x\nY", read("e.txt"))
    }

    @Test
    fun `a patch takes paths relative to path, or from the current folder as files_edit writes them`() {
        val fromPath = "--- a/demo/Main.kt\n+++ b/demo/Main.kt\n@@ -1 +1 @@\n-package demo\n+package demo2\n"
        val fromHere = "--- a/src/demo/Main.kt\n+++ b/src/demo/Main.kt\n@@ -1 +1 @@\n-package demo2\n+package demo3\n"
        val outside = "--- a/notes.txt\n+++ b/notes.txt\n@@ -1 +1 @@\n-x\n+y\n"
        write("notes.txt", "x")

        val first = tool("files_apply_patch", JSONObject().put("patch", fromPath).put("path", "src").toString())
        val second = tool("files_apply_patch", JSONObject().put("patch", fromHere).put("path", "src").toString())
        val refused = callTool("files_apply_patch", JSONObject().put("patch", outside).put("path", "src").toString())

        assertFalse(first, first.contains("current folder"))
        assertTrue(second, second.contains("Its paths were read from the current folder"))
        assertTrue(read("src/demo/Main.kt").startsWith("package demo3\n"))
        assertTrue(refused, refused.contains("notes.txt is outside src"))
        assertEquals("x\n", read("notes.txt"))
    }

    @Test
    fun `a failed patch puts a deleted file back with its permissions`() {
        File(project, "del.sh").writeText("echo gone\n")
        File(project, "del.sh").setExecutable(true)
        File(project, "keep.txt").writeText("keep\n")
        val patch =
            listOf(
                "--- a/del.sh",
                "+++ /dev/null",
                "@@ -1 +0,0 @@",
                "-echo gone",
                "--- a/keep.txt",
                "+++ b/keep.txt",
                "@@ -1 +1 @@",
                "-keep",
                "+KEPT",
            ).joinToString("\n")

        val reply =
            python(
                "import json",
                "edit = m.MODULES['andcode_files_edit']",
                "real = edit._write_atomic",
                "def flaky(path, text, mode_from=None, mode=None):",
                "    if str(path).endswith('keep.txt'):",
                "        raise OSError('disk full')",
                "    real(path, text, mode_from, mode)",
                "edit._write_atomic = flaky",
                "request = {'name': 'files_apply_patch', 'arguments': {'patch': r'''$patch'''}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
            )

        assertTrue(reply, reply.contains("disk full"))
        assertTrue("the deleted script is back, and still executable", File(project, "del.sh").canExecute())
        assertEquals("echo gone\n", read("del.sh"))
        assertEquals("keep\n", read("keep.txt"))
    }
}
