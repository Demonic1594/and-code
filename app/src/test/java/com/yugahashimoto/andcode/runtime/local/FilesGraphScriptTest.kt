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
 * The call graph tools (`andcode-files-graph.py`) the `and-code-files` MCP server loads, run under
 * the host's python3 against a small project in Kotlin, Java, Python, TypeScript and Go. Callers are
 * found the same way with ripgrep and with every program hidden (the plain-Python fallback), and
 * each edge carries the confidence the evidence allows. Skipped where python3 is missing.
 */
class FilesGraphScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var cache: File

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

    @Test
    fun `impact walks callers by depth with a confidence, skipping comments, strings and other packages`() {
        listOf(false, true).forEach { bare ->
            val impact = tool("files_impact", """{"symbol": "Greeter.loud", "depth": 3}""", withoutPrograms = bare)

            assertTrue(
                impact,
                impact.startsWith("Impact of method Greeter.loud (app/src/main/kotlin/demo/Greeter.kt:8-12), callers to depth 3:"),
            )
            assertTrue(
                impact,
                impact.contains("  app/src/main/kotlin/demo/Greeter.kt\n    21 exact: greetAll — names.forEach { Greeter(it).loud() }"),
            )
            assertTrue(
                impact,
                impact.contains("  app/src/main/kotlin/demo/Screen.kt\n    6 exact: Screen.render — fun render() = greeter.loud()"),
            )
            assertTrue(impact, impact.contains("8 exact: start — g.loud()"))
            assertTrue(impact, impact.contains("Depth 2, indirect:"))
            assertTrue(impact, impact.contains("9 exact: Screen.refresh → Screen.render — render()"))
            assertTrue(impact, impact.contains("Tests that reach it: app/src/test/kotlin/demo/ScreenTest.kt (ScreenTest.refreshes)"))
            assertFalse("a comment is not a call", impact.contains("in a comment"))
            assertFalse("other.greetAll is a different function", impact.contains("useIt"))
        }
    }

    @Test
    fun `an ambiguous name lists its definitions and a file picks one`() {
        val ambiguous = JSONObject(callTool("files_impact", """{"symbol": "greetAll"}"""))
        val text = ambiguous.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(ambiguous.getBoolean("isError"))
        assertTrue(text, text.contains("'greetAll' has 2 definitions"))
        assertTrue(text, text.contains("app/src/main/kotlin/other/Clash.kt:3 function greetAll"))

        val demo = tool("files_impact", """{"symbol": "greetAll", "file": "app/src/main/kotlin/demo/Greeter.kt"}""")
        assertTrue(demo, demo.contains("17 exact: main — greetAll(listOf(\"a\"))"))
        assertTrue(demo, demo.contains("6 exact: start — demo.greetAll(listOf())"))
        assertFalse(demo, demo.contains("useIt"))

        val clash = tool("files_impact", """{"symbol": "greetAll", "file": "app/src/main/kotlin/other/Clash.kt"}""")
        assertTrue(clash, clash.contains("6 exact: useIt — greetAll(listOf())"))
        assertFalse(clash, clash.contains("exact: main"))
    }

    @Test
    fun `a call through an interface the class implements is likely, and an unrelated receiver is hidden`() {
        val impact = tool("files_impact", """{"symbol": "DiskStore.save"}""")
        assertTrue(impact, impact.contains("12 likely: Saver.go — fun go() = store.save()"))

        val total = tool("files_impact", """{"symbol": "Cart.total"}""")
        assertTrue(total, total.contains("9 exact: Cart.checkout — int t = total();"))
    }

    @Test
    fun `implementations are listed level by level, with anonymous objects and the overrides of a method`() {
        val store = "app/src/main/kotlin/store/Store.kt"
        val more = "app/src/main/kotlin/store/More.kt"
        listOf(false, true).forEach { withoutPrograms ->
            val subtypes = tool("files_find_implementations", """{"symbol": "Store", "file": "$store"}""", withoutPrograms)
            assertTrue(subtypes, subtypes.startsWith("Implementations of interface Store ($store:3): 4 implementation(s)"))
            assertTrue(subtypes, subtypes.contains("    7 exact: class DiskStore"))
            assertTrue(subtypes, subtypes.contains("    10 exact: anonymous object in fallback — object : Store {"))
            assertTrue(subtypes, subtypes.contains("Level 2 (through a subtype):\n  $more\n    3 exact: class CachedStore → DiskStore"))
            assertTrue(subtypes, subtypes.contains("Level 3 (through a subtype):\n  $more\n    7 exact: class TinyStore → CachedStore"))
            // other.Store is another type with the same name.
            assertFalse(subtypes, subtypes.contains("Unrelated"))

            val overrides = tool("files_find_implementations", """{"symbol": "Store.save", "file": "$store"}""", withoutPrograms)
            assertTrue(overrides, overrides.startsWith("Overrides of Store.save ($store:4): 4 implementation(s), 3 override(s)"))
            assertTrue(overrides, overrides.contains("7 exact: class DiskStore, overrides save at 8"))
            assertTrue(overrides, overrides.contains("10 exact: anonymous object in fallback, overrides save at 11"))
            assertTrue(overrides, overrides.contains("7 exact: class TinyStore → CachedStore, inherits save"))
        }
        val other = tool("files_find_implementations", """{"symbol": "Store", "file": "app/src/main/kotlin/other/Store.kt"}""")
        assertTrue(other, other.contains("5 exact: class Unrelated"))
        assertFalse(other, other.contains("DiskStore"))
    }

    @Test
    fun `a typescript interface is implemented by classes and by object literals typed as it`() {
        val shapes = tool("files_find_implementations", """{"symbol": "Shape"}""")
        assertTrue(shapes, shapes.startsWith("Implementations of interface Shape (web/shape.ts:1): 2 implementation(s)"))
        assertTrue(shapes, shapes.contains("  web/shape.ts\n    5 exact: class Circle"))
        assertTrue(shapes, shapes.contains("  web/square.ts\n    3 exact: object literal square — export const square: Shape = {"))
    }

    @Test
    fun `python and typescript callers are matched by what each file imports`() {
        val render = tool("files_impact", """{"symbol": "Report.render", "depth": 3}""")
        assertTrue(render, render.contains("11 exact: build_report — return Report().render(rows)"))
        assertTrue(render, render.contains("Tests that reach it: tests/test_report.py (test_run)"))
        assertFalse("a docstring is not a call", render.contains("docstring"))

        val loadUser = tool("files_impact", """{"symbol": "loadUser"}""")
        assertTrue(loadUser, loadUser.contains("4 exact: boot — return loadUser(1)"))
        assertFalse("other.ts imports a different loadUser", loadUser.contains("nope"))

        val clean = tool("files_impact", """{"symbol": "clean"}""")
        assertTrue(clean, clean.contains("4 exact: Handle — return clean(path)"))
    }

    @Test
    fun `callees and call paths follow calls forward`() {
        val callees = tool("files_callees", """{"symbol": "Greeter.loud"}""")
        assertTrue(callees, callees.contains("line 11: app/src/main/kotlin/demo/Greeter.kt:6 method Greeter.shout"))

        val path = tool("files_call_path", """{"from": "test_run", "to": "Report.render"}""")
        assertTrue(path, path.startsWith("test_run reaches Report.render in 3 call(s), confidence exact:"))
        assertTrue(path, path.contains("build_report calls Report.render at tools/report.py:11 (exact)"))

        val none = tool("files_call_path", """{"from": "Report.render", "to": "test_run"}""")
        assertTrue(none, none.startsWith("No call path"))
    }

    @Test
    fun `change impact lists what calls a removed or changed definition and the tests to run`() {
        assumeTrue("needs git", starts("git", "--version"))
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "base")
        write(
            "app/src/main/kotlin/demo/Screen.kt",
            "package demo",
            "",
            "class Screen {",
            "    private val greeter: Greeter = Greeter(\"x\")",
            "",
            "    fun refresh() {",
            "        render()",
            "    }",
            "}",
        )
        write("tools/new.py", "def fresh():", "    return 1")

        val change = tool("files_impact", "{}")
        // The old name, no longer listed, still answers.
        val timing = Regex("""\(\d+\.\d s\)""")
        assertEquals(change.replace(timing, ""), tool("files_change_impact", "{}").replace(timing, ""))
        assertTrue(change, change.contains("Will break"))
        assertTrue(change, change.contains("app/src/main/kotlin/demo/Screen.kt: changed Screen.refresh; removed Screen.render"))
        assertTrue(
            change,
            change.contains(
                "Will break (uses a removed definition):\n" +
                    "  app/src/main/kotlin/demo/Screen.kt:7 Screen.refresh still uses removed Screen.render",
            ),
        )
        assertTrue(change, change.contains("Tests to run: app/src/test/kotlin/demo/ScreenTest.kt"))
        assertTrue(change, change.contains("tools/new.py"))
    }

    @Test
    fun `a change only to docstrings, comments or blank lines traces no callers`() {
        assumeTrue("needs git", starts("git", "--version"))
        write("tools/run.sh", "run_it() {", "  if [ \$# -gt 0 ]; then echo hi; fi", "}", "", "main() {", "  run_it \"\$@\"", "}")
        write("tools/limits.py", "LIMIT = 10")
        val url = "fun url(secure: Boolean, host: String) = \"\${if (secure) \"https://\" else \"http://\"}\$host\""
        write("app/src/main/kotlin/demo/Url.kt", "package demo", "", url)
        commitAll()
        write(
            "tools/report.py",
            "import json",
            "",
            "",
            "class Report:",
            "    def render(self, rows):",
            "        \"\"\"Turns rows into JSON text.\"\"\"",
            "",
            "        # One line per call.",
            "        return json.dumps(rows)",
            "",
            "",
            "def build_report(rows):",
            "    return Report().render(rows)",
        )
        val greeter = File(project, "app/src/main/kotlin/demo/Greeter.kt")
        val comment = "/* loud() named in a comment\n       is still not a call */"
        greeter.writeText(greeter.readText().replace("// loud() in a comment is not a call", comment))

        val quiet = tool("files_impact", "{}")
        assertTrue(quiet, quiet.contains("tools/report.py: only docstrings, comments or blank lines in Report.render"))
        assertTrue(quiet, quiet.contains("app/src/main/kotlin/demo/Greeter.kt: only docstrings, comments or blank lines in Greeter.loud"))
        assertTrue(quiet, quiet.contains("No callers affected: the changes touch only docstrings, comments or blank lines."))
        assertFalse(quiet, quiet.contains("Depth 1"))

        // A change outside every definition is not called comment-only.
        File(project, "tools/limits.py").writeText("LIMIT = 99\n")
        val mixed = tool("files_impact", "{}")
        assertTrue(mixed, mixed.contains("No callers traced: the changes in definitions touch only docstrings, comments or blank lines,"))
        assertFalse(mixed, mixed.contains("No callers affected"))

        // A string is code: changing one is traced.
        greeter.writeText(greeter.readText().replace("\"shout() in a string\"", "\"shout() in a string!\""))
        val string = tool("files_impact", "{}")
        assertTrue(string, string.contains("app/src/main/kotlin/demo/Greeter.kt: changed Greeter.loud"))
        assertTrue(string, string.contains("Depth 1, direct callers"))

        // In shell, `#` after `$` is code, and in Kotlin `//` inside a string in a template is too: both are traced.
        val script = File(project, "tools/run.sh")
        script.writeText(script.readText().replace("-gt 0", "-gt 1"))
        val urlFile = File(project, "app/src/main/kotlin/demo/Url.kt")
        urlFile.writeText(urlFile.readText().replace("\$host\"", "\$host/api\""))
        val loud = tool("files_impact", "{}")
        assertTrue(loud, loud.contains("app/src/main/kotlin/demo/Greeter.kt: changed Greeter.loud"))
        assertTrue(loud, loud.contains("tools/run.sh: changed run_it"))
        assertTrue(loud, loud.contains("app/src/main/kotlin/demo/Url.kt: changed url"))
        assertTrue(loud, loud.contains("Depth 1, direct callers"))
    }

    @Test
    fun `code between two same-named definitions is traced even when the same hunk changes a comment in one`() {
        assumeTrue("needs git", starts("git", "--version"))
        val shape = listOf("class C:", "    @property", "    def x(self):", "        return self._x  # c", "    y = 1", "")
        val setter = listOf("    @x.setter", "    def x(self, value):", "        self._x = value")
        write("lib/shape.py", *(shape + setter).toTypedArray())
        commitAll()
        // One hunk runs from the getter's comment into the class attribute after it: that attribute is code.
        val changed = shape.map { it.replace("# c", "# c2").replace("y = 1", "y = 2") }
        write("lib/shape.py", *(changed + setter).toTypedArray())

        val reply = tool("files_impact", "{}")
        assertTrue(reply, reply.contains("lib/shape.py: changed C.x"))
        assertFalse(reply, reply.contains("only docstrings, comments or blank lines"))
        assertFalse(reply, reply.contains("No callers affected"))
    }

    @Test
    fun `a changed Python file holding an if-elif chain too deep to compare is still traced`() {
        assumeTrue("needs git", starts("git", "--version"))
        val branches = (1..400).flatMap { listOf("    ${if (it == 1) "if" else "elif"} x == $it:", "        return $it") }
        val dispatch = listOf("def dispatch(x):") + branches + listOf("", "")
        write("lib/core.py", *(dispatch + listOf("def f():", "    return \"one\"")).toTypedArray())
        commitAll()
        write("lib/core.py", *(dispatch + listOf("def f():", "    return \"two\"")).toTypedArray())

        val reply = tool("files_impact", "{}")
        assertTrue(reply, reply.contains("lib/core.py: changed f"))
        assertFalse(reply, reply.contains("RecursionError"))
    }

    @Test
    fun `impact on a very popular function stops at the time budget or the caller limit and says so`() {
        assumeTrue("needs git", starts("git", "--version"))
        writePopular()
        commitAll()
        val graph = "m.MODULES['andcode_files_graph']"

        // First, while no file that calls it has been read (and cached) yet.
        write("lib/core.py", "def popular():", "    return 2")
        val timed = tool("files_impact", "{}", setup = listOf("$graph.IMPACT_BUDGET_S = 0"))
        assertTrue(timed, timed.contains("lib/core.py: changed popular"))
        assertTrue(timed, timed.contains("Stopped early at depth 1 of 2: the 0 s time budget ran out;"))
        assertTrue(timed, timed.contains("30 file(s) that use the name were not read"))
        assertTrue(timed, timed.contains("The list is incomplete. Files read so far are cached, so calling again gets further."))
        assertTrue(timed, timed.contains("To narrow it, pass depth: 1, symbol (with file) to trace one definition,"))

        val full = tool("files_impact", """{"symbol": "popular"}""")
        assertTrue(full, full.contains("31 caller(s) in 31 file(s)"))
        assertTrue(full, full.contains("Depth 2, indirect"))
        assertFalse(full, full.contains("Stopped"))

        val capped = tool("files_impact", """{"symbol": "popular"}""", setup = listOf("$graph.MAX_CALLERS = 10"))
        assertTrue(capped, capped.contains("30 caller(s) in 30 file(s)"))
        assertTrue(capped, capped.contains("Stopped after depth 1 of 2: 30 callers passed the limit of 10,"))
        assertTrue(capped, capped.contains("so deeper callers were not traced"))
        assertTrue(capped, capped.contains("To narrow it, pass depth: 1, file and line to pick one definition,"))
        assertFalse(capped, capped.contains("Depth 2"))

        // Far more callers at one depth than the limit: matching stops inside that depth too.
        val fewer = listOf("$graph.MAX_CALLERS = 2", "$graph.CALLERS_IN_LEVEL_FACTOR = 5")
        val crowded = tool("files_impact", """{"symbol": "popular"}""", setup = fewer)
        assertTrue(crowded, crowded.contains("10 caller(s) in 10 file(s)"))
        assertTrue(crowded, crowded.contains("Stopped at depth 1 of 2: more than 10 callers were found there,"))
        assertTrue(crowded, crowded.contains("so the rest of that depth and deeper callers were not traced"))
        assertTrue(crowded, crowded.contains("The list is incomplete."))
        assertFalse(crowded, crowded.contains("Depth 2"))
    }

    /** lib.core.popular, called from 30 files, one of whose callers is called in turn. */
    private fun writePopular() {
        write("lib/__init__.py")
        write("lib/core.py", "def popular():", "    return 1")
        write("app/__init__.py")
        for (i in 0 until 30) {
            write("app/use_$i.py", "from lib.core import popular", "", "", "def use_$i():", "    return popular()")
        }
        write("app/top.py", "from app.use_0 import use_0", "", "", "def top():", "    return use_0()")
    }

    private fun commitAll() {
        git("init", "-q")
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-qm", "base")
    }

    @Test
    fun `per-file models are cached on disk and give the same answer`() {
        val first = tool("files_impact", """{"symbol": "Greeter.loud"}""")
        assertTrue(cache.listFiles().orEmpty().any { it.name.startsWith("models-v") && it.name.endsWith(".sqlite") })
        assertEquals(
            first.substringAfter(")\n").substringAfter("\n"),
            tool("files_impact", """{"symbol": "Greeter.loud"}""").substringAfter(")\n").substringAfter("\n"),
        )
        assertFalse("nothing is written into the project", File(project, ".andcode").exists())
    }

    @Test
    fun `a reply stays within max_chars`() {
        val clipped = tool("files_impact", """{"symbol": "Greeter.loud", "depth": 3, "max_chars": 500}""")
        assertTrue("${clipped.length}", clipped.length <= 500)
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

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        setup: List<String> = emptyList(),
    ): String {
        val reply = JSONObject(callTool(name, arguments, withoutPrograms, setup))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** [setup] runs after the server is loaded, before the call: lines like `m.MODULES['andcode_files_graph'].MAX_CALLERS = 10`. */
    private fun callTool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        setup: List<String> = emptyList(),
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${cache.canonicalPath}'''",
            "os.chdir(r'''${project.canonicalPath}''')",
            // Hides ripgrep and ctags, as on a guest that lacks them.
            if (withoutPrograms) "m._which = lambda *names: None" else "",
            *setup.toTypedArray(),
            "request = json.loads(r'''$request''')",
            "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
            "print(json.dumps(reply['result']))",
        )
    }

    /** Loads the files server, which loads the graph script beside it, as module `m` and runs [lines]. */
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
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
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
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
