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
            "+++ /dev/null",
            "@@ -1 +0,0 @@",
            "-old notes",
        ).joinToString("\n")

    @Test
    fun `a call that dies partway through a rename leaves the file that was there`() {
        write(OLD, "one", "two")

        val died =
            python(
                "edit = m.MODULES['andcode_files_edit']",
                "class Died(BaseException): pass",
                "def die(*args): raise Died()",
                "edit._write_atomic = die",
                "request = {'name': 'files_apply_patch', 'arguments': {'patch': r'''$rename'''}}",
                "try:",
                "    m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                "except Died:",
                "    print('died')",
            )

        assertEquals("died", died)
        assertEquals("one\ntwo\n", read(OLD))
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
    fun `a file whose path became a folder is put back when the new one cannot be written`() {
        write(NOTES, "old notes")

        val reply =
            python(
                "import os",
                "replace = os.replace",
                "def full(source, target):",
                "    if str(target).endswith('today.md'):",
                "        raise OSError(28, 'No space left on device')",
                "    return replace(source, target)",
                "os.replace = full",
                "request = {'name': 'files_apply_patch', 'arguments': {'patch': r'''$intoFolder'''}}",
                "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                "print(reply['result']['content'][0]['text'])",
            )

        assertTrue(reply, reply.contains("No space left on device); the 1 file(s) already written were restored"))
        assertEquals("old notes\n", read(NOTES))
    }

    @Test
    fun `a read-only file is neither changed, deleted nor renamed, and nothing else of the call is written`() {
        write(OLD, "one", "two")
        val file = File(project, OLD).apply { setWritable(false, false) }
        val edits =
            """{"edits": [{"path": "src/demo/Main.kt", "old_text": "Report()", "new_text": "Report(1)"},
                {"path": "old/x.txt", "old_text": "two", "new_text": "2"}]}"""
        val delete = arguments("--- a/old/x.txt\n+++ /dev/null\n@@ -1,2 +0,0 @@\n-one\n-two")
        val main = read("src/demo/Main.kt")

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
        assertEquals(main, read("src/demo/Main.kt"))
        assertEquals("one\ntwo\n", file.readText())
        assertFalse(File(project, "new/x.txt").exists())
    }

    @Test
    fun `a link to a read-only file can be deleted, and the file stays`() {
        write("kept.txt", "kept")
        val kept = File(project, "kept.txt").apply { setWritable(false, false) }
        Files.createSymbolicLink(File(project, "link.txt").toPath(), kept.toPath())

        val patch = "--- a/link.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-kept"
        tool(PATCH, arguments(patch))

        assertFalse(File(project, "link.txt").exists())
        assertEquals("kept\n", kept.readText())
    }

    private fun arguments(
        patch: String,
        dryRun: Boolean = false,
    ) = JSONObject().put("patch", patch).put("dry_run", dryRun).toString()
}

private const val OLD = "old/x.txt"
private const val PATCH = "files_apply_patch"
private const val NOTES = "notes"
