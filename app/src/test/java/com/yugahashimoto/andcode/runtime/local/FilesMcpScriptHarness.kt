package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The guest's `and-code-files` MCP server (`andcode-files-mcp.py`), run under the host's python3
 * against a small project. Each search runs twice where it can: with the programs the guest ships
 * (ripgrep, fd) when the host has them, and with every program hidden, so the plain-Python fallback
 * an older guest uses gives the same answers. Skipped where python3 is missing.
 */
abstract class FilesMcpScriptHarness {
    @get:Rule
    val folder = TemporaryFolder()

    protected lateinit var project: File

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

    protected fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile?.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    /** A shell script at [file] that runs [lines]. */
    protected fun fake(
        file: File,
        vararg lines: String,
    ) {
        file.parentFile?.mkdirs()
        file.writeText((listOf("#!/bin/sh") + lines).joinToString("\n", postfix = "\n"))
        check(file.setExecutable(true))
    }

    protected fun git(vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }

    /** A tool's reply text, failing the test if the tool reported an error. */
    protected fun tool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        path: String? = null,
        setup: String = "",
        environment: Map<String, String> = emptyMap(),
    ): String {
        val reply = JSONObject(callTool(name, arguments, withoutPrograms, path, setup, environment))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** A tool's reply text, error or not. */
    protected fun toolText(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
    ): String = JSONObject(callTool(name, arguments, withoutPrograms)).getJSONArray("content").getJSONObject(0).getString("text")

    protected fun callTool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean,
        path: String? = null,
        setup: String = "",
        environment: Map<String, String> = emptyMap(),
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
            environment = environment,
        )
    }

    /** Feeds [requests] to the server's stdio loop and returns its reply lines. */
    protected fun serve(vararg requests: String): List<String> {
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
    protected fun python(
        vararg lines: String,
        environment: Map<String, String> = emptyMap(),
    ): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                            // The test's own folders stand for the workspace, which is read without asking.
                            "m.ACCESS.WORKSPACE = r'''${folder.root.canonicalPath}'''",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the script must not leave a __pycache__ beside it in the assets.
        val process =
            ProcessBuilder("python3", "-I", "-B", driver.absolutePath)
                .apply { environment().putAll(environment) }
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    protected fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    protected companion object {
        /** Hides the TypeScript compiler, so a reply does not depend on whether the host has one. */
        const val NO_TYPESCRIPT = "m._typescript_lib = lambda: None"

        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
