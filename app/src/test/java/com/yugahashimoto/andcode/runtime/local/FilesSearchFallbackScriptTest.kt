package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * files_search where no search program is installed: the server's own search left out hidden files, multiline and
 * file_type without a word, and took `!*.kt` for a name.
 */
class FilesSearchFallbackScriptTest : FilesScriptProject() {
    @Before
    fun writeFiles() {
        write("a/one.kt", "needle one", "needle two")
        write("a/b/two.py", "x", "needle", "next line")
        write("b/c/three.kt", "needle")
        write(".hid/four.kt", "needle")
        write(".env", "needle")
        write("notes.md", "needle")
    }

    @Test
    fun `without ripgrep the arguments mean what they mean to it`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        inGit()
        val none = mapOf("PATH" to gitAlone())
        val calls =
            listOf(
                """{"glob": ["!*.py"]}""",
                """{"glob": ["*.kt", "!a/**"]}""",
                """{"glob": ["!a", "*.kt"]}""",
                """{"glob": ["*.{py,md}"]}""",
                """{"glob": ["/a/*"]}""",
                """{"glob": ["b/*.kt"]}""",
                """{"glob": ["**/c/*.kt"]}""",
                """{"glob": ["[a-n]*"]}""",
                """{"file_type": "kotlin"}""",
                """{"file_type": "markdown"}""",
                """{"hidden": true}""",
                """{"hidden": true, "glob": ["*.kt"]}""",
                """{"path": "a/one.kt", "glob": ["*.py"]}""",
                """{"pattern": "needle\\nnext", "multiline": true, "context": 1}""",
                """{"pattern": "one.*two", "multiline": true}""",
                """{"pattern": "^needle$"}""",
            ).map { JSONObject(it).put("pattern", JSONObject(it).optString("pattern", "needle")).toString() }

        val differ = calls.filter { tool(SEARCH, it) != tool(SEARCH, it, none) }

        assertEquals(emptyList<String>(), differ)
    }

    @Test
    fun `what it cannot do without ripgrep it says`() {
        val none = mapOf("PATH" to folder.newFolder("none").path)

        val type = callTool(SEARCH, """{"pattern": "x", "file_type": "zig"}""", none)
        val kinds = callTool(SEARCH, """{"pattern": "[[:alpha:]]+"}""", none)
        val outsideGit = tool(SEARCH, """{"pattern": "one", "glob": ["*.kt"]}""", none)

        assertEquals("ERROR file_type 'zig' needs ripgrep, which is not installed here; use glob, e.g. ['*.zig']", type)
        assertTrue(kinds, kinds.startsWith("ERROR classes like [[:alpha:]] need ripgrep"))
        assertTrue(outsideGit, outsideGit.contains("Searched without ripgrep, which is not installed: folders like node_modules"))
    }

    @Test
    fun `a gitignore counts before the project has a repository, and hidden files are searched without git's own`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        write(".gitignore", "b/")

        val before = tool(SEARCH, """{"pattern": "needle", "output": "files"}""")
        inGit()
        write(".git/notes", "needle")
        val hidden = tool(SEARCH, """{"pattern": "needle", "output": "files", "hidden": true}""")

        assertEquals("4 match(es) in 3 file(s)\na/b/two.py\na/one.kt\nnotes.md", before)
        assertEquals("6 match(es) in 5 file(s)\n.env\n.hid/four.kt\na/b/two.py\na/one.kt\nnotes.md", hidden)
    }

    private fun inGit() {
        assumeTrue("needs git", starts("git", "--version"))
        python("import subprocess", "subprocess.run(['git', 'init', '-q'], check=True)")
    }

    /** A PATH that has git and none of the search programs. */
    private fun gitAlone(): String {
        val bin = folder.newFolder("git")
        val git = python("import shutil", "print(shutil.which('git'))")
        Files.createSymbolicLink(File(bin, "git").toPath(), File(git).toPath())
        return bin.path
    }

    private companion object {
        const val SEARCH = "files_search"
    }
}
