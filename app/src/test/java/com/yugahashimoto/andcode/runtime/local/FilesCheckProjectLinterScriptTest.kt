package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * `files_check` with a linter that checks the whole project (`andcode-files-mcp.py`, `_lint`): tsc checks
 * every file of its tsconfig however few changed, and on a phone it took tens of seconds and more than 2 GB
 * on a large project. Past a limit it is skipped unless it is named, and where little memory is free Node
 * gets a heap limit.
 */
class FilesCheckProjectLinterScriptTest : FilesMcpScriptHarness() {
    private lateinit var bin: File
    private lateinit var log: File

    @Before
    fun addProject() {
        assumeTrue("needs git", starts("git", "--version"))
        write("tsconfig.json", "{}")
        write("web/second.ts", "export const b = 2")
        bin = folder.newFolder("bin")
        log = File(folder.root, "tsc.log")
        // Stand-ins' answers come from each linter; this one also writes down what it was given.
        fake(
            File(bin, "tsc"),
            "echo \"NODE_OPTIONS=[\$NODE_OPTIONS] [\$*]\" >> '${log.absolutePath}'",
            "echo 'web/app.ts(1,7): error TS2322: not a number'",
            "exit 0",
        )
    }

    private val only = "m.LINTERS = [linter for linter in m.LINTERS if linter['name'] == 'tsc']"
    private val path get() = "${bin.absolutePath}:${System.getenv("PATH")}"
    private val header =
        "Checked 7 file(s) (2 json, 1 python); {count} problem(s); 2 TypeScript/JSX file(s) not parsed: no TypeScript compiler " +
            "installed (npm install -g typescript)"

    @Test
    fun `a whole-project linter is skipped on a large project unless it is named`() {
        val limit = "os.environ['ANDCODE_FILES_PROJECT_LINTER_MAX_FILES'] = '1'"
        val skipped = tool("files_check", "{}", path = path, setup = NO_TYPESCRIPT + "\n" + only + "\n" + limit)
        assertEquals(
            listOf(
                header.replace("{count}", "0"),
                "tsc skipped: it checks the whole project in this folder, which has more than 1 typescript file(s), whatever " +
                    "is changed here. Pass linters: ['tsc'] to run it",
            ).joinToString("\n"),
            skipped,
        )
        assertFalse("tsc did not run", log.exists())

        // Named, it runs on the same project; under the limit, it runs unnamed.
        val named = tool("files_check", """{"linters": ["tsc"]}""", path = path, setup = NO_TYPESCRIPT + "\n" + only + "\n" + limit)
        assertTrue(
            named,
            named.startsWith(header.replace("{count}", "1") + "; linted with tsc (2)\nweb/app.ts:1:7: tsc: error TS2322: not a number"),
        )
        log.delete()
        tool("files_check", "{}", path = path, setup = NO_TYPESCRIPT + "\n" + only)
        assertTrue(log.readText().endsWith("] [--noEmit --incremental false --pretty false -p " + project.canonicalPath + "]\n"))
    }

    @Test
    fun `the project is counted from git's index, or by walking, only as far as the limit`() {
        repeat(5) { write("web/t$it.ts", "export const t$it = $it") }
        // Hidden folders hold generated .d.ts by the thousand (.nuxt, .svelte-kit): not the project's own source.
        repeat(4) { write(".nuxt/generated$it.d.ts", "export declare const g$it: number") }
        val stop = 3
        val counted =
            python(
                "from pathlib import Path",
                "print(m._source_file_count(Path(r'''${project.absolutePath}'''), ('.ts',), $stop))",
                "print(m._source_file_count(Path(r'''${project.absolutePath}'''), ('.ts',), 100))",
            ).lines()
        assertEquals("by walking the folders", listOf("$stop", "7"), counted)
        File(project, ".nuxt").deleteRecursively()
        git("init", "-q")
        git("add", "-A")
        val indexed =
            python(
                "from pathlib import Path",
                "print(m._source_file_count(Path(r'''${project.absolutePath}'''), ('.ts',), $stop))",
                "print(m._source_file_count(Path(r'''${project.absolutePath}'''), ('.ts',), 100))",
            ).lines()
        assertEquals("from git's index", counted, indexed)
        // A count that cannot be made holds nothing back: the linter runs as it did before there was a limit.
        val uncounted =
            python(
                "from pathlib import Path",
                "def refuse(*args, **kwargs):",
                "    raise m.ToolError('git took too long')",
                "m._run = refuse",
                "print(m._source_file_count(Path(r'''${project.absolutePath}'''), ('.ts',), $stop))",
            )
        assertEquals("0", uncounted)
    }

    @Test
    fun `a Node-based linter gets half of what is free as its heap limit only where little is free`() {
        val limits =
            python(
                "import json, os",
                // A host that sets NODE_OPTIONS itself (a CI image, a container) must not decide the answer.
                "os.environ.pop('NODE_OPTIONS', None)",
                "m._available_mb = lambda: 2048",
                "print(json.dumps(m._linter_env({'project': True}).get('NODE_OPTIONS')))",
                "m._available_mb = lambda: 65536",
                "print(json.dumps(m._linter_env({'project': True}).get('NODE_OPTIONS')))",
                "m._available_mb = lambda: 2048",
                "os.environ['NODE_OPTIONS'] = '--trace-gc'",
                "print(json.dumps(m._linter_env({'project': True}).get('NODE_OPTIONS')))",
                "print(json.dumps(m._linter_env({}).get('NODE_OPTIONS')))",
            ).lines()
        // Half of what is free below the limit; Node's own default above it; never over the user's own setting,
        // which reaches the linter with the rest of the environment; nothing for a linter that is not project-wide.
        assertEquals(listOf("\"--max-old-space-size=1024\"", "null", "null", "null"), limits)
    }
}
