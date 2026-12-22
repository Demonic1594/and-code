package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        write("a/b/two.py", "x", NEEDLE, "next line")
        write("b/c/three.kt", NEEDLE)
        write(".hid/four.kt", NEEDLE)
        write(".env", NEEDLE)
        write("notes.md", NEEDLE)
    }

    @Test
    fun `without ripgrep the arguments mean what they mean to it`() {
        assumeTrue("needs ripgrep", starts("rg", VERSION))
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
            ).map { JSONObject(it).put("pattern", JSONObject(it).optString("pattern", NEEDLE)).toString() }

        val differ = calls.filter { tool(SEARCH, it) != tool(SEARCH, it, none) }

        assertEquals(emptyList<String>(), differ)
    }

    @Test
    fun `what it cannot do without ripgrep it says`() {
        val none = mapOf("PATH" to folder.newFolder("none").path)

        val type = callTool(SEARCH, """{"pattern": "x", "file_type": "zig"}""", none)
        val kinds = callTool(SEARCH, """{"pattern": "[[:alpha:]]+"}""", none)
        val nothing = tool(SEARCH, ONE, none)
        write("web/node_modules/x.js", "one")
        write("web/build/x.js", "one")
        val folders = tool(SEARCH, ONE, none)
        write(".gitignore", "a/")
        val ignored = tool(SEARCH, ONE, none)

        assertEquals("ERROR file_type 'zig' needs ripgrep, which is not installed here; use glob, e.g. ['*.zig']", type)
        assertTrue(kinds, kinds.startsWith("ERROR classes like [[:alpha:]] need ripgrep"))
        assertFalse(nothing, nothing.contains("ripgrep"))
        val said = "ripgrep is not installed; the search without it left out the folders build, node_modules"
        assertEquals("$nothing\n$said.", folders)
        assertEquals("$nothing\n$said and did not read .gitignore.", ignored)
    }

    @Test
    fun `a gitignore counts before the project has a repository, and hidden files are searched without git's own`() {
        assumeTrue("needs ripgrep", starts("rg", VERSION))
        // Folders of that name wherever they are.
        write(".gitignore", "b/")

        val before = tool(SEARCH, """{"pattern": "needle", "output": "files"}""")
        inGit()
        write(".git/notes", NEEDLE)
        val hidden = tool(SEARCH, """{"pattern": "needle", "output": "files", "hidden": true}""")

        assertEquals("3 match(es) in 2 file(s)\na/one.kt\nnotes.md", before)
        assertEquals("5 match(es) in 4 file(s)\n.env\n.hid/four.kt\na/one.kt\nnotes.md", hidden)
    }

    private fun inGit() {
        assumeTrue("needs git", starts("git", VERSION))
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
        const val NEEDLE = "needle"
        const val ONE = """{"pattern": "one"}"""
        const val VERSION = "--version"
    }
}
