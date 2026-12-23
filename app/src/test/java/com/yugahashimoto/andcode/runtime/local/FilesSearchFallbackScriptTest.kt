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
        write(".travis.yml", NEEDLE)
        write("ci.yml", NEEDLE)
        write("profile", NEEDLE)
        write("slices", "x = rows[:3]", "y = rows[1]", "z = m[:, 0]")
        write("empty.kt")
        File(project, "empty.kt").writeText("")
    }

    @Test
    fun `without ripgrep the arguments mean what they mean to it`() {
        assumeTrue(NEEDS, starts("rg", VERSION))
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
                // ripgrep 15 takes .env for one of the shell's, and 14 does not.
                """{"file_type": "sh", "glob": ["!.env"]}""",
                """{"file_type": "yaml"}""",
                """{"file_type": "py", "glob": ["*.kt"]}""",
                """{"glob": [".env"]}""",
                """{"glob": ["*.yml"]}""",
                """{"glob": [".hid/*.kt"]}""",
                """{"glob": [".hid", "*.kt"]}""",
                """{"hidden": true}""",
                """{"hidden": true, "glob": ["*.kt"]}""",
                """{"path": "a/one.kt", "glob": ["*.py"]}""",
                """{"pattern": "needle\\nnext", "multiline": true, "context": 1}""",
                """{"pattern": "one.*two", "multiline": true}""",
                """{"pattern": "^needle$"}""",
                """{"pattern": "^$", "multiline": true}""",
                """{"pattern": "\\S+ TWO"}""",
                """{"pattern": "one[^\\n]*two"}""",
                """{"pattern": "[^]\\r\\n]+two"}""",
                """{"pattern": "rows\\[[:\\d]"}""",
                """{"pattern": "\\w\\[[:,]"}""",
                """{"pattern": "rows[\\[:x:]"}""",
            ).map { JSONObject(it).put("pattern", JSONObject(it).optString("pattern", NEEDLE)).toString() }

        val differ = calls.filter { tool(SEARCH, it) != tool(SEARCH, it, none) }

        assertEquals(emptyList<String>(), differ)
    }

    @Test
    fun `what it cannot do without ripgrep it says`() {
        val none = mapOf("PATH" to folder.newFolder("none").path)

        val type = callTool(SEARCH, """{"pattern": "x", "file_type": "zig"}""", none)
        val kinds = callTool(SEARCH, """{"pattern": "[[:alpha:]]+"}""", none)
        val inside = callTool(SEARCH, """{"pattern": "[^_[:alpha:]\\d]+"}""", none)
        val lines = callTool(SEARCH, """{"pattern": "one\\nneedle"}""", none)
        val open = callTool(SEARCH, """{"pattern": "[\\]a]?needle(?:$|\\n)"}""", none)
        val nothing = tool(SEARCH, ONE, none)
        write("web/node_modules/x.js", "one")
        write("web/build/x.js", "one")
        val folders = tool(SEARCH, ONE, none)
        write(IGNORE, "a/")
        write(".ignore", "b/")
        val ignored = tool(SEARCH, ONE, none)

        assertEquals("ERROR file_type 'zig' needs ripgrep, which is not installed here; use glob, e.g. ['*.zig']", type)
        assertTrue(kinds, kinds.startsWith("ERROR classes like [[:alpha:]] need ripgrep"))
        assertEquals(kinds, inside)
        assertEquals("ERROR a pattern with a line break in it needs multiline: true", lines)
        assertEquals(lines, open)
        assertFalse(nothing, nothing.contains("ripgrep"))
        val said = "ripgrep is not installed; the search without it left out the folders build, node_modules"
        assertEquals("$nothing\n$said.", folders)
        assertEquals("$nothing\n$said and did not read .gitignore, .ignore.", ignored)
    }

    @Test
    fun `a gitignore counts before the project has a repository, and hidden files are searched without git's own`() {
        assumeTrue(NEEDS, starts("rg", VERSION))
        // Folders of that name wherever they are.
        write(IGNORE, "b/")

        val before = tool(SEARCH, """{"pattern": "needle", "output": "files"}""")
        inGit()
        write(".git/notes", NEEDLE)
        val hidden = tool(SEARCH, """{"pattern": "needle", "output": "files", "hidden": true}""")

        val named = tool(SEARCH, """{"pattern": "needle", "output": "files", "hidden": true, "glob": [".git/notes"]}""")

        assertEquals("5 match(es) in 4 file(s)\na/one.kt\nci.yml\nnotes.md\nprofile", before)
        assertEquals("8 match(es) in 7 file(s)\n.env\n.hid/four.kt\n.travis.yml\na/one.kt\nci.yml\nnotes.md\nprofile", hidden)
        assertEquals("1 match(es) in 1 file(s)\n.git/notes", named)
    }

    @Test
    fun `hidden files that a gitignore brings back are searched`() {
        assumeTrue(NEEDS, starts("rg", VERSION))
        inGit()
        write(IGNORE, ".env*", "!.env.example", "!/.hid", "/config/")
        write("web/.env.example", NEEDLE)
        // A name that git reads as a pattern where it stands alone.
        write(":!odd/.env.example", NEEDLE)
        val none = mapOf("PATH" to gitAlone())
        // Git still lists the file that was in the folder.
        write("gone/.keep", NEEDLE)
        // Git lists it as it was added, though its folder is ignored.
        write("config/.env.example", NEEDLE)
        python("import subprocess", "subprocess.run(['git', 'add', '-f', 'gone', 'config/.env.example'], check=True)")
        val elsewhere = folder.newFolder("elsewhere")
        File(project, "gone").renameTo(File(elsewhere, "gone"))
        Files.createSymbolicLink(File(project, "gone").toPath(), File(elsewhere, "gone").toPath())

        for (path in listOf(".", "web", "config")) {
            val arguments = """{"pattern": "needle", "output": "files", "path": "$path"}"""
            val reply = tool(SEARCH, arguments, none)

            assertEquals(tool(SEARCH, arguments), reply)
            assertTrue(reply, reply.contains(".env.example") && !reply.contains(".travis.yml"))
            assertEquals(reply, path == ".", reply.contains(".hid/four.kt"))
        }
    }

    @Test
    fun `no hidden file is left out where git does not say what a gitignore does with it`() {
        val kept =
            python(
                "m._ignore_lines = lambda root, names: None",
                "print(sorted(m._brought_back(m.Path('.'), ['a/.b/c', 'd'])))",
            )

        assertEquals("['a/.b']", kept.trim())
    }

    @Test
    fun `a gitignore above the project is not read with its own`() {
        assumeTrue(NEEDS, starts("rg", VERSION))
        write(IGNORE, "b/")
        File(project.parentFile, IGNORE).writeText("*\n")

        val reply = tool(SEARCH, """{"pattern": "needle", "output": "files", "glob": ["*.kt"]}""")

        assertEquals("2 match(es) in 1 file(s)\na/one.kt", reply)
    }

    @Test
    fun `a slow pattern holds up no other call`() {
        File(project, "big.kt").writeText((1..8000).joinToString("\n") { "fun name$it(a: Int) = a + $it // more to read" })

        val order =
            python(
                "import threading, time",
                "m.COMMAND_TIMEOUT_S = 3",
                "done = []",
                "def slow():",
                "    try:",
                "        m.tool_search({'pattern': r'fun \\w+\\(.*?@Missing', 'multiline': True})",
                "    except m.ToolError as error:",
                "        done.append(str(error))",
                "search = threading.Thread(target=slow)",
                "search.start()",
                "time.sleep(0.5)",
                "m.tool_find({'name': '*.md'})",
                "done.append('found')",
                "search.join()",
                "print(done)",
                environment = mapOf("PATH" to folder.newFolder("bare").path),
            )

        assertEquals("['found', 'the search, without ripgrep, took longer than 3 s; narrow the path or pattern']", order)
    }

    @Test
    fun `a search that broke off is an error and not an answer`() {
        val reply =
            python(
                "import io, sys",
                "program = [sys.executable, '-I', m.GREP.__file__]",
                "job = b'{\"pattern\": \"one\", \"flags\": 0, \"multiline\": false, \"context\": 0, \"max_bytes\": null}'",
                "with open('job', 'wb') as out:",
                "    out.write(job + bytes(1) + b'a/one.kt')",
                "try:",
                "    with open('job', 'rb') as given:",
                "        print(list(m._rg_lines(program, '.', given)))",
                "except m.ToolError as error:",
                "    print(str(error).split(':')[0])",
            )

        assertEquals("the search, without ripgrep, ended early", reply)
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
        const val NEEDS = "needs ripgrep"
        const val IGNORE = ".gitignore"
        const val VERSION = "--version"
    }
}
