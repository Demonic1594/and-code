package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * What the script tests of the files server's editing tools share: a project folder with the server
 * loaded (`andcode-files-mcp.py`, which loads the graph and edit scripts beside it), and calls to its
 * tools. A tool's error comes back as the start of the reply. Skipped where python3 is missing.
 */
open class FilesScriptProject {
    @get:Rule
    val folder = TemporaryFolder()

    protected lateinit var project: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        write(
            "src/demo/Report.kt",
            "package demo",
            "",
            "class Report {",
            "    fun render(x: Int): String {",
            "        return \"r\$x\"",
            "    }",
            "}",
        )
        write(
            "src/demo/Main.kt",
            "package demo",
            "",
            "class Other {",
            "    fun render(): String = \"other\"",
            "}",
            "",
            "fun main() {",
            "    val report = Report()",
            "    // render() prints the report",
            "    println(report.render(1))",
            "    println(Other().render())",
            "}",
        )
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

    protected fun read(path: String) = File(project, path).readText()

    /** A tool's reply text, failing the test if the tool reported an error. */
    protected fun tool(
        name: String,
        arguments: String,
        environment: Map<String, String> = emptyMap(),
    ): String {
        val reply = callTool(name, arguments, environment)
        check(!reply.startsWith("ERROR ")) { reply }
        return reply
    }

    /** A tool's reply text, prefixed with "ERROR " when the tool reported an error. */
    protected fun callTool(
        name: String,
        arguments: String,
        environment: Map<String, String> = emptyMap(),
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val output =
            python(
                "import json",
                "request = json.loads(r'''$request''')",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "text = result['content'][0]['text']",
                "print(json.dumps(('ERROR ' if result.get('isError') else '') + text))",
                environment = environment,
            )
        return JSONObject("{\"v\": $output}").getString("v")
    }

    /**
     * Loads the files server, which loads the graph and edit scripts beside it, as module `m` and runs
     * [lines], with [environment] set and [before] run before the server is loaded.
     */
    protected fun python(
        vararg lines: String,
        environment: Map<String, String> = emptyMap(),
        before: List<String> = emptyList(),
    ): String = python(lines.toList(), environment, before)

    /** The same with the lines held in a list. */
    protected fun python(
        lines: List<String>,
        environment: Map<String, String> = emptyMap(),
        before: List<String> = emptyList(),
    ): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util, os",
                            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${folder.root.canonicalPath}/graph'''",
                            // The answers here are the ones without language servers, whatever the host has turned on;
                            // and no profile is kept in the host's own store.
                            "os.environ['ANDCODE_LSP'] = '0'",
                            "os.environ['ANDCODE_REPO_PROFILES'] = r'''${folder.root.canonicalPath}/profiles'''",
                        ) + environment.map { (key, value) -> "os.environ['$key'] = r'''$value'''" } + before +
                            listOf(
                                "os.chdir(r'''${project.canonicalPath}''')",
                                "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                                "m = importlib.util.module_from_spec(spec)",
                                "spec.loader.exec_module(m)",
                            ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    protected fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}

/** Whether the server reads TypeScript and JavaScript by their syntax trees here (`andcode-files-syntax-js.py`). */
internal fun readsScriptsByTree(): Boolean =
    runCatching {
        val imports = "import tree_sitter, tree_sitter_typescript, tree_sitter_javascript"
        ProcessBuilder("python3", "-I", "-c", imports).redirectErrorStream(true).start().waitFor() == 0
    }.getOrDefault(false)
