package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * What the names in a chain of receivers mean (`case.tool.paint()`; see FilesSyntaxChainsScriptTest), where more than
 * one declaration has the name: the type a step has is looked up as Kotlin does, through what is around it, the
 * imports and the package, and a call whose receiver cannot be told stays what the line patterns make of it. Each
 * sample asks which of its calls reach the `paint` of a Pen and which that of a Brush.
 */
class FilesSyntaxChainNamesScriptTest : FilesScriptProject() {
    @Before
    fun writeTools() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
        source("Tools", "class Pen {\n    fun paint(): Int = 1\n}\nclass Brush {\n    fun paint(): Int = 2\n}")
    }

    @Test
    fun `a type is the one its whole name says`() {
        source("Case", CASE_OF_BRUSH, OTHER)
        source(
            "Use",
            """
            class Case(val tool: Pen)
            class Left {
                class Case(val tool: Pen)
            }
            class Right {
                class Case(val tool: Brush)
            }
            class Shelf(val mine: Case, val theirs: other.Case, val left: Left.Case, val right: Right.Case) {
                fun turn(case: Left.Case): Right.Case = Right.Case(Brush())
            }
            fun one(shelf: Shelf) = shelf.mine.tool.paint()
            fun two(shelf: Shelf) = shelf.theirs.tool.paint()
            fun three(shelf: Shelf) = shelf.left.tool.paint()
            fun four(shelf: Shelf) = shelf.right.tool.paint()
            fun five(shelf: Shelf, case: Left.Case) = shelf.turn(case).tool.paint()
            """,
        )

        assertEquals("12 exact, 14 exact, 16 possible", reached(PEN))
        assertEquals("13 exact, 15 exact, 16 possible", reached(BRUSH))
    }

    @Test
    fun `an import's other name is the type's only name in the file`() {
        source("Case", "class Case(val tool: Pen)")
        source("Case", CASE_OF_BRUSH, OTHER)
        source(SHELF, "import other.Case as Box\nclass Shelf(val mine: Case, val theirs: Box)")
        source("Use", "fun one(shelf: Shelf) = shelf.mine.tool.paint()\nfun two(shelf: Shelf) = shelf.theirs.tool.paint()")

        assertEquals(SECOND, reached(PEN))
        assertEquals("3 exact", reached(BRUSH))
    }

    @Test
    fun `a type declared in what a class stands on comes before the package's`() {
        source("Base", "open class Base {\n    class Case(val tool: Brush)\n}")
        source("Case", "class Case(val tool: Pen)")
        source(SHELF, "class Shelf(val own: Case) : Base()\nclass Rack(val own: Case)")
        source("Use", "fun one(shelf: Shelf) = shelf.own.tool.paint()\nfun two(rack: Rack) = rack.own.tool.paint()")

        assertEquals("3 exact", reached(PEN))
        assertEquals(SECOND, reached(BRUSH))
    }

    @Test
    fun `an enum class and a type alias are types as any other`() {
        source("Mode", "enum class Mode(val tool: Pen) {\n    ON(Pen()),\n}\ntypealias Way = Mode")
        source("Mode", "class Mode(val tool: demo.Brush)", OTHER)
        source(SHELF, "import other.*\nclass Shelf(val mode: Mode, val way: Way)")
        source("Use", "fun one(shelf: Shelf) = shelf.mode.tool.paint()\nfun two(shelf: Shelf) = shelf.way.tool.paint()")

        assertEquals("2 exact, 3 exact", reached(PEN))
        assertEquals("", reached(BRUSH))
    }

    @Test
    fun `a name that is a type parameter's or a constructor's parameter's is no class's and no property's`() {
        source(
            "Use",
            """
            class Lid<Case>(val case: Case)
            class Case(val tool: Pen)
            class Shelf(val lid: Lid<String>, val case: Case)
            val own = Case(Pen())
            class Rack(own: List<String>) {
                val one = own.tool.paint()
            }
            fun two() = own.tool.paint()
            fun three(shelf: Shelf) = shelf.lid.case.tool.paint()
            fun four(shelf: Shelf) = shelf.case.tool.paint()
            """,
        )

        // What the line patterns make of 7 and 10 they made of them before.
        assertEquals("7 possible, 10 possible", reached(BRUSH))
    }

    @Test
    fun `what an anonymous object or a function declares is no member of the class around`() {
        source(
            "Use",
            """
            interface Tip {
                val case: Lid
            }
            class Lid(val tool: Brush)
            class Case(val tool: Pen) {
                fun next(): Case = this
                fun other() {
                    fun next(): Lid = Lid(Brush())
                }
            }
            class Shelf(val case: Case) {
                val tip = object : Tip {
                    override val case: Lid = Lid(Brush())
                    fun one() = this.case.tool.paint()
                    fun two() = case.tool.paint()
                }
                fun three() = this.case.tool.paint()
                fun four() = case.next().tool.paint()
            }
            fun five(shelf: Shelf) = shelf.case.tool.paint()
            """,
        )

        assertEquals("18 exact, 19 exact, 21 exact", reached(PEN))
        assertEquals("15 exact, 16 exact", reached(BRUSH))
    }

    @Test
    fun `in a lambda with a receiver a name may be the receiver's`() {
        source(
            "Use",
            """
            class Case(val tool: Pen)
            class Lid(val tool: Brush)
            class Extra(val case: Lid)
            class Shelf(val case: Case) {
                fun one(other: Extra) = other.run { case.tool.paint() }
                fun two(other: Extra) = with(other) { this.case.tool.paint() }
                fun three(other: Extra) = other.let { case.tool.paint() }
                fun four(other: Extra) = other.apply { this@Shelf.case.tool.paint() }
            }
            """,
        )

        assertEquals("6 possible, 7 possible, 8 exact, 9 exact", reached(PEN))
        assertEquals("6 possible, 7 possible", reached(BRUSH))
    }

    @Test
    fun `a member of what an extension is written for comes before the file's own`() {
        source(
            "Use",
            """
            class Lid(val tool: Pen)
            class Case(val lid: Lid)
            class Extra(val tool: Brush)
            val lid: Extra = Extra(Brush())
            val Case.color: Int get() = lid.tool.paint()
            fun Case.shade() = lid.tool.paint()
            fun plain() = lid.tool.paint()
            """,
        )

        assertEquals("6 exact, 7 exact", reached(PEN))
        assertEquals("8 exact", reached(BRUSH))
    }

    @Test
    fun `a companion object's member and an instance's of one name are two`() {
        source(
            "Use",
            """
            class Case(val tool: Pen) {
                companion object {
                    val tool: Brush = Brush()
                    fun make(): Case = Case(Pen())
                }
            }
            fun one() = Case.tool.paint()
            fun two() = Case.make().tool.paint()
            fun three() = Case.Companion.tool.paint()
            """,
        )

        assertEquals("9 exact", reached(PEN))
        assertEquals("8 exact, 10 exact", reached(BRUSH))
    }

    @Test
    fun `a member that a class no tree reads may have leaves the name open`() {
        source(
            "Use",
            """
            class Case(val tool: Pen)
            val case: Case = Case(Pen())
            val name: Case = case
            class Shelf : Widget() {
                fun one() = case.tool.paint()
            }
            enum class Mode {
                ON;

                fun two() = name.tool.paint()
            }
            class Free {
                fun three() = case.tool.paint()
            }
            """,
        )

        assertEquals("6 possible, 11 possible", reached(BRUSH))
    }

    @Test
    fun `an extension is reached by the type it is written for, wherever the tools met that type before`() {
        source("Drawn", "interface Drawn\nfun Drawn.show(): Int = 1")
        source("Middle", "open class Middle : Drawn")
        source("Ink", "class Ink : Middle()\ntypealias Dye = Ink")
        source(SHELF, "class Shelf(val ink: Ink, val pen: Pen, val name: String)")
        source("Other", "fun Dye.blot(): Int = 1\nfun Pen.blot(): Int = 2\nfun String.blot(): Int = 3")
        source(
            "Use",
            """
            fun one(shelf: Shelf) = shelf.ink.show()
            fun two(shelf: Shelf) = shelf.ink.blot()
            fun three(shelf: Shelf) = shelf.pen.blot()
            fun four(shelf: Shelf) = shelf.name.blot()
            """,
        )

        assertEquals(SECOND, reached("show"))
        assertEquals("3 exact, 5 likely", reached("blot", 2))
        assertEquals("4 exact, 5 likely", reached("blot", 3))
        assertEquals("3 likely, 4 likely, 5 exact", reached("blot", 4))
    }

    @Test
    fun `a function called by its name is exact where nothing around can have a member of the name`() {
        source("Shout", "fun shout() = 1")
        source("Crowd", "open class Crowd {\n    fun shout() = 2\n}")
        source(
            "Use",
            """
            fun Crowd.one() = shout()
            fun two(crowd: Crowd) = with(crowd) { shout() }
            class Loud : Crowd() {
                fun three() = shout()
            }
            class Screen : Widget() {
                fun four() = shout()
            }
            class Quiet {
                fun five() = shout()
            }
            fun Pen.six() = shout()
            """,
        )

        assertEquals("2 likely, 3 likely, 5 likely, 8 likely, 11 exact, 13 exact", reached("demo.shout"))
    }

    @Test
    fun `a file changed between two calls of one server is read again`() {
        source("Case", "class Case(val tool: demo.Pen)", "left")
        source("Case", CASE_OF_BRUSH, "right")
        source(SHELF, "import left.Case\nclass Shelf(val case: Case)")
        source("Use", "fun one(shelf: Shelf) = shelf.case.tool.paint()")

        val seen =
            python(
                "import pathlib",
                "def exact(symbol):",
                "    arguments = {'symbol': symbol, 'depth': 1, 'min_confidence': 'possible'}",
                "    params = {'name': 'files_impact', 'arguments': arguments}",
                "    reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params})",
                "    return '2 exact: ' in reply['result']['content'][0]['text']",
                "print(exact('$PEN'), exact('$BRUSH'))",
                "shelf = pathlib.Path('src/demo/Shelf.kt')",
                "shelf.write_text(shelf.read_text().replace('left', 'right'))",
                "print(exact('$PEN'), exact('$BRUSH'))",
            )
        assertEquals("True False\nFalse True", seen.trim())
    }

    @Test
    fun `once the time for chains is spent the line patterns answer`() {
        source("Case", "class Case(val tool: Pen)\nclass Shelf(val case: Case)")
        source("Use", "fun one(shelf: Shelf) = shelf.case.tool.paint()")

        val request = "{'name': 'files_impact', 'arguments': {'symbol': '$BRUSH', 'depth': 1, 'min_confidence': 'possible'}}"
        val seen =
            listOf(0.5, 0.0).map { budget ->
                python(
                    "m.MODULES['andcode_files_graph'].CHAIN_BUDGET_S = $budget",
                    "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': $request})",
                    "print('2 possible: ' in reply['result']['content'][0]['text'])",
                ).trim()
            }
        assertEquals(listOf("False", "True"), seen)
    }

    /** Writes [text] to src/<package>/<name>.kt, below the line of its package. */
    private fun source(
        name: String,
        text: String,
        inPackage: String = "demo",
    ) = write("src/$inPackage/$name.kt", "package $inPackage\n${text.trimIndent().trim()}")

    /** The lines files_impact lists as callers of [symbol] (of the one at [line] of Other.kt), with how sure it is of each. */
    private fun reached(
        symbol: String,
        line: Int? = null,
    ): String {
        val at = if (line == null) "" else """"file": "src/demo/Other.kt", "line": $line, """
        val reply = tool("files_impact", """{"symbol": "$symbol", $at"depth": 1, "min_confidence": "possible"}""")
        return ROW.findAll(reply).map { it.groupValues }.sortedBy { it[1].toInt() }.joinToString { "${it[1]} ${it[2]}" }
    }

    private companion object {
        const val PEN = "Pen.paint"
        const val BRUSH = "Brush.paint"

        /** The folder and package of a second type of the same name. */
        const val OTHER = "other"
        const val SHELF = "Shelf"
        const val CASE_OF_BRUSH = "class Case(val tool: demo.Brush)"

        /** The one caller in line 2 of Use.kt, surely. */
        const val SECOND = "2 exact"
        val ROW = Regex("""(?m)^\s+(\d+) (exact|likely|possible): """)
    }
}
