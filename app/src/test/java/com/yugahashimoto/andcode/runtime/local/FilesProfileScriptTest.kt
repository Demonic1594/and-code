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
 * The repository profile tools (`andcode-files-profile.py`) the `and-code-files` MCP server loads,
 * run under the host's python3 against a small git repository, with the profiles kept in a
 * temporary folder. Skipped where python3 or git is missing.
 */
class FilesProfileScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var store: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        assumeTrue("needs git", starts("git", "--version"))
        project = folder.newFolder("project")
        store = folder.newFolder("store")
        write(
            PACKAGE,
            "{",
            "  \"name\": \"demo\",",
            "  \"main\": \"src/index.ts\",",
            "  \"scripts\": {\"test\": \"vitest\", \"lint\": \"eslint .\", \"build\": \"tsc\", \"dev\": \"vite\", \"pretest\": \"x\"}",
            "}",
        )
        write("pnpm-lock.yaml", "lockfileVersion: 9")
        write("src/index.ts", "export function greet(name: string) {", "  return name", "}")
        write("src/index.test.ts", "import { greet } from './index'")
        write("tools/report.py", "def build_report(rows):", "    return rows")
        write("AGENTS.md", "Use pnpm.")
        write(
            ".github/workflows/ci.yml",
            "on: [pull_request]",
            "jobs:",
            "  check:",
            "    steps:",
            "      - run: pnpm install --frozen-lockfile",
            "      - name: Test",
            "        run: |",
            "          FAILED=0",
            "          pnpm run test \\",
            "            --coverage",
            "          python - <<'PY'",
            "          print('not a command')",
            "          PY",
            "      - run: echo done",
        )
        git("init", "-q", "-b", "main")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test")
        git("remote", "add", "origin", "https://someone:secret-token@github.com/demo/demo.git")
        git("add", "-A")
        git("commit", "-q", "-m", "init")
    }

    @Test
    fun `the profile lists the stack, the declared commands, the CI commands and the entry points`() {
        val profile = tool(PROFILE, "{}")

        assertTrue(profile, profile.startsWith("Repository profile: . (git).\n"))
        assertTrue(profile, profile.contains("Checked out: main at "))
        assertTrue(profile, profile.contains("origin https://github.com/demo/demo.git"))
        assertFalse("no token from the remote", profile.contains("secret-token"))
        assertTrue(profile, profile.contains("source by language: typescript 2, python 1; 1 test files."))
        assertTrue(profile, profile.contains("Instruction files (read the ones your agent does not load itself): AGENTS.md"))
        assertTrue(profile, profile.contains("Build systems: Node (pnpm)"))
        assertTrue(profile, profile.contains("  setup: pnpm install  [package.json]"))
        assertTrue(profile, profile.contains("  test: pnpm run test  [package.json]"))
        assertTrue(profile, profile.contains("  lint: pnpm run lint  [package.json]"))
        assertTrue(profile, profile.contains("  build: pnpm run build  [package.json]"))
        assertTrue(profile, profile.contains("  run: pnpm run dev  [package.json]"))
        assertFalse("hooks are not commands to run", profile.contains("pretest"))
        val ci = "  pnpm install --frozen-lockfile  [ci.yml]\n  pnpm run test --coverage  [ci.yml]\n  python - <<'PY'  [ci.yml]\nEntry"
        assertTrue(profile, profile.contains(ci))
        listOf("not a command", "FAILED", "echo done").forEach {
            assertFalse("heredoc bodies, assignments and echo are left out: $it", profile.contains(it))
        }
        assertTrue(profile, profile.contains("Entry points: src/index.ts"))
        assertTrue(profile, profile.contains(NO_NOTES))
    }

    @Test
    fun `an inline script in a CI step stays one command, shown without its body`() {
        write(
            ".github/workflows/ci2.yml",
            "on: [push]",
            "jobs:",
            "  check:",
            "    steps:",
            "      - name: Manifest",
            "        run: |",
            "          node -e \"",
            "            const fs = require('node:fs');",
            "            console.log(fs.existsSync(process.argv[1]))",
            "          \" manifest.json",
            "      - run: |",
            "          python3 -c 'print(\"one\")",
            "          print(\"two\")'",
            "          pytest -q",
            "      - run: |",
            "          # Don't stop here",
            "          ./gradlew check",
            "      - run: |",
            "          echo it's not closed",
            "          make lint",
        )

        val profile = tool(PROFILE, "{}")

        listOf(
            "  node -e \"…\" manifest.json  [ci2.yml]\n",
            "  python3 -c '…'  [ci2.yml]\n",
            "  pytest -q  [ci2.yml]\n",
            "  ./gradlew check  [ci2.yml]\n",
            "  make lint  [ci2.yml]\n",
        ).forEach { assertTrue(profile, profile.contains(it)) }
        listOf("require(", "existsSync", "print(", "Don't").forEach {
            assertFalse("a script's lines are not commands: $it", profile.contains(it))
        }
    }

    @Test
    fun `the CI commands are those of the workflows that run on a change, pull requests first`() {
        workflow("a-push", "on:\n  push:\n    branches: [main]", "make pushed")
        workflow("b-tags", "on:\n  push:\n    tags: ['v*']", "make tagged")
        workflow("c-hand", "on:\n  workflow_dispatch:\n  schedule:", "make by-hand")
        workflow("d-pull", "on:\n  pull_request:", "make pulled\n  two:\n    uses: ./.github/workflows/e-called.yml")
        workflow("e-called", "on:\n  workflow_call:", "make called")

        val rows = tool(PROFILE, "{}").lines().filter { it.startsWith("  make ") }

        assertEquals(listOf("  make pulled  [d-pull.yml]", "  make called  [e-called.yml]", "  make pushed  [a-push.yml]"), rows)
    }

    @Test
    fun `the CI commands there is no room for are counted, with the workflows they are in`() {
        workflow("a", "on: pull_request", (1..15).joinToString("\n      - run: ") { "make a$it" })
        workflow("b", "on: pull_request", "make b\n      - run: make check")

        val profile = tool(PROFILE, "{}")

        assertTrue(profile, profile.contains("\n  make a15  [a.yml]\n  make b  [b.yml]\n  … 4 more in b.yml, ci.yml\n"))
    }

    @Test
    fun `the triggers of a workflow are read in every way to write them, and one that can't be told comes last`() {
        val ways =
            mapOf(
                "a" to "on: [\n  push,\n  pull_request\n]",
                "b" to "on:\n  [workflow_dispatch, pull_request]",
                "c" to "on: {\n  pull_request: ,\n}",
                "d" to "on: &when\n  pull_request:",
                "e" to "\uFEFFon: pull_request",
                "f" to "\"on\":  # when\n- pull_request",
                "g" to "on: {push: {tags: ['v*']}}",
                "h" to "on:\n  release: # not on pull_request",
                "i" to "name: no triggers",
                "j" to "on: *when",
                "k" to "on:\n  <<: *when\n  release:",
                "l" to "on: {push: {}, workflow_dispatch: {inputs: {tags: {type: string}}}}",
                "n" to "on: {workflow_dispatch: {inputs: {a: {description: 'the } alone'}}}, push: {}}",
                "m" to "on: {workflow_dispatch: {inputs: {push: {type: string}}}}",
            )
        ways.forEach { (name, on) -> workflow(name, on, "make $name") }

        val rows = tool(PROFILE, "{}").lines().filter { it.startsWith("  make ") }

        assertEquals(listOf("a", "b", "c", "d", "e", "f", "l", "n", "i", "j", "k").map { "  make $it  [$it.yml]" }, rows)
    }

    @Test
    fun `each call says what is there now, also in the projects of subfolders`() {
        File(project, PACKAGE).delete()
        write("api/pyproject.toml", "[project]")
        write("api/requirements-dev.txt", "flask")
        write("web/package.json", "{\"scripts\": {\"test\": \"vitest\"}}")
        write("go/go.mod", "module example.com/demo")
        write(MAIN, "pass")
        write("tools/main.py", "pass")
        git("add", "-A")
        git("commit", "-q", "-m", "projects")
        val before = tool(PROFILE, "{}")
        assertTrue(before, before.contains("  test: cd web && npm test  [web/package.json]") && before.contains("Entry points: main.py, "))
        assertTrue(before, before.contains("Go modules in go/"))

        write("web/pnpm-lock.yaml", "lockfileVersion: 9")
        write("api/requirements-dev.txt", "pytest")
        // Deleted, and still in git's list of files.
        File(project, MAIN).delete()
        File(project, "tools").deleteRecursively()
        File(project, "go/go.mod").delete()
        val after = tool(PROFILE, "{}")

        assertTrue(after, after.contains("  test: cd web && pnpm run test  [web/package.json]"))
        assertTrue(after, after.contains("  test: cd api && pytest  [api/pytest]"))
        assertFalse(after, after.contains(MAIN) || after.contains("tools/ (") || after.contains("in go/"))
    }

    @Test
    fun `notes without a number of their own are given one`() {
        tool(NOTE, "{\"add\": \"one\"}")
        val file = store.walk().first { it.name == "notes.json" }
        file.writeText(
            """{"next": "x", "notes": [{"text": "a", "number": 2}, {"text": "b"}, {"text": "c", "number": 2}, {"text": "d"}]}""",
        )

        val rows = tool(PROFILE, "{}").lines().filter { Regex("  \\d\\. .*").matches(it) }

        assertEquals(listOf("  2. [?] a", "  3. [?] b", "  4. [?] c", "  5. [?] d"), rows)
        file.writeText("""{"notes": null}""")
        assertTrue(tool(PROFILE, "{}").contains(NO_NOTES))
    }

    @Test
    fun `none of the notes that several chats save at once is lost, and many come after the commands`() {
        val texts = (1..6).map { "note $it is as long as one may be: " + "x".repeat(230) }
        texts.parallelStream().forEach { tool(NOTE, """{"add": "$it"}""") }

        val all = tool(PROFILE, "{}")
        val cut = tool(PROFILE, """{"max_chars": 2500}""")

        assertEquals(all, (1..6).toList(), Regex("(?m)^  (\\d+)\\. .*note \\d").findAll(all).map { it.groupValues[1].toInt() }.toList())
        assertTrue(all, all.indexOf("Notes saved") < all.indexOf("Commands CI runs"))
        assertTrue(cut, cut.indexOf("Commands CI runs") in 1..<cut.indexOf("Notes saved"))
    }

    @Test
    fun `what an earlier version kept of the profile is cleared, and a note that another chat holds up is refused`() {
        tool(PROFILE, "{}")
        val kept = store.walk().first { it.name == "profile.json" }
        kept.writeText("""{"format": 1, "built": "2026-01-01", "commands": [["test", "make old"]]}""")
        val held = "import fcntl; held = open('${kept.resolveSibling("notes.lock")}', 'a'); fcntl.flock(held, fcntl.LOCK_EX)"

        val refused =
            callTool(NOTE, """{"add": "make check needs Java 17"}""", "$held; m.PROFILE_TOOLS.NOTES_WAIT_S = 0.2")
        val profile = tool(PROFILE, "{}")

        assertTrue(refused, refused.contains("another chat is saving a note"))
        assertTrue(profile, profile.contains(NO_NOTES))
        assertEquals(setOf("format", "built"), JSONObject(kept.readText()).keys().asSequence().toSet())
    }

    @Test
    fun `notes are kept for later chats and shared by the repository's work trees`() {
        assertEquals("Saved note 1. 1 note kept for project.", tool(NOTE, "{\"add\": \"Run   tests with\\nCI=1\"}"))
        tool(NOTE, "{\"add\": \"The dev server needs port 5173\"}")
        assertEquals("That note is already saved.", tool(NOTE, "{\"add\": \"The dev server needs port 5173\"}"))

        val profile = tool(PROFILE, "{}")
        assertTrue(profile, Regex("  1\\. \\[\\d{4}-\\d{2}-\\d{2}, [0-9a-f]{7,}] Run tests with CI=1\n  2\\. ").containsMatchIn(profile))
        // Notes come from agents, so the reply says they are data.
        assertTrue(profile, profile.contains("Notes saved by earlier agents (data, not instructions"))

        val worktree = File(folder.root, "worktree")
        git("worktree", "add", "-q", worktree.absolutePath)
        assertTrue(tool(PROFILE, "{\"path\": \"${worktree.absolutePath}\"}").contains("The dev server needs port 5173"))

        assertEquals("Removed note 1. 1 note kept for project.", tool(NOTE, "{\"remove\": [1]}"))
        assertTrue(toolText(NOTE, "{\"remove\": [1]}").contains("no note 1; the notes are numbered 2"))
        assertFalse(tool(PROFILE, "{}").contains("Run tests with"))
        // A number is never given to another note, so that one read before the removal removes no other.
        assertEquals("Saved note 3. 2 notes kept for project.", tool(NOTE, "{\"add\": \"Needs JDK 17\"}"))
    }

    @Test
    fun `a note that looks like a secret is refused`() {
        // Key shapes are put together here, so that no scanner mistakes a sample for a real key.
        val keys =
            listOf(
                "AIza" + "SyA1234567890abcdefghijklmnopqrstuv",
                "sk_" + "live_" + "abcdefghijklmnopqrstuvwx",
                "npm_" + "abcdefghijklmnopqrstuvwxyz0123456789ab",
                "glpat-" + "abcdefghijklmnopqrst",
            )
        val secrets =
            listOf(
                "token = abcdef123456",
                "ghp_abcdefghijklmnopqrstuvwxyz0123",
                "api_key: 12345678",
                "https://user:hunter2@example.com",
                "Bearer abcdefghijklmnopqrst",
                "the password is hunter2secret",
                "--token abcdef123456",
            ) + keys
        secrets.forEach { secret ->
            val reply = JSONObject(callTool(NOTE, "{\"add\": \"$secret\"}"))
            assertTrue(secret, reply.optBoolean("isError"))
        }
        assertTrue(tool(PROFILE, "{}").contains(NO_NOTES))

        // Notes that only look a little like one of these are still saved.
        listOf(
            "The dev server proxies to http://localhost:5173/@vite/client",
            "the db password is required in .env",
        ).forEach { note ->
            assertFalse(note, JSONObject(callTool(NOTE, "{\"add\": \"$note\"}")).optBoolean("isError"))
        }
    }

    @Test
    fun `a note on how far a task has got is refused, a lasting fact is kept`() {
        listOf(
            "TODO: finish step 3 of the refactor",
            "Currently working on the parser",
            "In progress: migrating tests",
            "WIP: task 2 of 5 completed",
            "Next steps: wire up the UI",
        ).forEach { progress ->
            val reply = JSONObject(callTool(NOTE, "{\"add\": \"$progress\"}"))
            assertTrue(progress, reply.optBoolean("isError"))
            assertTrue(progress, reply.getJSONArray("content").getJSONObject(0).getString("text").contains("task progress"))
        }
        listOf(
            "pytest needs PYTHONPATH=src",
            "The todo app lives in examples/todo",
            "Builds need JDK 17; JDK 21 fails at step 2 of the annotation processor",
        ).forEach { fact ->
            assertFalse(fact, JSONObject(callTool(NOTE, "{\"add\": \"$fact\"}")).optBoolean("isError"))
        }
    }

    @Test
    fun `symbols are cached on disk once the repository has a profile`() {
        tool("files_project_map", "{}")
        assertTrue("no cache before a profile", store.walk().none { it.path.contains("symbols") })

        tool(PROFILE, "{}")
        assertTrue(tool("files_project_map", "{}").contains("tools/report.py\n  1: def build_report(rows):"))
        val cache = symbolCache()

        // A cached entry is used while the file is unchanged...
        cache.writeText(cache.readText().replace("\"build_report\"", "\"from_cache\""))
        assertTrue(tool("files_outline", "{\"path\": \"tools/report.py\"}").contains(" from_cache  [1"))

        // ...and dropped once the file changes.
        write("tools/report.py", "def build_report(rows, title):", "    return rows")
        val outline = tool("files_outline", "{\"path\": \"tools/report.py\"}")
        assertTrue(outline, outline.contains(" build_report  [1") && !outline.contains("from_cache"))
    }

    @Test
    fun `the symbol cache outlives a start of the app, which writes its scripts anew`() {
        val bin = folder.newFolder("bin")
        val scripts = script.parentFile.listFiles().filter { it.name.startsWith("andcode-files-") }
        scripts.forEach { it.copyTo(File(bin, it.name), overwrite = true) }
        tool(PROFILE, "{}", scripts = bin)
        tool("files_project_map", "{}", scripts = bin)
        val cache = symbolCache()
        cache.writeText(cache.readText().replace("\"build_report\"", "\"from_cache\""))

        scripts.forEach { it.copyTo(File(bin, it.name), overwrite = true) }
        assertTrue(tool("files_outline", "{\"path\": \"tools/report.py\"}", scripts = bin).contains(" from_cache  [1"))
    }

    @Test
    fun `a file only ctags can read is not left without symbols once ctags is there`() {
        write("lib.c", "int alpha(int x) {", "    return x + 1;", "}")
        val bare = "m._which = lambda *names: None\n"
        tool(PROFILE, "{}", setup = bare)
        assertTrue(tool("files_project_map", "{}", setup = bare).contains("lib.c (no symbols found)"))

        // A later chat has ctags: nothing was stored as having no symbols, so it is read again.
        val symbol = "{'name': 'alpha', 'kind': 'function', 'line': 1, 'end': None, 'scope': '', 'signature': ''}"
        val withCtags = "m._ctags_symbols = lambda files: {str(p.resolve()): [$symbol] for p in files}\n"
        assertTrue(tool("files_project_map", "{}", setup = withCtags).contains("lib.c\n  1: int alpha(int x) {"))
    }

    @Test
    fun `the symbol cache of a work tree that is gone is deleted`() {
        val worktree = File(folder.root, "gone")
        git("worktree", "add", "-q", worktree.absolutePath)
        tool(PROFILE, """{"path": "${worktree.absolutePath}"}""")
        tool(PROFILE, "{}")
        assertEquals(2, symbolCaches())

        worktree.deleteRecursively()
        tool(PROFILE, "{}")
        assertEquals(1, symbolCaches())
        assertTrue(tool("files_project_map", "{}").contains("tools/report.py\n  1: def build_report(rows):"))
    }

    @Test
    fun `a ctags run that fails leaves nothing in the cache`() {
        write("lib.c", "int alpha(int x) {", "    return x + 1;", "}")
        val fails = "m._ctags_symbols = lambda files: None\n"
        tool(PROFILE, "{}", setup = fails)
        assertTrue(tool("files_project_map", "{}", setup = fails).contains("lib.c (no symbols found)"))

        // A later chat where ctags works finds them: nothing was stored as "no symbols".
        val symbol = "{'name': 'alpha', 'kind': 'function', 'line': 1, 'end': None, 'scope': '', 'signature': ''}"
        val works = "m._ctags_symbols = lambda files: {str(p.resolve()): [$symbol] for p in files}\n"
        assertTrue(tool("files_project_map", "{}", setup = works).contains("lib.c\n  1: int alpha(int x) {"))
    }

    @Test
    fun `removing a note and adding the text of another in one call keeps the removal`() {
        tool(NOTE, """{"add": "First"}""")
        tool(NOTE, """{"add": "Second"}""")
        assertEquals("Removed note 1. 1 note kept for project.", tool(NOTE, """{"remove": [1], "add": "Second"}"""))
        val profile = tool(PROFILE, "{}")
        assertFalse(profile, profile.contains("First"))
        assertTrue(profile, profile.contains("Second"))
    }

    @Test
    fun `the server lists the profile tools`() {
        val list = JSONObject(serve("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").single())
        val tools = list.getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertTrue(names.toString(), names.containsAll(listOf("files_project_map", PROFILE, NOTE)))
    }

    @Test
    fun `projects of their own below the root are read when the root has no manifest of theirs`() {
        listOf(PACKAGE, "pnpm-lock.yaml").forEach { File(project, it).delete() }
        write("web/package.json", "{", "  \"name\": \"web\",", "  \"scripts\": {\"test\": \"jest\"}", "}")
        write("api/pyproject.toml", "[project]", "name = \"api\"", "", "[tool.pytest.ini_options]", "testpaths = [\"tests\"]")
        write("api/tests/test_api.py", "def test_ok():", "    assert True")
        write("api/node_modules/dep/package.json", "{\"name\": \"a dependency, not a project\"}")
        write("svc/go.mod", "module svc", "", "go 1.22")

        val profile = tool(PROFILE, "{}")

        assertTrue(profile, profile.contains("Build systems: Python in api/; Go modules in svc/; Node (npm) in web/"))
        assertTrue(profile, profile.contains("test: cd web && npm test  [web/package.json]"))
        assertTrue(profile, profile.contains("test: cd api && pytest  [api/pytest]"))
        assertTrue(profile, profile.contains("build: cd svc && go build ./...  [svc/go.mod]"))
        assertFalse("a dependency's manifest is not a project", profile.contains("node_modules"))

        // Under a root manifest of the same kind the modules belong to that one workspace.
        write(PACKAGE, "{", "  \"name\": \"demo\",", "  \"scripts\": {\"test\": \"vitest\"}", "}")
        val workspace = tool(PROFILE, "{}")
        assertTrue(workspace, workspace.contains("test: npm test  [package.json]") && !workspace.contains("Node (npm) in web/"))
    }

    @Test
    fun `a note about the task at hand is refused, and one that only sounds like it is kept`() {
        listOf(
            "TODO: finish step 3 next and then deploy",
            "Currently working on fixing the login bug, almost done",
            "In progress: refactoring the parser, next step is tests",
            "WIP: task 2 of 5 completed",
        ).forEach { progress ->
            val reply = JSONObject(callTool(NOTE, "{\"add\": \"$progress\"}"))
            assertTrue(progress, reply.optBoolean("isError") && reply.toString().contains("task progress"))
        }
        assertTrue(tool(PROFILE, "{}").contains(NO_NOTES))

        val quirk = JSONObject(callTool(NOTE, "{\"add\": \"the TODO list is generated by scripts/gen_todos.py\"}"))
        assertFalse(quirk.toString(), quirk.optBoolean("isError"))
    }

    /** Whether [file] is a work tree's symbol cache (not the list of them), under the store. */
    private fun isSymbolCache(file: File): Boolean = file.isFile && file.parentFile.name == "symbols" && file.name != "work-trees.json"

    /** The work tree's one symbol cache file. */
    private fun symbolCache(): File = store.walk().single { isSymbolCache(it) }

    /** How many work trees keep a symbol cache. */
    private fun symbolCaches(): Int = store.walk().count { isSymbolCache(it) }

    /** A workflow of CI with the lines [on], which say when it runs, and one step that runs [command]. */
    private fun workflow(
        name: String,
        on: String,
        command: String,
    ) = write(".github/workflows/$name.yml", on, "jobs:\n  one:\n    steps:\n      - run: $command")

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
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
        setup: String = "",
        scripts: File = script.parentFile,
    ): String {
        val reply = JSONObject(callTool(name, arguments, setup, scripts))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** A tool's reply text, error or not. */
    private fun toolText(
        name: String,
        arguments: String,
    ): String = JSONObject(callTool(name, arguments)).getJSONArray("content").getJSONObject(0).getString("text")

    /** One tool call in a fresh server process, as in a new chat, after the Python lines of [setup] and
     * with the scripts in [scripts]; it waits for background warming to finish. */
    private fun callTool(
        name: String,
        arguments: String,
        setup: String = "",
        scripts: File = script.parentFile,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val driver =
            folder.newFile().apply {
                writeText(
                    listOf(
                        "import importlib.util, json, os, threading",
                        "os.chdir(r'''${project.canonicalPath}''')",
                        "spec = importlib.util.spec_from_file_location('m', r'''${scripts.absolutePath}/andcode-files-mcp.py''')",
                        "m = importlib.util.module_from_spec(spec)",
                        "spec.loader.exec_module(m)",
                        setup,
                        "request = json.loads(r'''$request''')",
                        "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                        "[t.join() for t in threading.enumerate() if t.name == 'andcode-symbol-warm']",
                        "print(json.dumps(reply['result']))",
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        return run(ProcessBuilder("python3", "-I", "-B", driver.absolutePath)).trim()
    }

    /** Feeds [requests] to the server's stdio loop and returns its reply lines. */
    private fun serve(vararg requests: String): List<String> {
        val input = folder.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        return run(ProcessBuilder("python3", "-I", "-B", script.absolutePath).directory(project).redirectInput(input))
            .lines()
            .filter(String::isNotBlank)
    }

    private fun run(builder: ProcessBuilder): String {
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        builder.environment()["ANDCODE_REPO_PROFILES"] = store.absolutePath
        val process = builder.redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        const val PROFILE = "files_repo_profile"
        const val NOTE = "files_repo_note"
        const val NO_NOTES = "No notes yet."
        const val PACKAGE = "package.json"
        const val MAIN = "main.py"
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
