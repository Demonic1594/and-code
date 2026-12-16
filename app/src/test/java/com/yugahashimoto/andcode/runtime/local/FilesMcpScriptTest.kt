package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The guest's `and-code-files` MCP server (`andcode-files-mcp.py`), run under the host's python3
 * against a small project. Each search runs twice where it can: with the programs the guest ships
 * (ripgrep, fd) when the host has them, and with every program hidden, so the plain-Python fallback
 * an older guest uses gives the same answers. Skipped where python3 is missing.
 */
class FilesMcpScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File

    @Before
    fun setUp() {
        // Only whether python3 starts: a broken script must fail the tests, not skip them.
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        write(
            "app/Greeter.kt",
            "package demo",
            "",
            "interface Greeting {",
            "    fun text(): String",
            "}",
            "",
            "class Greeter(private val name: String) : Greeting {",
            "    override fun text(): String = \"Hello, \$name\"",
            "",
            "    private fun shout() = text().uppercase()",
            "}",
            "",
            "fun main() {",
            "    println(Greeter(\"phone\").text())",
            "}",
        )
        write(
            "tools/report.py",
            "import json",
            "",
            "",
            "class Report:",
            "    def render(self, rows):",
            "        return json.dumps(rows)",
            "",
            "",
            "def build_report(rows):",
            "    return Report().render(rows)",
        )
        write("web/app.ts", "export interface User { id: number }", "export function loadUser(id: number) {", "  return { id }", "}")
        write("config/settings.json", "{\"debug\": true}")
        write("notes.md", "Greeter says hello", "greeter in lower case")
    }

    @Test
    fun `the project map lists each source file with its top-level symbols and members`() {
        val map = tool("files_project_map", "{}")

        assertTrue(map, map.startsWith("3 source files under ."))
        assertTrue(map, map.contains("app/Greeter.kt\n  3: interface Greeting {\n    4: fun text(): String\n  7: class Greeter"))
        assertTrue(map, map.contains("    10: private fun shout() = text().uppercase()"))
        assertTrue(map, map.contains("tools/report.py\n  4: class Report:\n    5: def render(self, rows):\n  9: def build_report(rows):"))
        assertTrue(map, map.contains("web/app.ts\n  1: export interface User { id: number }\n  2: export function loadUser(id: number) {"))
        assertFalse("not a source file", map.contains("notes.md"))
    }

    @Test
    fun `the project map honours gitignore and its include globs and reply budget`() {
        assumeTrue("needs git", starts("git", "--version"))
        write(".gitignore", "generated/")
        write("generated/Big.kt", "class Generated")
        git("init", "-q")

        assertFalse(tool("files_project_map", "{}").contains("Generated"))
        val included = tool("files_project_map", """{"include": ["*.py"]}""")
        assertTrue(included, included.startsWith("1 source files under ."))
        val clipped = tool("files_project_map", """{"max_chars": 500, "max_files": 1}""")
        assertTrue(clipped, clipped.startsWith("3 source files under . (first 1 shown)\napp/Greeter.kt"))
    }

    @Test
    fun `the map of one file nests members under their class and gives line ranges`() {
        assertEquals(
            listOf(
                "app/Greeter.kt (6 symbols)",
                "interface Greeting  [3-5]  interface Greeting {",
                "  method text  [4-4]  fun text(): String",
                "class Greeter  [7-11]  class Greeter(private val name: String) : Greeting {",
                "  method text  [8-8]  override fun text(): String = \"Hello, \$name\"",
                "  method shout  [10-10]  private fun shout() = text().uppercase()",
                "function main  [13-15]  fun main() {",
            ).joinToString("\n"),
            tool("files_project_map", """{"path": "app/Greeter.kt"}"""),
        )
        assertEquals(
            listOf(
                "tools/report.py (3 symbols)",
                "class Report  [4-6]  class Report:",
                "  method render  [5-6]  def render(self, rows):",
                "function build_report  [9-10]  def build_report(rows):",
            ).joinToString("\n"),
            tool("files_project_map", """{"path": "tools/report.py"}"""),
        )
        assertEquals("notes.md: not a source file", toolText("files_project_map", """{"path": "notes.md"}""").substringBefore(" this"))
        // The old name, no longer listed, still answers.
        assertEquals(tool("files_project_map", """{"path": "app/Greeter.kt"}"""), tool("files_outline", """{"path": "app/Greeter.kt"}"""))
    }

    @Test
    fun `find symbol returns definitions only, exactly or by part of the name, filtered by kind`() {
        assertEquals(
            listOf(
                "2 definition(s) of 'text'",
                "app/Greeter.kt:4: method text in Greeting  fun text(): String",
                "app/Greeter.kt:8: method text in Greeter  override fun text(): String = \"Hello, \$name\"",
            ).joinToString("\n"),
            tool("files_find_symbol", """{"name": "text"}"""),
        )
        val partial = tool("files_find_symbol", """{"name": "report", "exact": false}""")
        assertTrue(partial, partial.startsWith("2 definition(s) of 'report'"))
        assertTrue(
            partial,
            partial.contains("tools/report.py:4: class Report") && partial.contains("tools/report.py:9: function build_report"),
        )
        assertTrue(tool("files_find_symbol", """{"name": "report", "exact": false, "kind": "class"}""").startsWith("1 definition(s)"))
        assertEquals(
            "No definition of 'nothing' found under ${project.canonicalPath}.",
            tool("files_find_symbol", """{"name": "nothing"}"""),
        )
    }

    @Test
    fun `find references lists whole-word uses by file and marks the definition`() {
        val expected =
            listOf(
                "3 use(s) of 'Greeter' in 2 file(s)",
                "Language servers are off in AndCode's settings, so these are name matches, comments and strings included.",
                "app/Greeter.kt",
                "  7: [definition] class Greeter(private val name: String) : Greeting {",
                "  14: println(Greeter(\"phone\").text())  — creates Greeter",
                "notes.md",
                "  1: Greeter says hello",
            ).joinToString("\n")
        assertEquals(expected, tool("files_find_references", """{"name": "Greeter"}""", setup = "os.environ['ANDCODE_LSP'] = '0'"))
        assertEquals(
            expected,
            tool("files_find_references", """{"name": "Greeter"}""", withoutPrograms = true, setup = "os.environ['ANDCODE_LSP'] = '0'"),
        )
    }

    @Test
    fun `search shows matches with context, file names or counts, the same without ripgrep`() {
        listOf(false, true).forEach { bare ->
            val content = tool("files_search", """{"pattern": "def \\w+", "context": 1}""", withoutPrograms = bare)
            assertEquals(
                listOf(
                    "2 match(es) in 1 file(s)",
                    "tools/report.py",
                    "  4- class Report:",
                    "  5:     def render(self, rows):",
                    "  6-         return json.dumps(rows)",
                    "  --",
                    "  8- ",
                    "  9: def build_report(rows):",
                    "  10-     return Report().render(rows)",
                ).joinToString("\n"),
                content,
            )
            // Smart case: a lower-case pattern ignores case.
            assertEquals(
                "4 match(es) in 2 file(s)\napp/Greeter.kt: 2\nnotes.md: 2",
                tool("files_search", """{"pattern": "greeter", "output": "count"}""", withoutPrograms = bare),
            )
            assertEquals(
                "2 match(es) in 1 file(s)\napp/Greeter.kt",
                tool(
                    "files_search",
                    """{"pattern": "Greeter(", "literal": true, "output": "files", "glob": ["*.kt"]}""",
                    withoutPrograms = bare,
                ),
            )
        }
    }

    @Test
    fun `search and references take fresh, which the tools list offers`() {
        assertEquals(
            tool("files_search", """{"pattern": "greeter", "output": "count"}"""),
            tool("files_search", """{"pattern": "greeter", "output": "count", "fresh": true}"""),
        )
        assertEquals(
            tool("files_find_references", """{"name": "Greeter"}"""),
            tool("files_find_references", """{"name": "Greeter", "fresh": true}"""),
        )
    }

    @Test
    fun `a folder outside a git work tree never starts an index server`() {
        // A stand-in tgrep that only records that it was started, so this runs without the real one.
        val bin = folder.newFolder("fake-bin")
        val started = File(bin, "started")
        File(bin, "tgrep").apply {
            writeText("#!/bin/sh\necho started >> '${started.canonicalPath}'\n")
            setExecutable(true)
        }
        val cache = folder.newFolder("tgrep-cache-outside")
        python(
            "import os",
            "from pathlib import Path",
            "os.environ['PATH'] = r'''${bin.canonicalPath}''' + os.pathsep + os.environ['PATH']",
            "os.environ['ANDCODE_TGREP_CACHE'] = r'''${cache.canonicalPath}'''",
            "os.environ['ANDCODE_TGREP_MIN_FILES'] = '1'",
            "print(m._tgrep_ready(Path(r'''${project.canonicalPath}''')))",
            "print(m._tgrep_ready(Path('/')))",
        )
        assertFalse(started.exists())
        assertTrue(cache.list().isNullOrEmpty())
    }

    @Test
    fun `with tgrep, a big enough project searches its index once it has caught up with every edit`() {
        assumeTrue("needs tgrep", starts("tgrep", "--version"))
        assumeTrue("needs git", starts("git", "--version"))
        git("init", "-q")
        val cache = folder.newFolder("tgrep-cache")
        val result =
            JSONObject(
                python(
                    "import json, os, time",
                    "os.chdir(r'''${project.canonicalPath}''')",
                    "os.environ['ANDCODE_TGREP_CACHE'] = r'''${cache.canonicalPath}'''",
                    "def search(pattern='Greeter', **extra):",
                    "    args = dict(pattern=pattern, output='files', **extra)",
                    "    request = {'name': 'files_search', 'arguments': args}",
                    "    reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                    "    return reply['result']['content'][0]['text']",
                    // A small project only uses ripgrep and starts no index server.
                    "small = search()",
                    "started_small = bool(os.listdir(r'''${cache.canonicalPath}'''))",
                    "os.environ['ANDCODE_TGREP_MIN_FILES'] = '1'",
                    "m._SIZES.clear()",
                    "indexed = search()",
                    "deadline = time.time() + 30",
                    "while m._LAST_SEARCH != 'index' and time.time() < deadline:",
                    "    time.sleep(0.2)",
                    "    indexed = search()",
                    "used_index = m._LAST_SEARCH",
                    // A file written just before a search is found in the index, not by reading the files.
                    "found = []",
                    "for i in range(5):",
                    "    with open(f'new{i}.kt', 'w') as f:",
                    "        f.write(f'val token = 1 // justwritten{i}')",
                    "    text = search(f'justwritten{i}')",
                    "    found.append(m._LAST_SEARCH == 'index' and f'new{i}.kt' in text)",
                    "markers = [n for n in os.listdir('.') if n.startswith('.andcode-index-sync')]",
                    "raw = search(fresh=False)",
                    "fresh = search(fresh=True)",
                    "fresh_source = m._LAST_SEARCH",
                    "pids = [child.pid for child in m._TGREP_CHILDREN]",
                    "m._stop_tgrep_servers()",
                    "def alive(pid):",
                    "    try:",
                    "        os.kill(pid, 0)",
                    "        return not open(f'/proc/{pid}/stat').read().split(') ')[1].startswith('Z')",
                    "    except OSError:",
                    "        return False",
                    "print(json.dumps({'small': small, 'started_small': started_small, 'indexed': indexed,",
                    "    'used_index': used_index, 'found': found, 'markers': markers, 'raw': raw, 'fresh': fresh,",
                    "    'fresh_source': fresh_source, 'servers': len(pids), 'alive': any(alive(pid) for pid in pids)}))",
                ),
            )
        val small = result.getString("small")
        assertFalse(result.getBoolean("started_small"))
        assertEquals("index", result.getString("used_index"))
        // An index that has caught up needs no note in the reply.
        assertEquals(small, result.getString("indexed"))
        assertEquals("[true,true,true,true,true]", result.getJSONArray("found").toString())
        assertEquals(0, result.getJSONArray("markers").length())
        val raw = result.getString("raw")
        assertTrue(raw, raw.endsWith("\nSearched the index without waiting for recent edits (fresh: false)."))
        assertEquals("ripgrep", result.getString("fresh_source"))
        // The index server this process started stops with it, so it never outlives the agent.
        assertEquals(1, result.getInt("servers"))
        assertFalse(result.getBoolean("alive"))
    }

    @Test
    fun `an index that does not catch up in time is skipped for a minute, and the marker is removed`() {
        val result =
            python(
                "import json, os, pathlib, time",
                "os.chdir(r'''${project.canonicalPath}''')",
                "top = pathlib.Path(r'''${project.canonicalPath}''')",
                "native = {'watcher_active': True, 'watch_mode_active': 'native'}",
                // The index server answers, but the marker never shows in time (an ignored file, a missed event).
                "m._tgrep_rpc = lambda *args: {'matches': []}",
                "os.environ['ANDCODE_TGREP_SYNC_MS'] = '50'",
                "m.TGREP_UNSYNCABLE_S = 0.3",
                "first = m._index_caught_up(top / 'index', top, native)",
                "listed = str(top) in m._UNSYNCABLE",
                "markers = [n for n in os.listdir('.') if n.startswith('.andcode-index-sync')]",
                // Listed: the next search reads the files at once, without a wait. Later the index is tried again.
                "soon = m._index_caught_up(top / 'index', top, native)",
                "time.sleep(0.4)",
                "m._tgrep_rpc = lambda *args: {'matches': [{'file': 'x'}]}",
                "later = m._index_caught_up(top / 'index', top, native)",
                "m._UNSYNCABLE.clear()",
                // A server that does not answer, or answers something else, is no reason to give up on the project.
                "m._tgrep_rpc = lambda *args: None",
                "gone = m._index_caught_up(top / 'index', top, native)",
                "gone_listed = str(top) in m._UNSYNCABLE",
                "m._tgrep_rpc = lambda *args: ['not an object']",
                "odd = m._index_caught_up(top / 'index', top, native)",
                "odd_listed = str(top) in m._UNSYNCABLE",
                // A folder that cannot hold the marker is given up on.
                "nowhere = top / 'nowhere'",
                "unwritable = m._index_caught_up(top / 'index', nowhere, native)",
                "unwritable_listed = str(nowhere) in m._UNSYNCABLE",
                "answers = [first, listed, markers, soon, later, gone, gone_listed, odd, odd_listed, unwritable, unwritable_listed]",
                "print(json.dumps(answers))",
            )
        assertEquals("[false, true, [], false, true, false, false, false, false, false, true]", result)
    }

    @Test
    fun `a server is trusted only when its status says its watcher is active and native`() {
        val result =
            python(
                "import json, os, pathlib",
                "os.chdir(r'''${project.canonicalPath}''')",
                "top = pathlib.Path(r'''${project.canonicalPath}''')",
                "native = {'watcher_active': True, 'watch_mode_active': 'native'}",
                // A server that would answer is not trusted unless it says so:
                // one that is not watching can be seconds behind, and one that does not say may be.
                "m._tgrep_rpc = lambda *args: {'matches': [{'file': 'x'}]}",
                "polling = m._index_caught_up(top / 'index', top, {'watcher_active': False, 'watch_mode_active': 'native'})",
                "unset = m._index_caught_up(top / 'index', top, {'watcher_active': True})",
                "caught_up = m._index_caught_up(top / 'index', top, native)",
                "markers = [n for n in os.listdir('.') if n.startswith('.andcode-index-sync')]",
                // For an instant after a marker file was removed the index can still hold it: never shown.
                "m._tgrep_ready = lambda root: ('tgrep', top / 'index', [], top, native)",
                "marker_hit = (str(top / '.andcode-index-sync-1-ab'), 1, 'andcode-sync-x', False)",
                "real_hit = (str(top / 'real.py'), 1, 'andcode-sync-x', False)",
                "m._rg_matches = lambda cmd, cwd: [marker_hit, real_hit]",
                "found, note = m._grep(top, top, ['-F'], 'andcode-sync-x', None)",
                "shown = [os.path.basename(match[0]) for match in found]",
                "print(json.dumps([polling, unset, caught_up, markers, shown, m._LAST_SEARCH, note]))",
            )
        assertEquals("[false, false, true, [], [\"real.py\"], \"index\", \"\"]", result)
    }

    @Test
    fun `find lists files by name, extension, size and age, the same without fd`() {
        listOf(false, true).forEach { bare ->
            val byName = tool("files_find", """{"name": ["*.kt", "*.ts"]}""", withoutPrograms = bare)
            assertTrue(byName, byName.startsWith("2 match(es) under "))
            assertTrue(byName, byName.contains("\napp/Greeter.kt  ") && byName.contains("\nweb/app.ts  "))
            val byExtension = tool("files_find", """{"extension": ["py"]}""", withoutPrograms = bare)
            assertTrue(byExtension, byExtension.contains("\ntools/report.py  ") && byExtension.startsWith("1 match(es)"))
            assertTrue(tool("files_find", """{"min_size": "1k"}""", withoutPrograms = bare).startsWith("No matching files"))
            assertTrue(tool("files_find", """{"changed_within": "1h"}""", withoutPrograms = bare).startsWith("5 match(es)"))
            assertTrue(tool("files_find", """{"type": "directory", "max_depth": 1}""", withoutPrograms = bare).startsWith("4 match(es)"))
        }
        File(project, "notes.md").setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3))
        assertTrue(tool("files_find", """{"changed_within": "2d"}""").startsWith("4 match(es)"))
        assertEquals("changed_within must look like 30m, 2h or 7d", toolText("files_find", """{"changed_within": "soon"}"""))
    }

    @Test
    fun `check reports syntax errors and conflict markers, and with changed only the changed files`() {
        write("tools/broken.py", "def broken(:", "    pass")
        write("config/bad.json", "{\"a\": 1,}")
        write("app/Merge.kt", "<<<<<<< HEAD", "val a = 1", "=======", "val a = 2", ">>>>>>> theirs")
        write("run.sh", "if true; then", "echo hi")

        val report = tool("files_check", """{"lint": false}""", setup = NO_TYPESCRIPT)
        val lines = report.lines()
        assertTrue(report, lines.first().startsWith("Checked 9 file(s) (2 json, 2 python, 1 shell); 4 problem(s)"))
        assertTrue(report, lines.first().contains("; 1 TypeScript/JSX file(s) not parsed: no TypeScript compiler installed"))
        assertTrue(report, lines.contains("app/Merge.kt: line 1: merge-conflict marker '<<<<<<<'"))
        // The wording of the reason depends on the Python version (3.13 names the trailing comma).
        assertTrue(report, lines.any { it.startsWith("config/bad.json: json syntax: line 1: ") })
        assertTrue(report, lines.any { it.startsWith("tools/broken.py: python syntax: line 1: ") })
        assertTrue(report, lines.any { it.startsWith("run.sh: shell syntax: ") })
        assertEquals(
            "Checked 1 file(s) (1 python); 0 problem(s)",
            tool("files_check", """{"paths": ["tools/report.py"], "lint": false}"""),
        )

        assumeTrue("needs git", starts("git", "--version"))
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.invalid", "commit", "-qm", "init")
        write("tools/report.py", "def changed(:")
        val changed = tool("files_check", """{"changed": true, "lint": false}""")
        assertTrue(changed, changed.startsWith("Checked 1 file(s) (1 python); 1 problem(s)\ntools/report.py: python syntax: line 1: "))
    }

    @Test
    fun `check runs the installed linters on files that parse, lint adds the project's own tools, and lists the problems`() {
        val bin = folder.newFolder("bin")
        // Stand-ins that answer in each linter's machine-readable format, so the test does not
        // depend on what the host has installed.
        fake(
            File(bin, "ruff"),
            "printf '['; sep=''",
            "for f in \"${'$'}@\"; do",
            "  case \"${'$'}f\" in *.py)",
            "    printf '%s{\"filename\": \"%s\", \"code\": \"F401\", ' \"${'$'}sep\" \"${'$'}f\"",
            "    printf '\"message\": \"unused import\", \"location\": {\"row\": 1, \"column\": 8}}'",
            "    sep=',';;",
            "  esac",
            "done",
            "printf ']'",
            "exit 1",
        )
        fake(
            File(bin, "shellcheck"),
            "for f in \"${'$'}@\"; do case \"${'$'}f\" in -*) ;; *)",
            "  echo \"${'$'}f:2:6: warning: Double quote to prevent globbing. [SC2086]\"",
            "  echo \"${'$'}f:2:1: note: only a note [SC2000]\";;",
            "esac; done",
            "exit 1",
        )
        fake(File(bin, "eslint"), "echo 'not the project eslint' >&2", "exit 2")
        fake(
            File(project, "node_modules/.bin/eslint"),
            "printf '[{\"filePath\": \"%s/web/app.ts\", \"messages\": [' \"$(pwd)\"",
            "printf '{\"ruleId\": \"no-var\", \"severity\": 2, \"message\": \"Unexpected var.\", \"line\": 3, \"column\": 3}, '",
            "printf '{\"ruleId\": null, \"severity\": 1, \"message\": \"File ignored because of a matching ignore pattern.\"}]}]'",
            "exit 1",
        )
        write(".eslintrc.json", "{}")
        write("run.sh", "#!/bin/sh", "echo ${'$'}1")
        write("tools/broken.py", "def broken(:")
        val path = "${bin.absolutePath}:${System.getenv("PATH")}"

        // files_check is read-only: it never runs the project's own eslint or one that loads its config.
        // Nor does it say "0 problem(s)" of a file nothing looked at.
        assertEquals(
            "Nothing checked in 1 file(s) (1 .ts): no syntax checker or linter for them ran; 1 TypeScript/JSX file(s) need a " +
                "TypeScript compiler (npm install -g typescript); only merge-conflict markers were looked for: 0 found\n" +
                "eslint not run: files_check runs nothing that loads the project's own code; use files_lint",
            tool("files_check", """{"paths": ["web/app.ts"], "linters": ["eslint"]}""", path = path, setup = NO_TYPESCRIPT),
        )
        // A file whose name looks like an option still reaches the linter as a file.
        write("--output-file=x.py", "import os")
        val dashed = tool("files_check", """{"paths": ["--output-file=x.py"], "linters": ["ruff"]}""", path = path)
        assertTrue(dashed, dashed.contains("\n--output-file=x.py:1:8: ruff: F401 unused import"))
        File(project, "--output-file=x.py").delete()

        val report = tool("files_lint", """{"linters": ["ruff", "shellcheck", "eslint"]}""", path = path, setup = NO_TYPESCRIPT)

        assertEquals(
            listOf(
                "Checked 7 file(s) (1 json, 2 python, 1 shell); 4 problem(s); 1 TypeScript/JSX file(s) not parsed: no TypeScript " +
                    "compiler installed (npm install -g typescript); linted with ruff (1), shellcheck (1), eslint (1)",
                "tools/broken.py: python syntax: line 1: " + report.lines()[1].substringAfter("python syntax: line 1: "),
                "run.sh:2:6: shellcheck: warning: Double quote to prevent globbing. [SC2086]",
                "tools/report.py:1:8: ruff: F401 unused import",
                "web/app.ts:3:3: eslint: Unexpected var. (no-var)",
            ).joinToString("\n"),
            report,
        )
        assertEquals(
            "Checked 1 file(s) (1 python); 1 problem(s); linted with ruff (1)\n" +
                "… 1 more problem(s); narrow paths or raise max_problems",
            tool("files_check", """{"paths": ["tools/report.py"], "linters": ["ruff"], "max_problems": 0}""", path = path),
        )
        assertEquals(
            "Checked 1 file(s) (1 shell); 0 problem(s)\nno shell linter installed (for example shellcheck)",
            tool("files_check", """{"paths": ["run.sh"], "linters": ["shellcheck"]}""", withoutPrograms = true),
        )
        assertEquals(
            "Checked 1 file(s) (1 python); 0 problem(s)\nruff skipped: out of time; check fewer files",
            tool(
                "files_check",
                """{"paths": ["tools/report.py"], "linters": ["ruff"]}""",
                path = path,
                setup = "m.LINT_BUDGET_S = 0",
            ),
        )
        assertEquals(
            "unknown linter(s) pylint; choose from ruff, flake8, shellcheck, eslint, ktlint, mypy, pyright, tsc",
            toolText("files_check", """{"linters": ["pylint"]}"""),
        )
    }

    @Test
    fun `check parses TypeScript and JSX without a tsconfig, with the TypeScript compiler installed`() {
        val lib = python("print(m._typescript_lib() or '')")
        assumeTrue("needs node and a global TypeScript", lib.isNotEmpty())
        write("web/view.tsx", "export const View = () => <div>{1}</div>;", "function (")
        write("web/broken.mts", "let x = ;")
        write("web/list.jsx", "export const List = () => <ul></ul>;")

        val report = tool("files_check", """{"paths": ["web"], "lint": false}""")

        assertEquals(
            listOf(
                "Checked 4 file(s) (1 jsx, 3 typescript); 2 problem(s)",
                "web/broken.mts: typescript syntax: line 1: Expression expected.",
                "web/view.tsx: typescript syntax: line 2: Identifier expected.",
            ).joinToString("\n"),
            report,
        )
    }

    @Test
    fun `structural search says how to get ast-grep when it is missing`() {
        assertEquals(
            "ast-grep is not installed in this environment. Install it with `npm install -g @ast-grep/cli` " +
                "(needs Node.js), or use files_search instead.",
            toolText("files_structural_search", """{"pattern": "text()", "language": "kotlin"}""", withoutPrograms = true),
        )
    }

    @Test
    fun `the server lists its tools, not all read-only, and reports bad calls as tool errors`() {
        val replies =
            serve(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"files_outline","arguments":{"path":"missing.kt"}}}""",
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"files_nope","arguments":{}}}""",
                """{"jsonrpc":"2.0","id":5,"method":"nope"}""",
            ).map(::JSONObject)
                // Tool calls run on worker threads, so their replies can come after a later reply.
                .associateBy { it.getInt("id") }

        assertEquals(setOf(1, 2, 3, 4, 5), replies.keys)
        val result = { id: Int -> replies.getValue(id).getJSONObject("result") }
        assertEquals("and-code-files", result(1).getJSONObject("serverInfo").getString("name"))
        assertEquals("2025-06-18", result(1).getString("protocolVersion"))
        val tools = result(2).getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertEquals(
            listOf(
                "files_project_map",
                "files_find_symbol",
                "files_find_references",
                "files_search",
                "files_find",
                "files_check",
                "files_lint",
                "files_structural_search",
                "files_impact",
                "files_callees",
                "files_call_path",
                "files_find_implementations",
                "files_read_symbol",
                "files_read_slices",
                "files_git_diff",
                "files_git_history",
                "files_git_blame",
                "files_run_tests",
                "files_test_results",
                "files_edit",
                "files_apply_patch",
                "files_structural_replace",
                "files_rename_symbol",
                "files_repo_profile",
                "files_repo_note",
            ),
            names,
        )
        val writers = setOf("files_edit", "files_apply_patch", "files_structural_replace", "files_rename_symbol")
        (0 until tools.length()).forEach {
            val annotations = tools.getJSONObject(it).getJSONObject("annotations")
            // files_lint and the test runner run project code, the editors write files and the repository
            // note is kept for later chats, so a client asks before any of them.
            val notReadOnly = setOf("files_lint", "files_run_tests", "files_test_results", "files_repo_note") + writers
            assertEquals(names[it] !in notReadOnly, annotations.getBoolean("readOnlyHint"))
            assertEquals(names[it] in writers, annotations.getBoolean("destructiveHint"))
        }
        // A Codex side question never asks, so it may call exactly the read-only tools.
        val readOnly = (0 until tools.length()).filter { tools.getJSONObject(it).getJSONObject("annotations").getBoolean("readOnlyHint") }
        assertEquals(readOnly.map(names::get), CodexMcp.SIDE_QUESTION_FILES_TOOLS)
        val missing = result(3)
        assertTrue(missing.getBoolean("isError"))
        assertEquals("no such file or directory: missing.kt", missing.getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(result(4).getBoolean("isError"))
        assertEquals(-32601, replies.getValue(5).getJSONObject("error").getInt("code"))
    }

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    /** A shell script at [file] that runs [lines]. */
    private fun fake(
        file: File,
        vararg lines: String,
    ) {
        file.parentFile?.mkdirs()
        file.writeText((listOf("#!/bin/sh") + lines).joinToString("\n", postfix = "\n"))
        check(file.setExecutable(true))
    }

    private fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        path: String? = null,
        setup: String = "",
    ): String {
        val reply = JSONObject(callTool(name, arguments, withoutPrograms, path, setup))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** A tool's reply text, error or not. */
    private fun toolText(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
    ): String = JSONObject(callTool(name, arguments, withoutPrograms)).getJSONArray("content").getJSONObject(0).getString("text")

    private fun callTool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean,
        path: String? = null,
        setup: String = "",
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            "os.chdir(r'''${project.canonicalPath}''')",
            if (path != null) "os.environ['PATH'] = r'''$path'''" else "",
            setup,
            // Hides ripgrep, fd, ctags, node and ast-grep, as on a guest that lacks them.
            if (withoutPrograms) "m._which = lambda *names: None" else "",
            "request = json.loads(r'''$request''')",
            "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
            "print(json.dumps(reply['result']))",
        )
    }

    /** Feeds [requests] to the server's stdio loop and returns its reply lines. */
    private fun serve(vararg requests: String): List<String> {
        val input = folder.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val process =
            ProcessBuilder("python3", "-I", "-B", script.absolutePath)
                .directory(project)
                .redirectInput(input)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.lines().filter(String::isNotBlank)
    }

    /** Loads the script as module `m` and runs [lines], returning what they printed. */
    private fun python(vararg lines: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the script must not leave a __pycache__ beside it in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        /** Hides the TypeScript compiler, so a reply does not depend on whether the host has one. */
        const val NO_TYPESCRIPT = "m._typescript_lib = lambda: None"

        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
