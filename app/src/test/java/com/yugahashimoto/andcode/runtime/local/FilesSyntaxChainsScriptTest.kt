package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Calls whose receiver is a chain of several steps (`state.status.isBusy()`), typed step by step from what each
 * step's own declaration says (`andcode-files-graph.py`, from the reading of andcode-files-syntax.py): the call reaches
 * the member of that type exactly, and no member of the same name of another class. A step whose declaration tells no
 * type leaves the call to the line patterns, as before. Skipped where the host's python3 lacks tree-sitter or its
 * Kotlin grammar.
 */
class FilesSyntaxChainsScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
    }

    @Test
    fun `a chain of properties and calls reaches the member of the type its last step has`() {
        writeModel()
        writeScreen(
            "        state.status.isBusy()",
            "        this.state.status.next().next().isBusy()",
            "        State.create().status.isBusy()",
        )

        assertEquals(
            listOf("6 exact: $DRAW — state.status.isBusy()"),
            rows(BUSY),
        )
        // The other class of the name is out of reach, however low the confidence asked for.
        assertEquals(emptyList<String>(), rows("Widget.isBusy"))
        val references = tool(REFERENCES, """{"name": "$BUSY"}""")
        listOf(6, 7, 8).forEach { line ->
            val listed = references.lines().single { it.startsWith("  $line: ") }
            assertTrue(references, listed.endsWith("calls $BUSY in $DRAW"))
        }
    }

    @Test
    fun `a step that tells no type leaves the call possible, and so does a type of Java that no tree is read of`() {
        writeModel()
        write("src/demo/Old.java", "package demo;", "public class Old {", "}")
        val readsJava = starts("python3", "-I", "-c", "import tree_sitter_java")
        listOf("state.guessed.isBusy()" to false, "state.old.isBusy()" to readsJava).forEach { (call, known) ->
            writeScreen("        $call")
            val expected = if (known) emptyList() else listOf("6 possible: $DRAW — $call")
            listOf(BUSY, "Widget.isBusy").forEach { symbol -> assertEquals(expected, rows(symbol)) }
        }
    }

    @Test
    fun `a call through an interface is likely for what implements it, and none for what does not`() {
        write(
            "src/demo/Drawn.kt",
            PACKAGE,
            "interface Drawn {",
            "    fun paint(): Int",
            "}",
            "class Pen : Drawn {",
            "    override fun paint(): Int = 1",
            "}",
            "class Brush {",
            "    fun paint(): Int = 2",
            "}",
            "class Sheet(val drawn: Drawn)",
            "fun use(sheet: Sheet) {",
            "    sheet.drawn.paint()",
            "}",
        )

        val call = "use — sheet.drawn.paint()"
        assertEquals(listOf("13 exact: $call"), rows("Drawn.paint"))
        assertEquals(listOf("13 likely: $call"), rows("Pen.paint"))
        assertEquals(emptyList<String>(), rows("Brush.paint"))
        // The references of the class that implements it keep the call, under the name it is made by.
        val references = tool(REFERENCES, """{"name": "Pen.paint"}""")
        assertTrue(references, references.contains("  13: sheet.drawn.paint()  — calls Drawn.paint in use (likely Pen.paint)"))
        assertFalse(tool(REFERENCES, """{"name": "Brush.paint"}""").contains("  13: "))
    }

    @Test
    fun `an inner class's own property is not the outer one's, and a labelled this is the outer class`() {
        write(
            "src/demo/Box.kt",
            PACKAGE,
            "class Pen {",
            "    fun paint(): Int = 1",
            "}",
            "class Brush {",
            "    fun paint(): Int = 2",
            "}",
            "class Box(val tool: Pen) {",
            "    inner class Lid {",
            "        val tool = Brush()",
            "        fun inner() = this.tool.paint()",
            "        fun plain() = tool.paint()",
            "        fun outer() = this@Box.tool.paint()",
            "    }",
            "}",
        )

        assertEquals(
            listOf("11 exact: Box.Lid.inner — fun inner() = this.tool.paint()", "12 exact: Box.Lid.plain — fun plain() = tool.paint()"),
            rows("Brush.paint"),
        )
        assertEquals(listOf("13 exact: Box.Lid.outer — fun outer() = this@Box.tool.paint()"), rows("Pen.paint", "likely"))
    }

    @Test
    fun `a function of the same package called by its name is exact though a member elsewhere carries the name`() {
        write("src/demo/Shout.kt", PACKAGE, "fun shout(text: String): String = text")
        write("src/other/Crowd.kt", "package other", "class Crowd {", "    fun shout(): String = \"\"", "}", "fun shout(): String = \"\"")
        write("src/demo/Use.kt", PACKAGE, "fun speak(): String = shout(\"x\")")

        val shout = """{"symbol": "shout", "file": "src/demo/Shout.kt", "depth": 1, "min_confidence": "possible"}"""
        assertEquals(listOf("2 exact: speak — fun speak(): String = shout(\"x\")"), rowsOf(tool("files_impact", shout)))
    }

    @Test
    fun `a call path says uses where a step is no call`() {
        write("src/demo/Shout.kt", PACKAGE, "fun shout(text: String): String = text")
        write("src/demo/Use.kt", PACKAGE, "fun speak(all: List<String>) = all.map(::shout)", "fun start() = speak(emptyList())")

        val path = tool("files_call_path", """{"from": "start", "to": "shout"}""")
        assertTrue(path, path.contains("start calls speak at src/demo/Use.kt:3 (exact)"))
        assertTrue(path, path.contains("speak uses shout at src/demo/Use.kt:2 (exact)"))
    }

    private fun rows(
        symbol: String,
        confidence: String = "possible",
    ) = rowsOf(tool("files_impact", """{"symbol": "$symbol", "depth": 1, "min_confidence": "$confidence"}"""))

    private fun rowsOf(reply: String) = reply.lines().filter { ROW.containsMatchIn(it) }.map { it.trim() }

    private fun writeModel() {
        write(
            "src/demo/Model.kt",
            PACKAGE,
            "class Status {",
            "    fun isBusy(): Boolean = true",
            "    fun next(): Status = this",
            "}",
            "fun guess() = Status()",
            "class State(val status: Status, val old: Old) {",
            "    val guessed = guess()",
            "    companion object {",
            "        fun create(): State = TODO()",
            "    }",
            "}",
        )
        write("src/other/Widget.kt", "package other", "class Widget {", "    fun isBusy(): Boolean = false", "}")
    }

    private fun writeScreen(vararg calls: String) {
        val head = listOf(PACKAGE, "class Screen(", "    private val state: State,", ") {", "    fun draw() {")
        write("src/demo/Screen.kt", (head + calls + listOf("    }\n}")).joinToString("\n"))
    }

    private companion object {
        const val PACKAGE = "package demo"
        const val REFERENCES = "files_find_references"
        const val BUSY = "Status.isBusy"
        const val DRAW = "Screen.draw"
        val ROW = Regex("""^\s+\d+ (exact|likely|possible): """)
    }
}
