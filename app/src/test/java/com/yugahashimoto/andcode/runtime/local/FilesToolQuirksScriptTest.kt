package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Calls an agent wrote in a way the `and-code-files` tools used to get wrong (found on a device run
 * against a large TypeScript repo): a list of names sent as a JSON string, old_text that leaves out the
 * line's indentation while new_text keeps it, a patch hunk with a bare `@@`, and blame asked of a folder.
 * Skipped where python3 or git is missing.
 */
class FilesToolQuirksScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File

    @Before
    fun setUp() {
        assumeTrue("needs python3 and git", starts("python3", "-c", "pass") && starts("git", "--version"))
        project = folder.newFolder("project")
        write(
            "src/a.ts",
            "export class Greeter {",
            "\tgreet(name: string): string {",
            "\t\tif (name) {",
            "\t\t\treturn \"hi \" + name;",
            "\t\t}",
            "\t\treturn \"hi\";",
            "\t}",
            "}",
            "",
            "export function helper() {",
            "\treturn 1;",
            "}",
        )
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "first")
    }

    @Test
    fun `read_symbol takes a list of names sent as a JSON string`() {
        val text = reply("files_read_symbol", JSONObject().put("name", "[\"Greeter\", \"helper\"]"))
        assertTrue(text, text.contains("== src/a.ts:1-8 class Greeter"))
        assertTrue(text, text.contains("== src/a.ts:10-12 function helper"))
    }

    @Test
    fun `an edit whose old_text leaves out the indentation that new_text keeps indents the line once`() {
        val edit =
            JSONObject()
                .put("path", "src/a.ts")
                .put("old_text", "if (name) {\n\t\t\treturn \"hi \" + name;\n\t\t}")
                .put("new_text", "\t\tif (name) {\n\t\t\treturn \"hello \" + name;\n\t\t}")
        reply("files_edit", JSONObject().put("edits", org.json.JSONArray().put(edit)))
        val lines = File(project, "src/a.ts").readLines()
        assertEquals("\t\tif (name) {", lines[2])
        assertEquals("\t\t\treturn \"hello \" + name;", lines[3])
        assertEquals("\t\t}", lines[4])
    }

    @Test
    fun `a hunk with a bare @@ is placed by its text instead of being dropped`() {
        val patch =
            listOf(
                "--- a/src/a.ts",
                "+++ b/src/a.ts",
                "@@",
                " export function helper() {",
                "-\treturn 1;",
                "+\treturn 2;",
                " }",
                "@@ greet",
                " \t\tif (name) {",
                "-\t\t\treturn \"hi \" + name;",
                "+\t\t\treturn \"hello \" + name;",
            ).joinToString("\n", postfix = "\n")
        val text = reply("files_apply_patch", JSONObject().put("patch", patch))
        assertTrue(
            text,
            text.contains("hunk 1 has no line numbers; placed by its text at line 10, the first match from the top of the file;"),
        )
        assertTrue(
            text,
            text.contains("hunk 2 has no line numbers; placed by its text at line 3, the first match from line 2 on, which its @@ names;"),
        )
        val lines = File(project, "src/a.ts").readLines()
        assertEquals("\t\t\treturn \"hello \" + name;", lines[3])
        assertEquals("\treturn 2;", lines[10])
    }

    @Test
    fun `a bare @@ hunk whose text lies above the hunk before it is still found, and the note says so`() {
        val patch =
            listOf(
                "--- a/src/a.ts",
                "+++ b/src/a.ts",
                "@@",
                " export function helper() {",
                "-\treturn 1;",
                "+\treturn 2;",
                " }",
                "@@",
                " \t\tif (name) {",
                "-\t\t\treturn \"hi \" + name;",
                "+\t\t\treturn \"hello \" + name;",
            ).joinToString("\n", postfix = "\n")
        val text = reply("files_apply_patch", JSONObject().put("patch", patch))
        assertTrue(
            text,
            text.contains("hunk 2 has no line numbers; placed by its text at line 3, the first match before the hunk before it"),
        )
        assertEquals("\t\t\treturn \"hello \" + name;", File(project, "src/a.ts").readLines()[3])
    }

    @Test
    fun `a bare @@ hunk with nothing to place it by is refused`() {
        val patch = listOf("--- a/src/a.ts", "+++ b/src/a.ts", "@@", "+// added").joinToString("\n", postfix = "\n")
        val result = call("files_apply_patch", JSONObject().put("patch", patch))
        assertTrue(result.toString(), result.optBoolean("isError"))
        assertTrue(result.toString(), text(result).contains("bare @@ and no context or removed lines"))
    }

    @Test
    fun `a new file written with a bare @@ gets the added lines`() {
        val patch = listOf("--- /dev/null", "+++ b/src/new.ts", "@@", "+export const a = 1;").joinToString("\n", postfix = "\n")
        reply("files_apply_patch", JSONObject().put("patch", patch))
        assertEquals("export const a = 1;\n", File(project, "src/new.ts").readText())
    }

    @Test
    fun `blame of a folder names its files from the agent's folder, below the repository's top`() {
        val result = call("files_git_blame", JSONObject().put("path", "."), File(project, "src"))
        assertEquals(
            ". is a folder (1 committed file(s)); blame reads one file at a time, so pass one of them: a.ts." +
                " files_git_history with path: . lists the folder's commits.",
            text(result),
        )
    }

    @Test
    fun `blame asked of a folder names the files in it to ask for instead`() {
        val result = call("files_git_blame", JSONObject().put("path", "src"))
        assertTrue(result.toString(), result.optBoolean("isError"))
        assertEquals(
            "src is a folder (1 committed file(s)); blame reads one file at a time, so pass one of them: src/a.ts." +
                " files_git_history with path: src lists the folder's commits.",
            text(result),
        )
    }

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    private fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    private fun text(result: JSONObject): String = result.getJSONArray("content").getJSONObject(0).getString("text")

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun reply(
        name: String,
        arguments: JSONObject,
    ): String {
        val result = call(name, arguments)
        check(!result.optBoolean("isError")) { result.toString() }
        return text(result)
    }

    private fun call(
        name: String,
        arguments: JSONObject,
        from: File = project,
    ): JSONObject {
        val request = JSONObject().put("name", name).put("arguments", arguments)
        val driver =
            folder.newFile().apply {
                writeText(
                    listOf(
                        "import importlib.util, json, os",
                        "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${folder.newFolder().canonicalPath}'''",
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                        "m = importlib.util.module_from_spec(spec)",
                        "spec.loader.exec_module(m)",
                        "os.chdir(r'''${from.canonicalPath}''')",
                        "request = json.loads(r'''$request''')",
                        "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                        "print(json.dumps(reply['result']))",
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return JSONObject(output.trim())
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
