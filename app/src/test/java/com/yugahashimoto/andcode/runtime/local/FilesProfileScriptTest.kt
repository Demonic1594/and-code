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
            "package.json",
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
        val profile = tool("files_repo_profile", "{}")

        assertTrue(profile, profile.startsWith("Repository profile: . (git), built now"))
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
        assertTrue(profile, profile.contains("No notes yet."))
    }

    @Test
    fun `the profile is kept until a manifest or the commit changes`() {
        tool("files_repo_profile", "{}")

        assertTrue(tool("files_repo_profile", "{}").contains(", kept from "))
        write("Makefile", "test:", "\tpytest")
        assertTrue(tool("files_repo_profile", "{}").contains("rebuilt now, the repository changed since"))
        assertTrue(tool("files_repo_profile", "{}").contains("  test: make test  [Makefile]"))
        git("add", "-A")
        git("commit", "-q", "-m", "make")
        assertTrue(tool("files_repo_profile", "{}").contains("rebuilt now"))
        assertTrue(tool("files_repo_profile", "{\"refresh\": true}").contains("rebuilt now as asked"))
    }

    @Test
    fun `notes are kept for later chats and shared by the repository's work trees`() {
        assertEquals("Saved note 1. 1 note kept for project.", tool("files_repo_note", "{\"add\": \"Run   tests with\\nCI=1\"}"))
        tool("files_repo_note", "{\"add\": \"The dev server needs port 5173\"}")
        assertEquals("That note is already saved.", tool("files_repo_note", "{\"add\": \"The dev server needs port 5173\"}"))

        val profile = tool("files_repo_profile", "{}")
        assertTrue(profile, Regex("  1\\. \\[\\d{4}-\\d{2}-\\d{2}, [0-9a-f]{7,}] Run tests with CI=1\n  2\\. ").containsMatchIn(profile))

        val worktree = File(folder.root, "worktree")
        git("worktree", "add", "-q", worktree.absolutePath)
        assertTrue(tool("files_repo_profile", "{\"path\": \"${worktree.absolutePath}\"}").contains("The dev server needs port 5173"))

        assertEquals("Removed note 1. 1 note kept for project.", tool("files_repo_note", "{\"remove\": [1]}"))
        assertTrue(toolText("files_repo_note", "{\"remove\": [5]}").contains("no note 5; there are 1"))
        assertFalse(tool("files_repo_profile", "{}").contains("Run tests with"))
    }

    @Test
    fun `a note that looks like a secret is refused`() {
        listOf("token = abcdef123456", "ghp_abcdefghijklmnopqrstuvwxyz0123", "api_key: 12345678").forEach { secret ->
            val reply = JSONObject(callTool("files_repo_note", "{\"add\": \"$secret\"}"))
            assertTrue(secret, reply.optBoolean("isError"))
        }
        assertTrue(tool("files_repo_profile", "{}").contains("No notes yet."))
    }

    @Test
    fun `symbols are cached on disk once the repository has a profile`() {
        tool("files_project_map", "{}")
        assertTrue("no cache before a profile", store.walk().none { it.path.contains("symbols") })

        tool("files_repo_profile", "{}")
        assertTrue(tool("files_project_map", "{}").contains("tools/report.py\n  1: def build_report(rows):"))
        val cache = store.walk().single { it.isFile && it.parentFile.name == "symbols" }

        // A cached entry is used while the file is unchanged...
        cache.writeText(cache.readText().replace("\"build_report\"", "\"from_cache\""))
        assertTrue(tool("files_outline", "{\"path\": \"tools/report.py\"}").contains(" from_cache  [1"))

        // ...and dropped once the file changes.
        write("tools/report.py", "def build_report(rows, title):", "    return rows")
        val outline = tool("files_outline", "{\"path\": \"tools/report.py\"}")
        assertTrue(outline, outline.contains(" build_report  [1") && !outline.contains("from_cache"))
    }

    @Test
    fun `the server lists the profile tools`() {
        val list = JSONObject(serve("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").single())
        val tools = list.getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
        assertTrue(names.toString(), names.containsAll(listOf("files_project_map", "files_repo_profile", "files_repo_note")))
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

    private fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
    ): String {
        val reply = JSONObject(callTool(name, arguments))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** A tool's reply text, error or not. */
    private fun toolText(
        name: String,
        arguments: String,
    ): String = JSONObject(callTool(name, arguments)).getJSONArray("content").getJSONObject(0).getString("text")

    /** One tool call in a fresh server process, as in a new chat; it waits for background warming to finish. */
    private fun callTool(
        name: String,
        arguments: String,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val driver =
            folder.newFile().apply {
                writeText(
                    listOf(
                        "import importlib.util, json, os, threading",
                        "os.chdir(r'''${project.canonicalPath}''')",
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                        "m = importlib.util.module_from_spec(spec)",
                        "spec.loader.exec_module(m)",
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
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
