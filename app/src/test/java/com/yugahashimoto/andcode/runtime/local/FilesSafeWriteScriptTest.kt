package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * How the editing tools of the `and-code-files` MCP server (`andcode-files-edit.py`) put their changes on
 * disk, run under the host's python3: no order of writes in which a call that dies loses a file, and no
 * change to a file that is read-only.
 */
class FilesSafeWriteScriptTest : FilesScriptProject() {
    private val rename =
        listOf(
            "diff --git a/old/x.txt b/new/x.txt",
            "similarity index 50%",
            "rename from old/x.txt",
            "rename to new/x.txt",
            "--- a/old/x.txt",
            "+++ b/new/x.txt",
            "@@ -1,2 +1,2 @@",
            " one",
            "-two",
            "+TWO",
        ).joinToString("\n")

    /** Creates `notes/today.md` where the file `notes` was. */
    private val intoFolder =
        listOf(
            "--- /dev/null",
            "+++ b/notes/today.md",
            "@@ -0,0 +1 @@",
            "+new notes",
            "--- a/notes",
            GONE,
            ONLY_LINE,
            "-old notes",
        ).joinToString("\n")

    /** Moves `a.txt` to `b.txt` and leaves a line that says so in its place. */
    private val leavingStub =
        listOf(
            "--- /dev/null",
            "+++ b/b.txt",
            "@@ -0,0 +1 @@",
            "+old a",
            "--- a/a.txt",
            "+++ b/a.txt",
            "@@ -1 +1 @@",
            "-old a",
            "+see b.txt",
        ).joinToString("\n")

    /** Two renames into new folders beside a change, a deleted script and a deleted link. */
    private val several =
        listOf(
            rename,
            "--- a/a.txt",
            "+++ b/far/away/a.txt",
            "@@ -1 +1,2 @@",
            " old a",
            "+more",
            "--- a/kept.txt",
            "+++ b/kept.txt",
            "@@ -1 +1 @@",
            "-kept",
            "+KEPT",
            "--- a/run.sh",
            GONE,
            ONLY_LINE,
            "-echo run",
            "--- a/link.txt",
            GONE,
            ONLY_LINE,
            "-kept",
        ).joinToString("\n")

    @Test
    fun `whichever step a call is killed at, what a file held is still in the project`() {
        writeTree()

        val seen = python(stepByStep("os._exit(9)", "sorted({'one', 'old a', 'old notes', 'kept'} - words(tree))"))

        assertEquals("rename True []\nintoFolder True []\nleavingStub True []\nseveral True []", seen)
    }

    @Test
    fun `whichever step a call fails at, the project is as it was`() {
        writeTree()

        val seen = python(stepByStep("raise OSError(28, 'No space left on device')", "refused and tree != whole"))

        assertEquals("rename True []\nintoFolder True []\nleavingStub True []\nseveral True []", seen)
    }

    @Test
    fun `a rename writes the new file and then deletes the old one`() {
        write(OLD, "one", "two")

        val reply = tool(PATCH, arguments(rename))

        assertTrue(reply, reply.contains("new/x.txt: renamed from old/x.txt"))
        assertEquals("one\nTWO\n", read("new/x.txt"))
        assertFalse(File(project, OLD).exists())
    }

    @Test
    fun `a file whose path becomes a folder of a new one is deleted before that is written`() {
        write(NOTES, "old notes")

        tool(PATCH, arguments(intoFolder))

        assertEquals("new notes\n", read("notes/today.md"))
    }

    @Test
    fun `text that cannot be written is met before any file is touched`() {
        val main = read(MAIN)

        val reply =
            python(
                "edits = [{'path': 'src/demo/Main.kt', 'old_text': 'Report()', 'new_text': 'Report(1)'}]",
                "edits += [{'path': 'src/demo/Report.kt', 'old_text': 'class Report', 'new_text': '\\ud83d class Report'}]",
                "request = {'name': 'files_edit', 'arguments': {'edits': edits}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
            )

        assertTrue(reply, reply.startsWith("Writing src/demo/Report.kt failed (the new text holds half of a surrogate pair"))
        assertTrue(reply, reply.endsWith("nothing was written"))
        assertEquals(main, read(MAIN))
    }

    @Test
    fun `a file changed under its own name and through a link in one call is left alone`() {
        write(KEPT, "kept")
        Files.createSymbolicLink(File(project, LINK).toPath(), File(project, KEPT).toPath())
        val patch = "--- a/kept.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-kept\n--- a/link.txt\n+++ b/link.txt\n@@ -1 +1 @@\n-kept\n+new"

        val reply = callTool(PATCH, arguments(patch))
        val preview = tool(PATCH, arguments(patch, dryRun = true))

        assertEquals(ONE_FILE, reply.removePrefix("ERROR "))
        assertTrue(preview, preview.contains("Would be refused: $ONE_FILE"))
        assertEquals("kept\n", read(KEPT))
    }

    @Test
    fun `two files renamed to one are left alone`() {
        write(OLD, "one")
        write(KEPT, "two")
        val patch = listOf(OLD, KEPT).joinToString("") { "diff --git a/$it b/both\nrename from $it\nrename to both\n" }

        val reply = callTool(PATCH, arguments(patch))

        assertEquals("ERROR two changes write the same file, both; nothing was written. Make them one change, under one name.", reply)
        assertEquals("one\ntwo\n", read(OLD) + read(KEPT))
    }

    @Test
    fun `a file whose name is as long as a name can be is changed, renamed and deleted`() {
        val long = "a".repeat(251) + ".txt"
        write(long, "one")

        tool("files_edit", """{"edits": [{"path": "$long", "old_text": "one", "new_text": "two"}]}""")
        tool(PATCH, arguments("diff --git a/$long b/$KEPT\nrename from $long\nrename to $KEPT\n"))
        assertEquals("two\n", read(KEPT))
        write(long, "kept")
        tool(PATCH, arguments("--- a/$long\n$GONE\n$ONLY_LINE\n-kept"))

        assertFalse(File(project, long).exists())
    }

    @Test
    fun `a read-only file is neither changed, deleted nor renamed, and nothing else of the call is written`() {
        write(OLD, "one", "two")
        val file = File(project, OLD).apply { setWritable(false, false) }
        val edits =
            """{"edits": [{"path": "$MAIN", "old_text": "Report()", "new_text": "Report(1)"},
                {"path": "old/x.txt", "old_text": "two", "new_text": "2"}]}"""
        val delete = arguments("--- a/old/x.txt\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-one\n-two")
        val main = read(MAIN)

        val replies =
            listOf(
                callTool("files_edit", edits),
                callTool(PATCH, delete),
                callTool(PATCH, arguments(rename)),
            )
        val preview = tool(PATCH, arguments(rename, dryRun = true))

        for (reply in replies) {
            assertTrue(reply, reply.startsWith("ERROR "))
            assertTrue(reply, reply.contains("x.txt is read-only; nothing was written. Make it writable first (chmod u+w)"))
        }
        assertTrue(preview, preview.contains("Would be refused: "))
        assertEquals(main, read(MAIN))
        assertEquals("one\ntwo\n", file.readText())
        assertFalse(File(project, "new/x.txt").exists())
    }

    @Test
    fun `a link to a read-only file can be deleted, and the file stays`() {
        write(KEPT, "kept")
        val kept = File(project, KEPT).apply { setWritable(false, false) }
        Files.createSymbolicLink(File(project, LINK).toPath(), kept.toPath())

        val patch = "--- a/link.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-kept"
        tool(PATCH, arguments(patch))

        assertFalse(File(project, LINK).exists())
        assertEquals("kept\n", kept.readText())
    }

    private fun writeTree() {
        write(OLD, "one", "two")
        write(NOTES, "old notes")
        write("a.txt", "old a")
        write(KEPT, "kept")
        write("run.sh", "echo run")
        File(project, "run.sh").setExecutable(true)
        Files.createSymbolicLink(File(project, LINK).toPath(), File(KEPT).toPath())
    }

    /**
     * Python that applies each patch once for every step it takes on disk, the call meeting [end] at that step, and
     * prints whether there were several and the steps after which [bad] holds of the project (`tree`, against `whole`
     * before). Every call is a process of its own, on files put back for it.
     */
    private fun stepByStep(
        end: String,
        bad: String,
    ) = listOf(
        "import builtins, os, shutil, stat, tempfile",
        "patches = {'rename': r'''$rename''', 'intoFolder': r'''$intoFolder'''}",
        "patches.update(leavingStub=r'''$leavingStub''', several=r'''$several''')",
        "def read():",
        "    found = {}",
        "    for folder, folders, files in os.walk('.'):",
        "        for name in folders + files:",
        "            path = os.path.join(folder, name)",
        "            linked = os.readlink(path) if os.path.islink(path) else None",
        "            text = open(path).read() if name in files and linked is None else None",
        "            found[path] = (os.lstat(path).st_mode, linked, text)",
        "    return found",
        "def words(tree):",
        "    return {line for _, _, text in tree.values() for line in (text or '').lower().splitlines()}",
        "def call(patch, step):",
        "    taken = [0]",
        "    def counted(real):",
        "        def wrapped(*args, **more):",
        "            taken[0] += 1",
        "            if taken[0] == step:",
        "                $end",
        "            return real(*args, **more)",
        "        return wrapped",
        "    for owner, name in ((os, 'replace'), (os, 'rename'), (os, 'unlink'), (os, 'mkdir'), (os, 'chmod'), (tempfile, 'mkstemp')):",
        "        setattr(owner, name, counted(getattr(owner, name)))",
        "    request = {'name': 'files_apply_patch', 'arguments': {'patch': patch}}",
        "    result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
        "    os._exit(8 if result.get('isError') else 0 if taken[0] < step else 7)",
        "shutil.copytree('.', '../kept', symlinks=True)",
        "whole = read()",
        "for name, patch in patches.items():",
        "    odd, step, code = [], 0, None",
        "    while code != 0 and step < 60:",
        "        step += 1",
        "        child = os.fork()",
        "        if child == 0:",
        "            call(patch, step)",
        "        code = os.waitstatus_to_exitcode(os.waitpid(child, 0)[1])",
        "        tree, refused = read(), code == 8",
        "        if code != 0 and $bad:",
        "            odd.append((step, $bad))",
        "        for left in os.listdir('.'):",
        "            shutil.rmtree(left) if os.path.isdir(left) and not os.path.islink(left) else os.unlink(left)",
        "        shutil.copytree('../kept', '.', symlinks=True, dirs_exist_ok=True)",
        "    print(name, 3 < step < 60, odd)",
    )

    private fun arguments(
        patch: String,
        dryRun: Boolean = false,
    ) = JSONObject().put("patch", patch).put("dry_run", dryRun).toString()
}

private const val OLD = "old/x.txt"
private const val MAIN = "src/demo/Main.kt"
private const val KEPT = "kept.txt"
private const val LINK = "link.txt"
private const val ONE_FILE =
    "two changes write the same file, kept.txt (kept.txt and link.txt); nothing was written. Make them one change, under one name."
private const val PATCH = "files_apply_patch"
private const val NOTES = "notes"

// The lines of a patch that deletes a file of one line.
private const val GONE = "+++ /dev/null"
private const val ONLY_LINE = "@@ -1 +0,0 @@"
