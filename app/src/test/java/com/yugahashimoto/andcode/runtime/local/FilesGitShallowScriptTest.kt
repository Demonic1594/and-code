package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `files_git_history` and `files_git_blame` in a shallow clone (`andcode-files-git.py`, `_shallow_edges`):
 * git cuts the history at a commit it shows as grafted, blames every older line on it and shows every file as
 * added in it, which read as the whole story.
 */
class FilesGitShallowScriptTest : FilesMcpScriptHarness() {
    private val note =
        "Shallow clone: its history stops at the commit(s) marked, so what they seem to add or change may be far " +
            "older than their date; git fetch --unshallow brings the rest."

    @Test
    fun `history and blame say when a clone is shallow, and mark the commit its history stops at`() {
        assumeTrue("needs git", starts("git", "--version"))
        val identity = arrayOf("-c", "user.name=t", "-c", "user.email=t@example.invalid")
        write("notes.md", "one")
        git("init", "-q")
        git("add", "-A")
        git(*identity, "commit", "-qm", "c1: one")
        write("notes.md", "one", "two")
        git(*identity, "commit", "-qam", "c2: two")
        write("notes.md", "one", "two", "three")
        git(*identity, "commit", "-qam", "c3: three")
        val whole = folder.newFolder("whole")
        val shallow = folder.newFolder("shallow")
        clone(whole)
        clone(shallow, "--depth", "1")

        val wholeHistory = tool("files_git_history", """{"path": "${whole.canonicalPath}/notes.md"}""")
        assertTrue(wholeHistory, wholeHistory.startsWith("3 commit(s) touching notes.md"))
        assertFalse(wholeHistory, wholeHistory.contains("hallow"))

        val history = tool("files_git_history", """{"path": "${shallow.canonicalPath}/notes.md"}""")
        assertTrue(history, history.startsWith("1 commit(s) touching notes.md, newest first:\n"))
        assertTrue(history, history.lines()[1].contains("c3: three") && history.lines()[1].contains("(grafted"))
        assertTrue(history, history.lines()[1].endsWith("(shallow boundary)"))
        assertEquals(listOf("files_git_diff with commit: <hash> shows one in full.", note), history.lines().takeLast(2))

        assertFalse(tool("files_git_blame", """{"path": "${whole.canonicalPath}/notes.md"}""").contains("hallow"))
        val blame = tool("files_git_blame", """{"path": "${shallow.canonicalPath}/notes.md"}""")
        assertTrue(blame, blame.contains("c3: three (shallow boundary)"))
        assertEquals(note, blame.lines().last())
    }

    private fun clone(
        into: File,
        vararg options: String,
    ) {
        val process =
            ProcessBuilder(listOf("git", "clone", "-q", *options, "file://${project.canonicalPath}", into.absolutePath))
                .directory(folder.root)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}
