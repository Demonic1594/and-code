package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Where a name in a chain of receivers (`case.tool.paint()`; see FilesSyntaxChainsScriptTest) is looked up: which values
 * are in scope there, and which members, as the Kotlin compiler resolves each of these samples.
 */
class FilesSyntaxChainScopesScriptTest : FilesChainProject() {
    @Test
    fun `a value is in scope where Kotlin has it, and nowhere else`() {
        boxes()
        source(
            "Use",
            """
            class Loop(val key: PenBox, val item: PenBox, val result: PenBox, val value: PenBox) {
                fun one(boxes: Map<BrushBox, Int>) {
                    for ((key, _) in boxes) key.tool.paint()
                }
                fun two() {
                    for (item in listOf(item.tool.paint())) println(item)
                }
                fun three(load: () -> BrushBox) = when (val result: BrushBox = load()) {
                    else -> result.tool.paint()
                }
                fun four(load: () -> Any) {
                    when (val result = load()) {
                        else -> println(result)
                    }
                    result.tool.paint()
                }
                var state: BrushBox = BrushBox(Brush())
                    set(value) {
                        value.tool.paint()
                    }
                fun five() {
                    val show = fun(value: BrushBox) = value.tool.paint()
                    value.tool.paint()
                }
            }
            """,
        )

        // What the loop's key is no declaration says: both are possible, as before.
        assertEquals("4 possible, 7 exact, 16 exact, 24 exact", reached(PEN))
        assertEquals("4 possible, 10 exact, 20 exact, 23 exact", reached(BRUSH))
    }

    @Test
    fun `a class that is not an inner one has no instance of the class around it`() {
        boxes()
        source(
            "Use",
            """
            val box: PenBox = PenBox(Pen())
            class Shelf(val box: BrushBox) {
                inner class Inner {
                    fun one() = box.tool.paint()
                }
                class Nested {
                    fun two() = box.tool.paint()
                }
                companion object {
                    fun three() = box.tool.paint()
                }
                fun four() {
                    class Local {
                        fun five() = box.tool.paint()
                    }
                }
            }
            object Rack {
                val box: BrushBox = BrushBox(Brush())
                class Row {
                    fun six() = box.tool.paint()
                }
            }
            """,
        )

        assertEquals("8 exact, 11 exact", reached(PEN))
        assertEquals("5 exact, 15 exact, 22 exact", reached(BRUSH))
    }

    @Test
    fun `an inherited member comes before the companion's, and an interface hands down members alone`() {
        boxes()
        source(
            "Use",
            """
            open class Base(val box: BrushBox) {
                companion object {
                    val lid: BrushBox = BrushBox(Brush())
                }
            }
            class Shelf : Base(BrushBox(Brush())) {
                fun one() = box.tool.paint()
                fun two() = lid.tool.paint()
                companion object {
                    val box: PenBox = PenBox(Pen())
                }
            }
            interface Tip {
                class Case(val tool: Brush)
                companion object {
                    val held: BrushBox = BrushBox(Brush())
                }
            }
            class Case(val tool: Pen)
            val held: PenBox = PenBox(Pen())
            class Rack(val case: Case) : Tip {
                fun three() = held.tool.paint()
            }
            fun four(rack: Rack) = rack.case.tool.paint()
            """,
        )

        assertEquals("23 exact, 25 exact", reached(PEN))
        assertEquals("8 exact, 9 exact", reached(BRUSH))
    }

    @Test
    fun `a function given to what the project declares with a receiver may have that receiver`() {
        boxes()
        source(
            "Dsl",
            """
            class Other(val box: BrushBox)
            typealias Act = Other.() -> Int
            typealias Deed = Act
            fun act(
                times: Int = maxOf(1, 2),
                block: suspend Other.() -> Int,
            ) = times
            fun deed(name: String, block: Deed?) = name
            fun plain(block: (Other) -> Int) = 1
            class Holder(val act: Act)
            infix fun Other.doing(block: Other.() -> Int) = block()
            """,
        )
        source(
            "Use",
            """
            class Shelf(val box: PenBox, val other: Other) {
                fun one() = act { box.tool.paint() }
                fun two() = deed("") { box.tool.paint() }
                fun three() = Holder(act = { box.tool.paint() })
                fun four() = other doing { box.tool.paint() }
                val five: Other.() -> Int = { box.tool.paint() }
                fun six() = plain(fun Other.() = box.tool.paint())
                fun seven() = other.runCatching { box.tool.paint() }
                fun eight() = plain { box.tool.paint() }
                fun nine() = act { this@Shelf.box.tool.paint() }
                fun ten() = listOf(1).forEach { box.tool.paint() }
            }
            """,
        )

        val open = (3..10).joinToString { "$it possible" }
        assertEquals("$open, 11 exact, 12 exact", reached(PEN))
        assertEquals(open, reached(BRUSH))
    }

    @Test
    fun `a call by its name in a function with a receiver may be the receiver's`() {
        source("Crowd", "class Crowd {\n    fun shout() = 2\n}\nfun crowd(block: Crowd.() -> Int) = 1\nfun plain(block: () -> Int) = 1")
        source("Shout", "fun shout() = 1")
        source(
            "Use",
            "fun one() = crowd { shout() }\nfun two(crowd: Crowd) = crowd.runCatching { shout() }\nfun three() = plain { shout() }\n" +
                "fun four() = listOf(1).map { shout() }",
        )

        assertEquals("2 likely, 3 likely, 4 likely, 5 exact", reached("demo.shout"))
    }

    @Test
    fun `a companion's or an anonymous object's value types a receiver of one name`() {
        source(
            "Use",
            """
            interface Tip
            class Shelf {
                fun one() = tool.paint()
                companion object {
                    private val tool: Pen = Pen()
                }
            }
            class Rack {
                val tip = object : Tip {
                    val tool = Pen()
                    fun two() = tool.paint()
                }
            }
            class Other(val tool: Brush)
            """,
        )

        assertEquals("4 exact, 12 exact", reached(PEN))
        assertEquals("", reached(BRUSH, confidence = "likely"))
    }

    @Test
    fun `extensions that only what they take tells apart are likely, and so is what overrides a member`() {
        source("Pens", "@JvmName(\"pens\")\nfun List<Pen>.blot() = 1\nfun String.blot() = 2")
        source("Brushes", "@JvmName(\"brushes\")\nfun List<Brush>.blot() = 1")
        source(
            "Mode",
            """
            enum class Mode {
                ON {
                    override fun turn() = 1
                };

                open fun turn() = 2
            }
            """,
        )
        source("Shelf", "class Shelf(val pens: List<Pen>, val name: String, val mode: Mode)\nclass Rack(val shelf: Shelf)")
        source(
            "Use",
            """
            fun one(rack: Rack) = rack.shelf.pens.blot()
            fun two(rack: Rack) = rack.shelf.name.blot()
            fun three(rack: Rack) = rack.shelf.mode.turn()
            """,
        )

        assertEquals(listOf("2 likely, 3 likely", "2 likely, 3 exact"), listOf(3, 4).map { reached("blot", it, "Pens") })
        assertEquals(listOf("4 likely", "4 exact"), listOf(4, 7).map { reached("turn", it, "Mode") })
    }

    @Test
    fun `wherever the time for chains ends, a call keeps the row the line patterns give it or gets the chain's`() {
        boxes()
        source("Drawn", "interface Drawn\nfun Ink.show() = 1")
        source("Shown", "fun Pen.show() = 2")
        source("Ink", "class Ink : Drawn\nclass Well(val ink: Ink, val box: PenBox)\nfun fill(block: Well.() -> Int) = 1")
        source(
            "Use",
            """
            class Shelf(private val well: Well) {
                fun one() = this.well.ink.show()
                fun two() = well.box.tool.paint()
                fun three() = fill { box.tool.paint() }
            }
            """,
        )

        val seen =
            python(
                "import re",
                "graph = m.MODULES['andcode_files_graph']",
                "def rows(symbol, looks):",
                "    left = [looks]",
                "    def in_time():",
                "        left[0] -= 1",
                "        return left[0] >= 0",
                "    graph._in_time = in_time",
                "    arguments = {'symbol': symbol, 'depth': 1, 'min_confidence': 'possible'}",
                "    params = {'name': 'files_impact', 'arguments': arguments}",
                "    reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params})",
                "    found = re.findall(r'^ +([0-9]+) (exact|likely|possible): ', reply['result']['content'][0]['text'], re.M)",
                "    return dict(found), looks - left[0]",
                "for symbol in ('Drawn.show', '$PEN', '$BRUSH'):",
                "    whole, looks = rows(symbol, 1000)",
                "    none = rows(symbol, 0)[0]",
                "    cut = [rows(symbol, n)[0] for n in range(looks)]",
                "    odd = [row for row in cut for line in {**none, **whole} if row.get(line) not in (none.get(line), whole.get(line))]",
                "    print(looks > 2, whole != none, odd)",
            )
        assertEquals(List(3) { "True True []" }.joinToString("\n"), seen.trim())
    }
}
