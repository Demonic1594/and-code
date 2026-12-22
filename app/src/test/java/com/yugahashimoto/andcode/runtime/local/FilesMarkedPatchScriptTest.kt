package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * The patches `files_apply_patch` (`andcode-files-edit.py`) takes besides a plain unified diff, run under
 * the host's python3: the `*** Begin Patch` format, whose hunks have no line numbers, and a git diff that
 * changes a file's permissions alone.
 */
class FilesMarkedPatchScriptTest : FilesScriptProject() {
    @Test
    fun `files are added, changed, moved and deleted`() {
        writeApp()
        write("old.txt", "a", "b")

        val reply =
            marked(
                "*** Add File: sub/hello.txt",
                "+Hello",
                "+",
                "+bye",
                UPDATE,
                "*** Move to: main.py",
                "@@ def main():",
                GREETING,
                "+    print('hello')",
                "*** Delete File: old.txt",
            )

        assertFalse(reply, reply.startsWith(ERROR))
        assertEquals("Hello\n\nbye\n", read("sub/hello.txt"))
        assertEquals(appWith(9, "    print('hello')"), read("main.py"))
        assertFalse(File(project, APP).exists())
        assertFalse(File(project, "old.txt").exists())
    }

    @Test
    fun `the text after @@ says which of several places is meant`() {
        writeApp()

        val reply = marked(UPDATE, "@@ class Report", "@@     def render(self):", PASS, RETURNS, "")

        assertTrue(reply, reply.contains("which its @@ names; its text is also at 1 other place(s); check the diff"))
        assertEquals(appWith(6, "        return 1"), read(APP))
    }

    @Test
    fun `a text after @@ that no line starts with is refused where the lines repeat, and only there`() {
        writeApp()

        val twice = marked(UPDATE, "@@ def nosuch", PASS, RETURNS)
        val untouched = read(APP)
        val once = marked(UPDATE, "@@ def nosuch", GREETING, GOES)

        assertTrue(twice, twice.startsWith(ERROR))
        assertTrue(
            twice,
            twice.contains("no line of the file starts with its @@ text 'def nosuch', and its text is at 2 places (lines 3, 7)"),
        )
        assertEquals(appWith(9, app.last()), untouched)
        assertFalse(once, once.startsWith(ERROR))
        assertEquals(appWith(9, "    go()"), read(APP))
    }

    @Test
    fun `lines are added below what @@ names, or at the end of the file`() {
        writeApp()

        marked(UPDATE, "@@ class Report:", "+    x = 1", "@@", "+main()", AT_END)

        assertEquals(appWith(4, "class Report:\n    x = 1") + "main()\n", read(APP))
    }

    @Test
    fun `End of File takes the last of the places that hold the text`() {
        write("same.txt", "x", "x", "x")

        marked("*** Update File: same.txt", "@@", "-x", "+y", AT_END)

        assertEquals("x\nx\ny\n", read("same.txt"))
    }

    @Test
    fun `a here-document around the patch and a first hunk without @@ are taken`() {
        writeApp()
        val hunk = "$UPDATE\n class Page:\n     def render(self):\n-        pass\n+        return 2"

        val reply = apply("apply_patch <<'EOF'\n*** Begin Patch\n$hunk\n*** End Patch\nEOF\n")

        assertFalse(reply, reply.startsWith(ERROR))
        assertEquals(appWith(2, "        return 2"), read(APP))
    }

    @Test
    fun `what the format has no place for is refused, and no file is overwritten`() {
        writeApp()
        write(KEPT, "kept")

        val refused =
            mapOf(
                marked("*** Add File: $APP", "+x") to APP,
                marked(UPDATE, "*** Move to: kept.txt", "@@", GREETING, GOES) to KEPT,
                marked(UPDATE, "@@", "foo") to "is no line of a hunk",
                marked(UPDATE) to "has no changes under it",
                marked() to "the patch names no file",
            )

        for ((reply, why) in refused) {
            assertTrue(reply, reply.startsWith(ERROR))
            assertTrue(reply, reply.contains(why))
        }
        assertEquals(appWith(9, app.last()), read(APP))
        assertEquals("kept\n", read(KEPT))
    }

    @Test
    fun `lines that are not where their marks say are put nowhere else by a guess`() {
        writeApp()

        val above = marked(UPDATE, "@@ def main", PASS, RETURNS)
        val end = marked(UPDATE, "@@", PASS, RETURNS, AT_END)
        val untouched = read(APP)
        // An empty line between the two headings is none of the file's.
        val below = marked(UPDATE, "@@ class Report", "", "@@     def render(self):", PASS, RETURNS)

        assertTrue(above, above.contains("its lines are not below the line its @@ names, and its text is at 2 places (lines 3, 7)"))
        assertTrue(end, end.contains("its lines are not at the end of the file, and its text is at 2 places (lines 3, 7)"))
        assertEquals(appWith(9, app.last()), untouched)
        assertTrue(below, below.contains("which its @@ names"))
        assertEquals(appWith(6, "        return 1"), read(APP))
    }

    @Test
    fun `a whole word after @@ comes before the start of a longer one`() {
        write("two.py", "def main_loop():", "    pass", "", "def main():", "    pass")

        marked("*** Update File: two.py", "@@ def main", "-    pass", GOES)

        assertEquals("def main_loop():\n    pass\n\ndef main():\n    go()\n", read("two.py"))
    }

    @Test
    fun `a second hunk under the same heading goes after the first`() {
        val before = "def big():\n    log()\n    one()\n    log()\n    two()\n"
        val hunks = listOf("-    one()", "+    ONE()", "HEAD", "-    log()", "+    LOG()")
        val changed = "def big():\n    log()\n    ONE()\n    LOG()\n    two()\n"

        // What stands before the function's name in some of them is no line of the file.
        for (head in listOf(BIG_HEAD, "@@ ... @@ def big():", "@@ @@ def big():", "@@ -x,y +x,y @@", "@@ -1,2 +1,2")) {
            File(project, BIG).writeText(before)
            val body = (listOf(head) + hunks.map { if (it == "HEAD") head else it }).joinToString("\n")

            val reply = apply("--- a/big.py\n+++ b/big.py\n$body\n")

            assertEquals(reply, changed, read(BIG))
        }

        File(project, BIG).writeText(before)
        marked("*** Update File: big.py", BIG_HEAD, hunks[0], hunks[1], BIG_HEAD, hunks[3], hunks[4])
        assertEquals(changed, read(BIG))
    }

    @Test
    fun `the line after @@ is looked for in the file as it was before the patch`() {
        val body = listOf("        self.lock()", "        self.draw()", "        self.log()", "        self.unlock()")
        val old = (listOf(CLASS_A, RENDER) + body + listOf("", "class B:", RENDER) + body)
        File(project, BIG).writeText(old.joinToString("\n", postfix = "\n"))

        // The first hunk changes the very line that git writes after the second one's @@.
        val reply =
            apply(
                "--- a/big.py\n+++ b/big.py\n@@\n class A:\n-    def render(self):\n+    def render(self, x):\n         self.lock()\n" +
                    "@@ def render(self):\n         self.draw()\n-        self.log()\n+        self.log(x)\n         self.unlock()\n",
            )

        val wanted = old.toMutableList().also { it[1] = "    def render(self, x):" }.also { it[4] = "        self.log(x)" }
        assertEquals(reply, wanted.joinToString("\n", postfix = "\n"), read(BIG))
    }

    @Test
    fun `a hunk goes after the one before it also where only this one names their function`() {
        for (first in listOf("@@", "@@ -3 +3 @@ def big():", "@@ step one")) {
            write(BIG, "def big():", "    log()", "    one()", "    log()", "    two()")

            val reply = apply("--- a/big.py\n+++ b/big.py\n$first\n-    one()\n+    ONE()\n$BIG_HEAD\n-    log()\n+    LOG()\n")

            assertEquals("$first: $reply", "def big():\n    log()\n    ONE()\n    LOG()\n    two()\n", read(BIG))
        }
    }

    @Test
    fun `a hunk that names the class around the function of the one before it goes after that one`() {
        write(BIG, CLASS_A, "    def r(self):", LOG, "        one()", "    def s(self):", LOG, "        two()")

        val reply =
            apply(
                "--- a/big.py\n+++ b/big.py\n@@ def r(self):\n-        one()\n+        ONE()\n" +
                    "@@ class A:\n-        log()\n+        LOG()\n",
            )

        val wanted =
            listOf(CLASS_A, "    def r(self):", LOG, "        ONE()", "    def s(self):", "        LOG()", "        two()")
        assertEquals(reply, wanted.joinToString("\n", postfix = "\n"), read(BIG))
    }

    @Test
    fun `line numbers are taken in the other format too`() {
        writeApp()

        val reply = marked(UPDATE, "@@ -7,1 +7,1 @@", PASS, RETURNS)

        assertEquals(reply, appWith(6, RETURNS.drop(1)), read(APP))
        assertFalse(reply, reply.contains("no line numbers"))
    }

    @Test
    fun `added lines alone go below what a git diff names no more than before`() {
        writeApp()

        val reply = apply("--- a/app.py\n+++ b/app.py\n@@ def main():\n+    go()\n")

        assertTrue(reply, reply.contains("there is nothing to place it by"))
        assertEquals(appWith(9, app.last()), read(APP))
    }

    @Test
    fun `two changes at the end of a CRLF file without a last newline add no second carriage return`() {
        File(project, KEPT).writeText("1\r\n2")

        marked("*** Update File: kept.txt", "@@", "-2", "+two", "@@", "+3")

        assertEquals("1\r\ntwo\r\n3\r\n", read(KEPT))
    }

    @Test
    fun `permissions are those of the file they are written for, and only where a header writes them`() {
        write(SCRIPT, "one", "two")
        val file = File(project, SCRIPT).toPath()
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))

        val short = apply("diff --git a/new.sh b/new.sh\nnew file mode 755\n--- /dev/null\n+++ b/new.sh\n@@ -0,0 +1 @@\n+hi\n")
        assertTrue(short, File(project, "new.sh").canExecute())

        // As git format-patch writes a commit's message; and the second file has no `diff` line of its own.
        val reply =
            apply(
                "Subject: colors\n\nnew mode for the dark theme\n---\n" +
                    "diff --git a/x.txt b/x.txt\nnew file mode 100644\n--- /dev/null\n+++ b/x.txt\n@@ -0,0 +1 @@\n+hi\n" +
                    "--- a/run.sh\n+++ b/run.sh\n@@ -1,2 +1,2 @@\n one\n-two\n+TWO\n",
            )

        assertFalse(reply, reply.startsWith(ERROR))
        assertEquals("one\nTWO\n", read(SCRIPT))
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `a file whose name has spaces is made executable too`() {
        write("my run.sh", "echo")

        val reply = apply("diff --git a/my run.sh b/my run.sh\nold mode 100644\nnew mode 100755\n")

        assertTrue(reply, reply.contains("new mode 100755"))
        assertTrue(File(project, "my run.sh").canExecute())
    }

    @Test
    fun `a patch that changes permissions alone makes a file executable for whoever may read it`() {
        write(SCRIPT, "echo")
        val file = File(project, SCRIPT).toPath()
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        val executable = "diff --git a/run.sh b/run.sh\nold mode 100644\nnew mode 100755\n"

        val reply = apply(executable)
        val again = apply(executable)

        // Git's 100755 opens a file to everyone; this one was its owner's alone and stays so.
        val permissions = Files.getPosixFilePermissions(file)
        assertEquals("rwx------", PosixFilePermissions.toString(permissions))
        assertTrue(reply, reply.contains("old mode 100600\nnew mode 100700"))
        assertFalse(again, again.contains("new mode"))
        assertEquals("echo\n", read(SCRIPT))
    }

    private val app =
        listOf(
            "class Page:",
            RENDER,
            "        pass",
            "",
            "class Report:",
            RENDER,
            "        pass",
            "",
            "def main():",
            "    print('hi')",
        )

    private fun writeApp() = File(project, APP).writeText(app.joinToString("\n", postfix = "\n"))

    /** What app.py holds once its line at [index] is [new]. */
    private fun appWith(
        index: Int,
        new: String,
    ) = app.withIndex().joinToString("\n", postfix = "\n") { (at, line) -> if (at == index) new else line }

    private fun marked(vararg lines: String) = apply((listOf("*** Begin Patch") + lines + "*** End Patch").joinToString("\n"))

    private fun apply(patch: String) = callTool("files_apply_patch", JSONObject().put("patch", patch).toString())
}

private const val APP = "app.py"
private const val CLASS_A = "class A:"
private const val LOG = "        log()"
private const val RENDER = "    def render(self):"
private const val UPDATE = "*** Update File: app.py"
private const val ERROR = "ERROR "
private const val GREETING = "-    print('hi')"
private const val PASS = "-        pass"
private const val KEPT = "kept.txt"
private const val SCRIPT = "run.sh"
private const val RETURNS = "+        return 1"
private const val GOES = "+    go()"
private const val AT_END = "*** End of File"
private const val BIG = "big.py"
private const val BIG_HEAD = "@@ def big():"
