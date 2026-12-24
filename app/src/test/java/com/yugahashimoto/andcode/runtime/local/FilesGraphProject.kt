package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The small project in Kotlin, Java, Python, TypeScript and Go the call graph tests run against, and
 * the helpers that call a graph tool on it: the files server, which loads `andcode-files-graph.py`
 * beside it, runs under the host's python3. Tests are skipped where python3 is missing.
 */
open class FilesGraphProject {
    @get:Rule
    val folder = TemporaryFolder()

    protected lateinit var project: File
    protected lateinit var cache: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        cache = folder.newFolder("cache")
        writeDemoPackage()
        writeOtherJvm()
        writeSubtypes()
        writeScripts()
    }

    /** The demo package; other.Clash below defines a second greetAll. */
    private fun writeDemoPackage() {
        write(
            "app/src/main/kotlin/demo/Greeter.kt",
            "package demo",
            "",
            "class Greeter(private val name: String) {",
            "    fun text(): String = \"Hello, \$name\"",
            "",
            "    private fun shout() = text().uppercase()",
            "",
            "    fun loud(): String {",
            "        // loud() in a comment is not a call",
            "        val s = \"shout() in a string\"",
            "        return shout() + s.length",
            "    }",
            "}",
            "",
            "fun main() {",
            "    println(Greeter(\"phone\").text())",
            "    greetAll(listOf(\"a\"))",
            "}",
            "",
            "fun greetAll(names: List<String>) {",
            "    names.forEach { Greeter(it).loud() }",
            "}",
        )
        write(
            "app/src/main/kotlin/demo/Screen.kt",
            "package demo",
            "",
            "class Screen {",
            "    private val greeter: Greeter = Greeter(\"x\")",
            "",
            "    fun render() = greeter.loud()",
            "",
            "    fun refresh() {",
            "        render()",
            "    }",
            "}",
        )
    }

    /** A clashing greetAll in another package, a test, an interface call and a Java class. */
    private fun writeOtherJvm() {
        write(
            "app/src/main/kotlin/other/Clash.kt",
            "package other",
            "",
            "fun greetAll(names: List<String>) = names.size",
            "",
            "fun useIt() {",
            "    greetAll(listOf())",
            "}",
        )
        write(
            "app/src/main/kotlin/other/Uses.kt",
            "package other",
            "",
            "import demo.Greeter",
            "",
            "fun start() {",
            "    demo.greetAll(listOf())",
            "    val g = Greeter(\"q\")",
            "    g.loud()",
            "}",
        )
        write(
            "app/src/test/kotlin/demo/ScreenTest.kt",
            "package demo",
            "",
            "class ScreenTest {",
            "    fun refreshes() {",
            "        Screen().refresh()",
            "    }",
            "}",
        )
        write(
            "app/src/main/kotlin/store/Store.kt",
            "package store",
            "",
            "interface Store {",
            "    fun save(): Boolean",
            "}",
            "",
            "open class DiskStore : Store {",
            "    override fun save() = true",
            "}",
            "",
            "class Saver(private val store: Store) {",
            "    fun go() = store.save()",
            "}",
            "",
            "fun other(list: MutableList<Int>) = list.add(1)",
        )
    }

    /** Subtypes of store.Store at three levels, an anonymous one, and an unrelated Store in another package. */
    private fun writeSubtypes() {
        write(
            "app/src/main/kotlin/store/More.kt",
            "package store",
            "",
            "open class CachedStore : DiskStore() {",
            "    override fun save() = false",
            "}",
            "",
            "class TinyStore : CachedStore()",
            "",
            "fun fallback(): Store =",
            "    object : Store {",
            "        override fun save() = false",
            "    }",
        )
        write(
            "app/src/main/kotlin/other/Store.kt",
            "package other",
            "",
            "interface Store",
            "",
            "class Unrelated : Store",
        )
        write(
            "java/src/shop/Cart.java",
            "package shop;",
            "",
            "public class Cart {",
            "    int total() {",
            "        return 0;",
            "    }",
            "",
            "    public void checkout() {",
            "        int t = total();",
            "    }",
            "}",
        )
    }

    /** Python, TypeScript and Go, where callers are matched by imports and packages. */
    private fun writeScripts() {
        write("tools/__init__.py")
        write(
            "tools/report.py",
            "import json",
            "",
            "",
            "class Report:",
            "    def render(self, rows):",
            "        \"\"\"Calls render() in a docstring.\"\"\"",
            "        return json.dumps(rows)",
            "",
            "",
            "def build_report(rows):",
            "    return Report().render(rows)",
        )
        write("tools/cli.py", "from tools.report import build_report", "", "", "def run(rows):", "    return build_report(rows)")
        write("tests/test_report.py", "from tools.cli import run", "", "", "def test_run():", "    assert run([1])")
        write("web/util.ts", "export function loadUser(id: number) {", "  return { id }", "}")
        write("web/app.ts", "import { loadUser } from './util'", "", "export function boot() {", "  return loadUser(1)", "}")
        write("web/other.ts", "import { loadUser } from './elsewhere'", "", "export function nope() {", "  return loadUser(2)", "}")
        write(
            "web/shape.ts",
            "export interface Shape {",
            "  area(): number",
            "}",
            "",
            "export class Circle implements Shape {",
            "  area() { return 3 }",
            "}",
        )
        write(
            "web/square.ts",
            "import { Shape } from './shape'",
            "",
            "export const square: Shape = {",
            "  area() { return 4 },",
            "}",
        )
        write(
            "go/srv/server.go",
            "package srv",
            "",
            "func Handle(path string) string {",
            "\treturn clean(path)",
            "}",
            "",
            "func clean(p string) string { return p }",
        )
    }

    protected fun text(reply: JSONObject): String = reply.getJSONArray("content").getJSONObject(0).getString("text")

    protected fun write(
        path: String,
        vararg lines: String,
    ) = writeIn(project, path, *lines)

    protected fun writeIn(
        base: File,
        path: String,
        vararg lines: String,
    ) {
        File(base, path).apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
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
        cwd: File = project,
        setup: List<String> = emptyList(),
    ): String {
        val reply = JSONObject(callTool(name, arguments, withoutPrograms, cwd, setup))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** [setup] runs after the server is loaded, before the call: lines like `m.MODULES['andcode_files_graph'].MAX_CALLERS = 10`. */
    protected fun callTool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        cwd: File = project,
        setup: List<String> = emptyList(),
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${cache.canonicalPath}'''",
            // The answers here are the ones without language servers, whatever the host has installed or turned on.
            "os.environ['ANDCODE_LSP'] = '0'",
            "os.chdir(r'''${cwd.canonicalPath}''')",
            // Hides ripgrep and ctags, as on a guest that lacks them.
            if (withoutPrograms) "m._which = lambda *names: None" else "",
            *setup.toTypedArray(),
            "request = json.loads(r'''$request''')",
            "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
            "print(json.dumps(reply['result']))",
        )
    }

    /** Loads the files server, which loads the graph script beside it, as module `m` and runs [lines]. */
    protected fun python(vararg lines: String): String {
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
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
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

    protected fun commitAll() {
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "base")
    }

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
