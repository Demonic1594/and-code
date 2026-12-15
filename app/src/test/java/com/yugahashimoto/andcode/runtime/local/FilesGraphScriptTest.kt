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
import java.nio.file.Files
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
    fun `the file that picks a definition is taken as listed, relative to the project, absolute or through a symlink`() {
        val graphs = SameNames()
        // Only the "to" end is ambiguous here, and the list names the argument that picks it.
        val ambiguous = graphs.callPath(null)
        assertTrue(ambiguous.getBoolean("isError"))
        val listing = text(ambiguous)
        assertTrue(listing, listing.contains("'draw' has 2 definitions; pass to_file (and to_line) or a qualified name"))
        val listed = Regex("""^ {2}(\S+):1 function draw$""", RegexOption.MULTILINE).findAll(listing).map { it.groupValues[1] }.toList()
        assertEquals(listing, 2, listed.size)

        listOf(
            listed.first { it.endsWith(PLOT) },
            PLOT,
            "${graphs.root}/$PLOT",
            "${graphs.link}/$PLOT",
            "./pkg/layout/../plot/draw.py",
        ).forEach { form ->
            // sketch (in plot/draw.py) reaches the draw beside it.
            val reply = text(graphs.callPath(form))
            assertTrue("$form: $reply", reply.startsWith("sketch reaches draw in 1 call(s), confidence exact:"))
            assertTrue("$form: $reply", reply.contains("sketch calls draw at ${graphs.root}/$PLOT:5"))
        }
        listOf(listed.first { it.endsWith(LAYOUT) }, LAYOUT, "${graphs.link}/$LAYOUT").forEach { form ->
            assertTrue(form, text(graphs.callPath(form)).startsWith("No call path from sketch to draw"))
            assertTrue(form, text(graphs.callPath(form, from = ARRANGE)).contains("arrange calls draw at ${graphs.root}/$LAYOUT:5"))
        }
    }

    @Test
    fun `a file listed relative to the server's folder is taken back from there too`() {
        val graphs = SameNames()
        val parent = graphs.graphs.parentFile
        val listing = text(graphs.callPath(null, cwd = parent))
        val listed = Regex("""^ {2}(\S+plot/draw\.py):1""", RegexOption.MULTILINE).find(listing)!!.groupValues[1]
        assertEquals("graphs/$PLOT", listed)
        assertTrue(text(graphs.callPath(listed, cwd = parent)).startsWith("sketch reaches draw"))
    }

    @Test
    fun `from a subfolder, a relative path that fits a file there and one at the top is asked about, never guessed`() {
        val graphs = SameNames()
        writeIn(graphs.graphs, "utils.py", "def helper():", "    return 1")
        writeIn(graphs.graphs, "sub/utils.py", "def helper():", "    return 2", "", "def inner():", "    return helper()")
        val sub = File(graphs.graphs, "sub")
        val inSub = "${graphs.root}/sub/utils.py"

        // The list prints the one in the subfolder in full, since utils.py would also name the top one.
        val listing = text(graphs.callPath(null, to = HELPER, from = INNER, cwd = sub))
        assertTrue(listing, listing.contains("  $inSub:1 function helper"))
        assertTrue(text(graphs.callPath(inSub, to = HELPER, from = INNER, cwd = sub)).startsWith("inner reaches helper in 1 call(s)"))

        val both = graphs.callPath("utils.py", to = HELPER, from = INNER, cwd = sub)
        assertTrue(both.getBoolean("isError"))
        assertTrue(text(both), text(both).startsWith("utils.py names two files that both fit"))
        assertTrue(text(both), text(both).contains(inSub))
    }

    @Test
    fun `within one file a line picks the definition, and from_file and from_line pick the calling end`() {
        val graphs = SameNames()
        val sameFile = graphs.callPath(PAINT, to = PAINT_FN, from = "fill")
        assertTrue(sameFile.getBoolean("isError"))
        assertTrue(text(sameFile), text(sameFile).contains("'paint' has 2 definitions; pass to_line or a qualified name"))
        val byLine = text(graphs.callPath(PAINT, to = PAINT_FN, from = "fill", extra = mapOf("to_line" to 5)))
        assertTrue(byLine, byLine.startsWith("fill reaches paint in 1 call(s), confidence exact:"))

        val fromAmbiguous = text(graphs.callPath(PLOT, from = DRAW))
        assertTrue(fromAmbiguous, fromAmbiguous.contains("'draw' has 2 definitions; pass from_file (and from_line) or a qualified name"))
        val fromEnd = text(graphs.callPath(PLOT, from = DRAW, extra = mapOf("from_file" to LAYOUT)))
        assertTrue(fromEnd, fromEnd.startsWith("No call path from draw to draw"))
        val fromLine = text(graphs.callPath(null, to = PAINT_FN, from = PAINT_FN, extra = mapOf("from_line" to 6, "to_line" to 2)))
        assertTrue(fromLine, fromLine.startsWith("No call path from paint to Brush.paint"))
    }

    @Test
    fun `a file without the definition, or one that does not exist, is named as given`() {
        val graphs = SameNames()
        val missing = graphs.callPath(LAYOUT, to = SKETCH, from = ARRANGE)
        assertTrue(missing.getBoolean("isError"))
        assertTrue(text(missing), text(missing).contains("No definition of 'sketch' found in $LAYOUT."))
        val nowhere = graphs.callPath("pkg/nope.py")
        assertTrue(nowhere.getBoolean("isError"))
        assertTrue(text(nowhere), text(nowhere).startsWith("no such file: pkg/nope.py"))
    }

    @Test
    fun `impact and callees read file the same way`() {
        val graphs = SameNames()
        val args = JSONObject().put("path", graphs.root).put("file", PLOT)
        val impact = tool("files_impact", JSONObject(args.toString()).put("symbol", DRAW).toString(), cwd = graphs.session)
        assertTrue(impact, impact.contains("5 exact: sketch — return draw(g)"))
        assertFalse(impact, impact.contains(ARRANGE))
        val callees = tool("files_callees", JSONObject(args.toString()).put("symbol", SKETCH).toString(), cwd = graphs.session)
        assertTrue(callees, callees.contains("${graphs.root}/$PLOT:1 function draw"))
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

    /**
     * A project with draw defined in two files and paint twice in one file (as networkx's
     * nx_pylab.py defines draw), reached through a symlink, with the server in another folder.
     */
    private inner class SameNames {
        val graphs: File = folder.newFolder("graphs")
        val root: String = graphs.canonicalPath
        val session: File = folder.newFolder("session")
        val link: File = File(folder.root, "graphs-link")

        init {
            writeIn(graphs, PLOT, "def draw(g):", "    return g", "", "def sketch(g):", "    return draw(g)")
            writeIn(graphs, LAYOUT, "def draw(g):", "    return 2", "", "def arrange(g):", "    return draw(g)")
            writeIn(
                graphs,
                PAINT,
                "class Brush:",
                "    def paint(self):",
                "        return 1",
                "",
                "def paint(g):",
                "    return g",
                "",
                "def fill(g):",
                "    return paint(g)",
            )
            Files.createSymbolicLink(link.toPath(), graphs.toPath())
        }

        /** files_call_path from [from] to [to], with [toFile] as to_file when given. */
        fun callPath(
            toFile: String?,
            to: String = DRAW,
            from: String = SKETCH,
            cwd: File = session,
            extra: Map<String, Any> = emptyMap(),
        ): JSONObject {
            val args = JSONObject().put("path", root).put("from", from).put("to", to)
            toFile?.let { args.put("to_file", it) }
            extra.forEach { (key, value) -> args.put(key, value) }
            return JSONObject(callTool("files_call_path", args.toString(), cwd = cwd))
        }
    }

    private fun text(reply: JSONObject): String = reply.getJSONArray("content").getJSONObject(0).getString("text")

    private fun write(
        path: String,
        vararg lines: String,
    ) = writeIn(project, path, *lines)

    private fun writeIn(
        base: File,
        path: String,
        vararg lines: String,
    ) {
        File(base, path).apply {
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
        cwd: File = project,
    ): String {
        val reply = JSONObject(callTool(name, arguments, withoutPrograms, cwd))
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    private fun callTool(
        name: String,
        arguments: String,
        withoutPrograms: Boolean = false,
        cwd: File = project,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return python(
            "import json, os",
            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${cache.canonicalPath}'''",
            "os.chdir(r'''${cwd.canonicalPath}''')",
            // Hides ripgrep and ctags, as on a guest that lacks them.
            if (withoutPrograms) "m._which = lambda *names: None" else "",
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
        const val PLOT = "pkg/plot/draw.py"
        const val LAYOUT = "pkg/layout/draw.py"
        const val PAINT = "pkg/paint.py"
        const val ARRANGE = "arrange"
        const val DRAW = "draw"
        const val SKETCH = "sketch"
        const val HELPER = "helper"
        const val INNER = "inner"
        const val PAINT_FN = "paint"

        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
