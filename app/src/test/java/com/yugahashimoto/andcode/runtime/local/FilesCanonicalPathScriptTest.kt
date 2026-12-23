package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The server's own way to a file's real path (`andcode-files-mcp.py`, `_canonical`): it asks the kernel about a
 * folder once per call where `Path.resolve()` asks about every component of every path, and has to answer the
 * same through links, dot folders and files that are not there.
 */
class FilesCanonicalPathScriptTest : FilesMcpScriptHarness() {
    private var links = false
    private lateinit var elsewhere: File
    private lateinit var link: File
    private lateinit var fileLink: File
    private lateinit var dangling: File

    @Before
    fun addLinks() {
        elsewhere = folder.newFolder("elsewhere").apply { resolve(OUTSIDE).writeText("x") }
        link = File(folder.root, "link")
        fileLink = File(project, "f.txt")
        dangling = File(project, "dangling.txt")
        // Where the file system or the user cannot make symbolic links, the rest is still asked.
        links =
            runCatching {
                Files.createSymbolicLink(link.toPath(), elsewhere.toPath())
                Files.createSymbolicLink(fileLink.toPath(), File(elsewhere, OUTSIDE).toPath())
                Files.createSymbolicLink(dangling.toPath(), File(folder.root, "nowhere.txt").toPath())
            }.isSuccess
    }

    @Test
    fun `the real path is the one Path resolve gives, through links, dot folders and files that are not there`() {
        assumeTrue("needs symbolic links", links)
        val asked =
            listOf(
                "app/Greeter.kt",
                "app/../app/./Greeter.kt",
                "${project.canonicalPath}/tools/../../config/settings.json",
                "f.txt",
                "dangling.txt",
                "${link.path}/x.txt",
                "${link.path}/../elsewhere/x.txt",
                "missing/child.txt",
                ".",
                "..",
                "/",
                "/..",
                "",
            )
        val same =
            JSONArray(
                python(
                    IMPORTS,
                    "from pathlib import Path",
                    "os.chdir(r'''${project.canonicalPath}''')",
                    "asked = json.loads(r'''${JSONArray(asked)}''')",
                    "print(json.dumps([str(m._canonical(given)) == str(Path(given).resolve()) for given in asked]))",
                ),
            )
        assertEquals(asked.size, same.length())
        for (index in 0 until same.length()) {
            assertTrue(asked[index], same.getBoolean(index))
        }
    }

    @Test
    fun `a folder is asked about once, so each further file in it costs one question, not one per component`() {
        assumeTrue("a posix file system", File.separatorChar == '/')
        repeat(3) { write("gen/File$it.ts", "export const v = $it") }
        val asked =
            JSONArray(
                python(
                    IMPORTS,
                    "from pathlib import Path",
                    "real = os.path.islink",
                    "count = [0]",
                    "",
                    "def counting(path):",
                    "    count[0] += 1",
                    "    return real(path)",
                    "",
                    "os.path.islink = counting",
                    "m._RESOLVED.clear()",
                    "m._canonical(Path(r'''${project.canonicalPath}/gen/File0.ts'''))",
                    "before = count[0]",
                    "for it in (1, 2):",
                    "    m._canonical(Path(r'''${project.canonicalPath}/gen''' + '/File%d.ts' % it))",
                    "os.path.islink = real",
                    "print(json.dumps([before > 0, count[0] - before]))",
                ),
            )
        // The way to the folder is asked for with the first file; each of the two after it adds one question at most.
        assertTrue(asked.toString(), asked.getBoolean(0))
        assertTrue(asked.toString(), asked.getInt(1) <= 2)
    }

    @Test
    fun `a listing looks at each folder once, and lists what asking about each file would`() {
        assumeTrue("needs symbolic links", links)
        repeat(6) { write("gen/File$it.ts", "export const v = $it") }
        Files.createSymbolicLink(File(project, "gen/linked.ts").toPath(), File(elsewhere, OUTSIDE).toPath())
        Files.createSymbolicLink(File(project, "gen/folder").toPath(), elsewhere.toPath())
        val asked =
            JSONArray(
                python(
                    IMPORTS,
                    "root = m.Path(r'''${project.canonicalPath}''')",
                    // As git lists them: with one deleted since, one in a folder that is gone, links, and a repository of its own.
                    "names = ['gen/File%d.ts' % it for it in range(7)] + ['gen/linked.ts', 'gen/folder', 'f.txt', 'gone/a.ts', 'gen/']",
                    "real, count = os.stat, [0]",
                    "",
                    "def counting(*args, **kwargs):",
                    "    count[0] += 1",
                    "    return real(*args, **kwargs)",
                    "",
                    "each = sorted(path for path in (root / name for name in names) if path.is_file())",
                    "os.stat = counting",
                    "listed = m._existing(root, names)",
                    "asked = count[0]",
                    "resolved = [str(m._canonical(path)) for path in listed]",
                    "os.stat = real",
                    "print(json.dumps([listed == each, len(listed), asked, resolved == [str(path.resolve()) for path in listed]]))",
                ),
            )
        // Six files of one folder and a link need no question; the deleted one, the one of the folder that is gone and f.txt do.
        assertEquals("[true,8,3,true]", asked.toString())
    }

    @Test
    fun `ripgrep names the files that hold a text whatever they are called`() {
        assumeTrue("needs ripgrep", python("print(m._rg() is not None)") == "True")
        write("odd/a b.kt", "fun wanted() = 1\nval more = wanted()")
        write("odd/line\nbreak.kt", "fun wanted() = 1 // \u2028 wanted")
        write("odd/none.kt", "val other = 1")
        val found =
            python(
                "import json",
                "root = m.Path(r'''${project.canonicalPath}''')",
                "names = [m._rg_candidates(root, ['wanted'], True), sorted(m._rg_split_candidates(root, 'wanted'))]",
                "print(json.dumps([[path.name for path in found] for found in names]))",
            )
        val odd = "[\"a b.kt\", \"line\\nbreak.kt\"]"
        assertEquals("[$odd, $odd]", found)
    }

    @Test
    fun `of a line that ripgrep finds only what is asked for is kept`() {
        assumeTrue("needs ripgrep", python("print(m._rg() is not None)") == "True")
        write("made/min.js", "wanted(1);" + "x".repeat(900))
        write("made/short.js", "wanted(2)")
        val found =
            python(
                "root = r'''${project.canonicalPath}/made'''",
                "cmd = [m._rg(), '--json', '--sort', 'path', '-e', 'wanted', '--', root]",
                "matches, lines = m._rg_texts(cmd, root), m._rg_texts(cmd, root, 400)",
                "print([texts for _, texts in matches], [texts for _, texts in lines])",
                "print(m._rg_texts([m._rg(), '--json', '-e', '(', '--', root], root), m._rg_texts(['no-such-program'], root))",
            )
        assertEquals("[['wanted'], ['wanted']] [[], ['wanted(2)']]\nNone None", found)
    }

    @Test
    fun `a ripgrep that is stopped in the middle of a line has no answer`() {
        val half = "{\"type\":\"begin\",\"data\":{\"pa"
        val found =
            python(
                "stopped = ['sh', '-c', 'printf %s \"${'$'}1\"; kill -9 ${'$'}${'$'}', 'sh', r'''$half''']",
                "print(m._rg_names(stopped, r'''${project.canonicalPath}'''))",
            )
        assertEquals("None", found)
    }

    @Test
    fun `a folder that becomes a repository is known as one`() {
        write("later/app/src/a/A.kt", "class A")
        write("later/app/src/b/B.kt", "class B")
        val found =
            python(
                "import os",
                "profile, app = m.PROFILE_TOOLS, m.Path(r'''${project.canonicalPath}''') / 'later/app'",
                "before = profile._top_for(app) or profile._top_for(app / 'src/a')",
                "os.mkdir(app / '.git')",
                "print(before == app, [profile._top_for(app / name) == app for name in ('src/b', 'src')])",
            )
        assertEquals("False [True, True]", found)
    }

    @Test
    fun `a file name that is no text is shown with a replacement character`() {
        val shown = python("print(ascii(m._tool_reply(1, 'a\\udcff.kt', False)['result']['content'][0]['text']))")
        assertEquals("'a\\ufffd.kt'", shown)
    }

    private companion object {
        const val OUTSIDE = "x.txt"
        const val IMPORTS = "import json, os"
    }
}
