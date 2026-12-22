package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where `files_apply_patch` and `files_edit` (`andcode-files-edit.py`) take a text to be that the file
 * holds several times or spaces in another way, run under the host's python3: never another place than
 * the one meant without saying so.
 */
class FilesPatchPlacesScriptTest : FilesScriptProject() {
    @Test
    fun `a hunk whose text repeats is not placed by a line number that is off`() {
        writeTwice()

        // Written for the second function, whose line is 8, with the number a little off.
        val off = patch("@@ -4,1 +4,1 @@", PASS, RETURN)

        assertTrue(off, off.startsWith(ERROR))
        assertTrue(off, off.contains("hunk 1 is not at line 4, and its text is at 2 places (lines 2, 8)."))
        assertTrue(off, off.contains("Correct its line number, or add context lines that only the right place has."))
        assertEquals(twice, read(TWICE))
    }

    @Test
    fun `a hunk whose text repeats goes to the line its header names`() {
        writeTwice()

        val reply = patch("@@ -8,1 +8,1 @@", PASS, RETURN)

        assertTrue(reply, !reply.startsWith(ERROR))
        assertEquals(changed, read(TWICE))
    }

    @Test
    fun `a hunk whose text repeats is off by as much as the hunk before it was`() {
        // The file gained two lines at its top after the diff was made.
        writeTwice("import a\nimport b\n")

        val reply = patch("@@ -4,1 +4,1 @@", "-x = 1", "+x = 3", "@@ -8,1 +8,1 @@", PASS, RETURN)

        assertTrue(reply, !reply.startsWith(ERROR))
        assertEquals("import a\nimport b\n" + changed.replace("x = 1", "x = 3"), read(TWICE))
    }

    @Test
    fun `a hunk whose text is in one place only applies whatever its line number`() {
        writeTwice()

        patch("@@ -40,2 +40,2 @@", " def two():", PASS, RETURN)

        assertEquals(changed, read(TWICE))
    }

    @Test
    fun `hunks may come in any order, each with the line its header names`() {
        writeTwice()

        // The lower one first: the line it adds moves nothing above it.
        val reply = patch("@@ -7,1 +7,2 @@", " def two():", "+    log()", "@@ -2,1 +2,1 @@", PASS, RETURN)

        assertTrue(reply, !reply.startsWith(ERROR))
        assertEquals(twice.replaceFirst("pass", "return 2").replace("two():\n", "two():\n    log()\n"), read(TWICE))
    }

    @Test
    fun `a count of no lines does not move a hunk that has some`() {
        writeTwice()

        patch("@@ -8,0 +8,1 @@", PASS, RETURN)

        assertEquals(changed, read(TWICE))
    }

    @Test
    fun `the lines a refusal lists are those of the file as it is`() {
        writeTwice()

        // The first hunk would move them by two; nothing is written, so its lines do not count.
        val reply = patch("@@ -1,1 +1,3 @@", "+import a", "+import b", " def one():", "@@ -5,1 +7,1 @@", PASS, RETURN)

        assertTrue(reply, reply.contains("hunk 2 is not at line 5, and its text is at 2 places (lines 2, 8)."))
        assertEquals(twice, read(TWICE))
    }

    @Test
    fun `the lines a refusal lists are right inside an earlier hunk too, and tell what that one added`() {
        File(project, TWICE).writeText("abc".map { "def $it():\n    pass\n\n" }.joinToString(""))
        val first = "@@ -1,5 +1,6 @@\n+    pass\n def a():\n$PLAIN\n \n def b():\n$PLAIN".replace("\n    ", "\n     ")

        val reply = patch(first, "@@ -9,1 +10,1 @@", PASS, RETURN)

        assertTrue(reply, reply.contains("its text is at 4 places (lines 2, 5, 8, and what an earlier hunk added)"))
    }

    @Test
    fun `the end of the file is no blank line`() {
        File(project, TWICE).writeText("a\n\nb\n")

        val reply = patch("@@ -3 +2,0 @@", "-")

        assertTrue(reply, reply.contains("hunk 1 found at line 2, not 3"))
        assertEquals("a\nb\n", File(project, TWICE).readText())
    }

    @Test
    fun `a hunk that fits both where it says and as far off as the hunk before it was is refused`() {
        write(TWICE, "new", "new", "new", "top", PLAIN, "a", PLAIN, "b", "c", PLAIN)

        val reply = patch("@@ -1,1 +1,1 @@", "-top", "+first", "@@ -7,1 +7,1 @@", PASS, RETURN)

        assertTrue(reply, reply.contains("hunk 2 may be at line 7, or 3 line(s) below it as the hunk before it was"))
        assertTrue(reply, reply.contains("is at 3 places (lines 5, 7, 10). Correct the line numbers, or add context lines"))
    }

    @Test
    fun `lines that only their number places move with the hunk before them, and the reply says so`() {
        write(TWICE, "new", "a", "b", "c")

        val reply = patch("@@ -1,1 +1,1 @@", "-a", "+A", "@@ -2,0 +3,1 @@", "+after b")

        assertEquals("new\nA\nb\nafter b\nc\n", read(TWICE))
        assertTrue(reply, reply.contains("hunk 2 only adds lines, which nothing but its number places; they went in after line 3,"))
    }

    @Test
    fun `blank lines with spaces in them do not slow down a text that is nowhere`() {
        File(project, SPACED).writeText(List(20) { "step(${it * 2})\n        \n" }.joinToString("") + "done(1)\n")

        val began = System.nanoTime()
        val reply = edit(List(20) { "step(${it * 2})\n\n" }.joinToString("") + "done(2)", "x")

        // Every way to share the spaces out between the blank lines was tried: minutes for these twenty.
        assertTrue(reply, reply.startsWith(ERROR))
        assertTrue((System.nanoTime() - began) / 1_000_000_000.0 < 20)
    }

    @Test
    fun `text that starts partway through a line is found when it is spaced another way`() {
        write(SPACED, "val total = sum( first,   second ) + rest", "call(one,", "        two)")

        val inside = edit("sum( first, second )", "sum(all)")
        val across = edit("(one,\n  two)", "(both)")

        assertTrue(inside, inside.contains("collapsed whitespace within lines"))
        assertTrue(across, across.startsWith("1 edit(s) applied."))
        assertEquals("val total = sum(all) + rest\ncall(both)\n", read(SPACED))
    }

    @Test
    fun `whitespace that old_text has none of is not made up`() {
        write(SPACED, "val a = foo (bar)", "val b = foo(  bar)")

        val reply = edit("foo(bar)", "x")

        assertTrue(reply, reply.startsWith(ERROR))
        assertEquals("val a = foo (bar)\nval b = foo(  bar)\n", read(SPACED))
    }

    private val twice = "def one():\n    pass\n\nx = 1\ny = 2\n\ndef two():\n    pass\n"

    private val changed = twice.removeSuffix("pass\n") + "return 2\n"

    private fun writeTwice(above: String = "") = File(project, TWICE).writeText(above + twice)

    private fun patch(vararg hunks: String): String {
        val text = (listOf("--- a/$TWICE", "+++ b/$TWICE") + hunks).joinToString("\n")
        return callTool("files_apply_patch", JSONObject().put("patch", text).toString())
    }

    private fun edit(
        old: String,
        new: String,
    ): String {
        val edit = JSONObject().put("path", SPACED).put("old_text", old).put("new_text", new)
        return callTool("files_edit", JSONObject().put("edits", JSONArray().put(edit)).toString())
    }
}

private const val TWICE = "twice.py"
private const val SPACED = "spaced.kt"
private const val PASS = "-    pass"
private const val PLAIN = "    pass"
private const val RETURN = "+    return 2"
private const val ERROR = "ERROR "
