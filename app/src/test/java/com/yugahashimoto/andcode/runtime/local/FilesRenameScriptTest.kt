package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What `files_rename_symbol` (`andcode-files-rename.py`) takes as a use of the renamed name, what it leaves, and
 * what it asks about before anything is written. Every case holds with and without tree-sitter on the host.
 */
class FilesRenameScriptTest : FilesScriptProject() {
    private fun rename(
        symbol: String,
        to: String,
        vararg more: Pair<String, Any>,
    ): String {
        val arguments = JSONObject().put(SYMBOL, symbol).put(NEW_NAME, to)
        more.forEach { (key, value) -> arguments.put(key, value) }
        return callTool(RENAME, arguments.toString())
    }

    /** The lines of the reply that name a place still to be decided. */
    private fun open(reply: String) = reply.lines().filter { it.startsWith("  ") && "  — " in it }.map { it.trim().substringBefore(": ") }

    private fun shapes() =
        write(
            SHAPES,
            DEMO,
            "",
            "abstract class Shape {",
            "    abstract fun area(): Double",
            "}",
            "",
            "class Circle(val r: Double) : Shape() {",
            "    override fun area(): Double = 3.14 * r * r",
            "    fun twice() = area() * 2",
            "}",
            "",
            "class Page {",
            "    fun area() = 1",
            "}",
            "",
            "fun total(shape: Shape, page: Page) = shape.area() + page.area()",
        )

    @Test
    fun `a rename of an override takes the method above, the others below and the calls on each`() {
        shapes()

        val reply = rename(CIRCLE_AREA, SURFACE, WRITE)

        assertTrue(reply, reply.contains("4 occurrence(s) in 1 file(s) (4 exact, 0 likely)"))
        val text = read(SHAPES)
        assertTrue(text, text.contains("abstract fun surface(): Double") && text.contains("override fun surface(): Double"))
        assertTrue(text, text.contains("fun twice() = surface() * 2"))
        assertTrue("the method of a class of another line stays: $text", text.contains("    fun area() = 1"))
        assertTrue(text, text.contains("= shape.surface() + page.area()"))
    }

    @Test
    fun `an override of a method from outside the project is refused`() {
        write("src/demo/Job.kt", DEMO, "", "class Job : Runnable {", "    override fun run() {}", "}")

        val reply = rename("Job.run", "go", WRITE)

        assertTrue(
            reply,
            reply.startsWith(ERROR) && reply.contains("overrides a method that no class of the project declares (Runnable)"),
        )
    }

    @Test
    fun `a class with a long constructor still says what it stands on`() {
        val parameters = (1..60).map { "    private val dependency$it: () -> Unit = {}," }
        val text =
            listOf(DEMO, "", "interface Target {", "    fun connect()", "}", "", "class LocalTarget(") + parameters +
                listOf(") : Target {", "    override fun connect() = Unit", "}")
        File(project, LONG).writeText(text.joinToString("\n", postfix = "\n"))

        val reply = rename("LocalTarget.connect", "open")

        assertTrue(reply, reply.contains("2 occurrence(s) in 1 file(s) (2 exact, 0 likely)"))
    }

    @Test
    fun `a method of a Python class with a base from a library is renamed with a word about that`() {
        write(
            "kinds.py",
            "import click\n\n\nclass Kind(click.ParamType):\n    def convert(self, value):\n        return value\n\n\n" +
                "class Own:\n    def turn(self):\n        return 1",
        )

        val inherited = tool(RENAME, """{"symbol": "convert", "new_name": "changed"}""")
        val own = tool(RENAME, """{"symbol": "turn", "new_name": "changed"}""")

        assertTrue(inherited, "The classes that have convert stand on types outside the project (ParamType)" in inherited)
        assertFalse(own, "outside the project" in own)
    }

    @Test
    fun `nothing is written while a use is not settled, until the caller decides on it`() {
        shapes()
        write(DRAW, DEMO, "", "fun draw(all: Drawings) {", "    all.first().area()", "    all.last().area()", "}")
        val name = arrayOf(SHAPE_AREA, SURFACE)

        val refused = rename(name[0], name[1], WRITE)
        assertTrue(refused, refused.startsWith("ERROR Nothing was written."))
        assertEquals(listOf(FIRST_USE, "$DRAW:5"), open(refused))
        assertFalse(read(SHAPES).contains(SURFACE))

        // One of the two is named: the other is still open.
        val half = rename(name[0], name[1], WRITE, ALSO to JSONArray(listOf(FIRST_USE)))
        assertTrue(half, half.startsWith("ERROR Nothing was written."))
        assertEquals(listOf("$DRAW:5"), open(half))

        val reply = rename(name[0], name[1], WRITE, ALSO to JSONArray(listOf(FIRST_USE)), "leave_unsure" to true)
        assertFalse(reply, reply.startsWith(ERROR))
        assertTrue(read(DRAW), read(DRAW).contains("all.first().surface()") && read(DRAW).contains("all.last().area()"))
        assertFalse(read(SHAPES).contains("abstract fun area"))
    }

    @Test
    fun `a place of also that is no use of the name is refused`() {
        shapes()

        val reply = rename(SHAPE_AREA, SURFACE, ALSO to JSONArray(listOf("$SHAPES:2")))

        assertTrue(reply, reply.startsWith(ERROR) && reply.contains("$SHAPES:2"))
    }

    @Test
    fun `a place of also in a document is refused with the tool that changes it`() {
        shapes()
        write("README.md", "Every Shape has an area.")

        val reply = rename(SHAPE_AREA, SURFACE, WRITE, ALSO to JSONArray(listOf("README.md:1")))

        assertTrue(reply, reply.startsWith(ERROR) && reply.contains("README.md is none: change it with files_edit"))
        assertFalse(read(SHAPES).contains(SURFACE))
    }

    @Test
    fun `a Python rename follows what a package passes on and leaves a parameter, a local and a keyword`() {
        write("pkg/__init__.py", "from .util import build")
        write(
            UTIL_PY,
            "def build(x):",
            "    return build(x - 1) if x else 0",
            "",
            "def other(build):",
            "    return build + 1",
            "",
            "__all__ = [\"build\"]",
        )
        write(
            APP_PY,
            "from pkg import build",
            "import pkg",
            "import pkg.util as u",
            "",
            "print(build(1), pkg.build(2), u.build(3), f\"{build(4)} build\")",
            "",
            "def local(q):",
            "    build = 3",
            "    return q(build=build)",
        )
        write("b.py", "from lib.other import build", "build(3)")

        val reply = rename("build", "make", WRITE, FILE to UTIL_PY)

        assertFalse(reply, reply.startsWith(ERROR))
        assertEquals("from .util import make\n", read("pkg/__init__.py"))
        assertEquals(
            "def make(x):\n    return make(x - 1) if x else 0\n\ndef other(build):\n    return build + 1\n\n__all__ = [\"make\"]\n",
            read(UTIL_PY),
        )
        val app = read(APP_PY)
        assertTrue(app, app.startsWith("from pkg import make\n"))
        assertTrue(app, app.contains("print(make(1), pkg.make(2), u.make(3), f\"{make(4)} build\")"))
        assertTrue(app, app.contains("    build = 3\n    return q(build=build)"))
        assertTrue("the name another library exports stays", read("b.py").contains("import build\nbuild(3)"))
    }

    @Test
    fun `a Python method is renamed in its subclasses and asked about where the receiver is not known`() {
        write(
            APP_PY,
            "class Surface:",
            "    def render(self):",
            "        return 1",
            "",
            "class Sub(Surface):",
            "    def render(self):",
            "        return super().render()",
            "",
            "class Page:",
            "    def __init__(self, canvas):",
            "        self.surface = Surface()",
            "        self.canvas = canvas",
            "    def go(self):",
            "        self.surface.render()",
            "        self.canvas.render()",
        )

        val reply = rename("Surface.render", "paint")

        assertEquals(listOf("$APP_PY:15"), open(reply))
        assertTrue(reply, reply.contains("4 occurrence(s) in 1 file(s) (4 exact, 0 likely)"))
        assertTrue(reply, reply.contains("+        return super().paint()"))
    }

    @Test
    fun `a JavaScript rename follows a file that exports it again and leaves a default import`() {
        write("util.js", "export function build(x) {", "  return build(x - 1);", "}", "export default { build };")
        write("index.js", "export { build } from './util';")
        write(
            "use.js",
            "import { build } from './index';",
            "import { build as b2 } from './util';",
            "const p = { build: 1 };",
            "build(3);",
            "b2(1);",
        )
        write("d.js", "import build from './util';", "build(1);")
        write("e.js", "const { build } = require('lib');", "build(2);")

        val reply = rename("build", "make", WRITE, FILE to "util.js")

        assertFalse(reply, reply.startsWith(ERROR))
        assertEquals("export { make } from './util';\n", read("index.js"))
        assertEquals(
            "import { make } from './index';\nimport { make as b2 } from './util';\nconst p = { build: 1 };\nmake(3);\nb2(1);\n",
            read("use.js"),
        )
        assertTrue(read("d.js").startsWith("import build from './util'") && read("e.js").endsWith("build(2);\n"))
    }

    @Test
    fun `a class is renamed with its constructors, imports and labels, and not a class of another package`() {
        write(
            "d/Note.java",
            "package d;",
            "",
            "public class Note {",
            "    static class Inner {}",
            "    public Note() {}",
            "    static Note of() { return new Note(); }",
            "}",
        )
        write(
            "d/Use.kt",
            "package e",
            "",
            "import d.Note",
            "import d.Note.Inner",
            "import d.Note as N",
            "",
            "fun make(n: Note): Any = Note::class",
        )
        write("d/Own.java", "package e;", "", "class Own { Note r; }", "class Note {}")

        val reply = rename("Note", "Memo", FILE to "d/Note.java", "line" to 3)

        assertTrue(reply, reply.contains("9 occurrence(s) in 2 file(s) (9 exact, 0 likely)"))
        assertTrue(reply, reply.contains("The file d/Note.java is named after the class"))
        assertTrue(reply, reply.contains("+import d.Memo.Inner") && reply.contains("+    public Memo() {}"))
        assertTrue(reply, reply.contains("+fun make(n: Memo): Any = Memo::class"))
        assertFalse(reply, reply.contains("d/Own.java:3:") || reply.contains("+class Own"))
    }

    @Test
    fun `an overload or an import that brings in two is asked about`() {
        write("p/A.kt", "package p", "", "fun show(x: Int) = 1")
        write("p/B.kt", "package p", "", "fun show(x: String) = 2")
        write("p/C.kt", "package q", "", "import p.show", "", "fun go() = show(\"a\")")

        val reply = rename("show", "display", FILE to "p/A.kt")

        assertEquals(listOf("p/C.kt:3", "p/C.kt:5"), open(reply))
        assertTrue(reply, reply.contains("1 occurrence(s) in 1 file(s)"))
    }

    @Test
    fun `the member of a class with a twin in another flavour is renamed in both`() {
        for (flavour in listOf("free", "paid")) {
            write("src/$flavour/Stats.kt", DEMO, "", "object Stats {", "    fun report(n: Int) = n", "}")
        }
        write("src/demo/Count.kt", DEMO, "", "fun count() = Stats.report(1)")

        val reply = rename("Stats.report", "send", WRITE, FILE to "src/free/Stats.kt")

        assertFalse(reply, reply.startsWith(ERROR))
        assertTrue(read("src/paid/Stats.kt").contains("fun send(n: Int)"))
        assertTrue(read("src/demo/Count.kt").contains("Stats.send(1)"))
    }

    @Test
    fun `an extension that a class has for itself is renamed where the class calls it`() {
        write(
            DRAW,
            DEMO,
            "",
            "class Codec {",
            "    fun one(given: Any?) = (given as? String)?.short()",
            "    fun two(all: List<String>) = all.first().short()",
            "    private fun String.short() = take(3)",
            "}",
        )

        val reply = rename("Codec.short", "brief", WRITE)

        assertFalse(reply, reply.startsWith(ERROR))
        assertTrue(read(DRAW), read(DRAW).contains("?.brief()") && read(DRAW).contains("all.first().brief()"))
    }

    @Test
    fun `a second rename in one session reads what the first one wrote`() {
        shapes()
        val calls =
            listOf(JSONObject().put(SYMBOL, "Shape").put(NEW_NAME, "Figure"), JSONObject().put(SYMBOL, CIRCLE_AREA).put(NEW_NAME, SURFACE))
                .map { JSONObject().put("name", RENAME).put("arguments", it.put("dry_run", false)) }

        val reply =
            python(
                "import json",
                "for call in json.loads(r'''${JSONArray(calls)}'''):",
                "    result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})['result']",
                "    print(result['content'][0]['text'].splitlines()[0])",
            )

        assertTrue(reply, reply.lines().first().contains("Rename class Shape") && reply.lines().last().contains("4 occurrence(s)"))
        assertTrue(read(SHAPES), read(SHAPES).contains("abstract fun surface()") && read(SHAPES).contains(") : Figure() {"))
    }

    @Test
    fun `a name that cannot be taken is refused`() {
        shapes()
        write("src/demo/Sum.kt", DEMO, "", "class Money {", "    operator fun plus(other: Money) = this", "}")

        for ((symbol, to, why) in listOf(
            Triple(SHAPE_AREA, "when", "when"),
            Triple(SHAPE_AREA, "2x", "plain identifier"),
            Triple(CIRCLE_AREA, "twice", "already defines twice"),
            Triple("Money.plus", "add", "operator"),
        )) {
            val reply = rename(symbol, to)
            assertTrue("$symbol to $to: $reply", reply.startsWith(ERROR) && reply.contains(why))
        }
    }

    @Test
    fun `the overloads of a class are renamed together, and the reply names them`() {
        write(
            DRAW,
            DEMO,
            "",
            "class Pen {",
            "    fun all(ids: List<Int>) = keep(1, ids)",
            "    private fun keep(id: Int, ids: List<Int>) = ids.map { keep(id, it) }",
            "    private fun keep(id: Int, one: Int) = id + one",
            "}",
            "",
            "class Page {",
            "    private fun keep(n: Int) = n",
            "}",
        )

        val reply = rename("Pen.keep", "store", WRITE, FILE to DRAW, "line" to 5)

        assertTrue(reply, reply.contains("Every keep of Pen is renamed, those of line 6 too."))
        val text = read(DRAW)
        assertTrue(
            text,
            text.contains("= store(1, ids)") && text.contains("fun store(id: Int, ids: List<Int>) = ids.map { store(id, it) }"),
        )
        assertTrue(text, text.contains("fun store(id: Int, one: Int)") && text.contains("fun keep(n: Int)"))
    }

    @Test
    fun `a member of a companion object is renamed where the class before the dot calls it`() {
        write(
            DRAW,
            DEMO,
            "",
            "class Pen {",
            "    fun stop() {",
            "        println(1)",
            BLOCK_END,
            "",
            "    companion object {",
            "        fun named(text: String) = text.trim()",
            BLOCK_END,
            "}",
        )
        write("src/demo/Main.kt", DEMO, "", "fun main() = println(Pen.named(\"a\"))")

        val reply = rename("Pen.named", "called", WRITE)

        assertFalse(reply, reply.startsWith(ERROR))
        assertTrue(read(DRAW).contains("fun called(text: String)") && read("src/demo/Main.kt").contains("Pen.called("))
    }

    @Test
    fun `a class nested in another one is not what its name alone means outside of it`() {
        write(
            SHAPES,
            DEMO,
            "",
            "sealed interface Part {",
            "    data class Text(val text: String) : Part",
            "",
            "    fun twin(): Part = Text(\"twin\")",
            "}",
            "",
            "fun first(): Part = Part.Text(\"first\")",
        )
        write(
            DRAW,
            DEMO,
            "",
            "import kit.Text",
            "",
            "fun draw(part: Part) {",
            "    if (part is Part.Text) {",
            "        Text(part.text)",
            BLOCK_END,
            "}",
        )
        write("src/demo/More.kt", DEMO, "", "import demo.Part.Text", "", "fun more(): Part = Text(\"more\")")

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Part.Text", "new_name": "Words"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+    fun twin(): Part = Words(") && reply.contains("+    if (part is Part.Words)"))
            assertTrue(reply, reply.contains("+fun more(): Part = Words(") && !reply.contains("+        Words(part.text)"))
        }
    }

    @Test
    fun `a type that something is declared on is renamed there`() {
        write(SHAPES, DEMO, "", "class Part", "", "fun Part.id() = 1", "", "val Part?.size get() = 2", "", "fun List<Part>.all() = 3")

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Part", "new_name": "Piece"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            for (line in listOf("class Piece", "fun Piece.id() = 1", "val Piece?.size get() = 2", "fun List<Piece>.all() = 3")) {
                assertTrue(reply, reply.contains("+$line"))
            }
        }
    }

    @Test
    fun `a name after an arrow is called on nothing, and one before it is the lambda's own`() {
        write(SHAPES, DEMO, "", "class Part", "", "fun show(part: Part) = 1")
        write(
            DRAW,
            DEMO,
            "",
            "fun draw(part: Any) =",
            "    when (part) {",
            "        is Part -> show(part)",
            "        else -> listOf(1).map { show -> show + 1 }.map { it -> show(Part()) }",
            BLOCK_END,
        )

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "show", "new_name": "render"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+        is Part -> render(part)"))
            assertTrue(reply, reply.contains("+        else -> listOf(1).map { show -> show + 1 }.map { it -> render(Part()) }"))
        }
    }

    @Test
    fun `a private function of another file is not one that a call may mean`() {
        write(
            SHAPES,
            DEMO,
            "",
            "object Rows {",
            "    fun first(rows: List<String>): String {",
            "        val row = rows[0]",
            "        return row.short()",
            BLOCK_END,
            "",
            "    private fun String.short() = take(3)",
            "}",
        )
        write(DRAW, DEMO, "", "private fun String.short() = take(5)", "", "fun draw(text: String) = text.short()")

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Rows.short", "new_name": "brief"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+        return row.brief()") && !reply.contains("+++ b/$DRAW"))
        }
    }

    @Test
    fun `an extension is asked about where it is called on something else`() {
        write(SHAPES, DEMO, "", "class Effort(val id: String)", "", "fun Effort.fits(text: String) = id == text")
        write(
            DRAW,
            DEMO,
            "",
            "class Rule {",
            "    fun fits(text: String) = true",
            "}",
            "",
            "class Drawing(val tag: Regex) {",
            "    fun draw(effort: Effort, text: String) = effort.fits(text)",
            "    fun check(text: String) = tag.fits(text)",
            "}",
        )

        val reply = tool(RENAME, """{"symbol": "fits", "file": "$SHAPES", "new_name": "suits"}""", LINE_PATTERNS)

        assertEquals(reply, listOf("$DRAW:9"), open(reply))
        assertTrue(reply, reply.contains("it is called on a Regex") && reply.contains("= effort.suits(text)"))
    }

    @Test
    fun `a class with a long constructor holds what follows it`() {
        write(
            LONG,
            DEMO,
            "",
            "class Runtime(",
            "    val folder: String,",
            "    val token: () -> String? = { null },",
            ") {",
            "    private val live = mutableListOf<Session>()",
            "",
            "    private class Session(val id: String)",
            "}",
        )

        val reply = tool(RENAME, """{"symbol": "Runtime.Session", "new_name": "Run"}""", LINE_PATTERNS)

        assertEquals(reply, emptyList<String>(), open(reply))
        assertTrue(reply, reply.contains("+    private val live = mutableListOf<Run>()"))
    }

    @Test
    fun `a class is not what an object of another name has as its member`() {
        write(SHAPES, "package demo.kit", "", "class Clock")
        write(
            DRAW,
            DEMO,
            "",
            "import demo.kit.Clock",
            "import icons.Icons",
            "import icons.filled.Clock",
            "",
            "fun draw() = Icons.Filled.Clock to demo.kit.Clock()",
        )

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Clock", "new_name": "Timer"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+fun draw() = Icons.Filled.Clock to demo.kit.Timer()") && !reply.contains("+import icons"))
        }
    }

    @Test
    fun `a companion object that follows a nested class has its members in the class around both`() {
        write(
            LONG,
            DEMO,
            "",
            "class Runtime {",
            "    private class Titles {",
            "        fun all() = 1",
            BLOCK_END,
            "",
            "    companion object {",
            "        fun folder() = 1",
            BLOCK_END,
            "}",
        )
        write(DRAW, DEMO, "", "fun draw() = Runtime.folder()")

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Runtime.folder", "new_name": "place"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+        fun place() = 1") && reply.contains("+fun draw() = Runtime.place()"))
        }
    }

    @Test
    fun `a name between backquotes is one place and a backquote in a string is none`() {
        write(
            DRAW,
            DEMO,
            "",
            "object Marks {",
            "    fun name(ref: Int) = ref",
            "    fun mark(ref: Int) = \"`\" + name(ref) + \"`\"",
            "    fun again(ref: Int) = `name`(ref) + Marks.`name`(ref)",
            "    fun `the name of a thing`() = 1",
            "}",
        )

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Marks.name", "new_name": "label"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+    fun mark(ref: Int) = \"`\" + label(ref) + \"`\""))
            assertTrue(reply, reply.contains("+    fun again(ref: Int) = `label`(ref) + Marks.`label`(ref)"))
            assertTrue(reply, !reply.contains("`the label"))
        }
    }

    @Test
    fun `a nested object is neither the entry of an enum nor the member of another type`() {
        write(SHAPES, DEMO, "", "sealed interface State {", "    data object Hidden : State", "}", "", "enum class Mode { Hidden, Shown }")
        write(DRAW, DEMO, "", "import bars.Bar", "", "fun draw() = listOf(State.Hidden, Mode.Hidden, Bar.Hidden)")

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "State.Hidden", "new_name": "Gone"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+fun draw() = listOf(State.Gone, Mode.Hidden, Bar.Hidden)") && !reply.contains("+enum"))
        }
    }

    @Test
    fun `a function that shares its name with a value is told from it where the file says enough`() {
        write(
            DRAW,
            DEMO,
            "",
            "class Shot(private val capture: (Int) -> Int) {",
            "    fun capture(a: Int, b: Int) = a + b",
            "    fun go() = capture(2)",
            "    fun parts(a: Int): List<Int> {",
            "        val parts = listOf(a)",
            "        return parts",
            BLOCK_END,
            "    fun all() = parts(1)",
            "}",
        )

        for (environment in READ_BOTH_WAYS) {
            val capture = tool(RENAME, """{"symbol": "Shot.capture", "new_name": "take"}""", environment)
            val parts = tool(RENAME, """{"symbol": "Shot.parts", "new_name": "pieces"}""", environment)

            assertEquals(capture, 1, open(capture).size)
            assertTrue(capture, capture.contains("the class has a value of that name that may be called too"))
            assertEquals(parts, emptyList<String>(), open(parts))
            assertTrue(parts, parts.contains("+    fun all() = pieces(1)") && !parts.contains("return pieces"))
        }
    }

    @Test
    fun `what the grammar leaves out of a class after something it misreads is read by line`() {
        write(SHAPES, DEMO, "", "class Receipt")
        // `open` is a word of the language too, which stops the grammar there.
        write(
            DRAW,
            DEMO,
            "",
            "class Opener {",
            "    fun first() {",
            "        open(\"secure\", broken = true)",
            BLOCK_END,
            "",
            "    fun later(each: Receipt): Receipt? = each",
            "}",
        )

        for (environment in READ_BOTH_WAYS) {
            val reply = tool(RENAME, """{"symbol": "Receipt", "new_name": "Bill"}""", environment)

            assertEquals(reply, emptyList<String>(), open(reply))
            assertTrue(reply, reply.contains("+    fun later(each: Bill): Bill? = each"))
        }
    }

    private companion object {
        const val BLOCK_END = "    }"
        const val RENAME = "files_rename_symbol"
        val LINE_PATTERNS = mapOf("ANDCODE_SYNTAX" to "off")
        val READ_BOTH_WAYS = listOf(emptyMap(), LINE_PATTERNS)
        val WRITE = "dry_run" to false
        const val SYMBOL = "symbol"
        const val NEW_NAME = "new_name"
        const val DEMO = "package demo"
        const val CIRCLE_AREA = "Circle.area"
        const val SHAPE_AREA = "Shape.area"
        const val SURFACE = "surface"
        const val ERROR = "ERROR "
        const val ALSO = "also"
        const val FILE = "file"
        const val SHAPES = "src/demo/Shapes.kt"
        const val DRAW = "src/demo/Draw.kt"
        const val FIRST_USE = "$DRAW:4"
        const val LONG = "src/demo/Long.kt"
        const val APP_PY = "app.py"
        const val UTIL_PY = "pkg/util.py"
    }
}
