package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Where a name means something else than the nearest declaration of it says, or may: each line's answer is the one the
 * Kotlin compiler gives, or "possible" for both classes where the files do not say it.
 */
class FilesSyntaxChainDoubtsScriptTest : FilesChainProject() {
    @Test
    fun `once this has been asked what it is a name may be that type's`() {
        boxes()
        source(
            "Got",
            "sealed class Got\nclass Loaded(val box: BrushBox) : Got()\nfun shout() = 1\nclass Loud : Got() {\n    fun shout() = 2\n}",
        )
        source(
            "Use",
            """
            class Shelf(private val box: PenBox) {
                fun Got.one() = when (this) {
                    is Loaded -> box.tool.paint()
                    else -> 0
                }
                fun Got.two() = if (this is Loaded) box.tool.paint() else 0
                fun Got.three(): Int {
                    val me = this as Loaded
                    return box.tool.paint()
                }
                fun Got.four() = box.tool.paint()
                fun Got.five() = if (this is Loud) shout() else 0
                fun Got.six() = shout()
            }
            """,
        )

        assertEquals("4 possible, 7 possible, 10 possible, 12 exact", reached(PEN))
        assertEquals("4 possible, 7 possible, 10 possible", reached(BRUSH))
        assertEquals("13 likely, 14 exact", reached("demo.shout"))
    }

    @Test
    fun `what is private in a superclass is not the subclass's`() {
        boxes()
        source(
            "Use",
            """
            open class Panel {
                class Nest {
                    val kit: PenBox = penBox()
                }
                companion object {
                    private val spare: BrushBox = brushBox()
                }
                fun three() = box.tool.paint()
                private val box: BrushBox = brushBox()
            }
            class Shelf(private val box: PenBox, private val spare: PenBox) {
                val panel = object : Panel() {
                    fun one() = box.tool.paint()
                    fun two() = spare.tool.paint()
                }
            }
            """,
        )

        assertEquals("14 exact, 15 exact", reached(PEN))
        assertEquals("9 exact", reached(BRUSH))
    }

    @Test
    fun `a function with a receiver reaches a lambda in more ways than by the name it is given to`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            typealias Act = Host.() -> Int
            fun interface Deed {
                fun Host.go(): Int
            }
            val acts = mutableListOf<Act>()
            fun <T> with2(one: T, block: T.() -> Int) = one.block()
            class Dsl {
                operator fun invoke(block: Act) = 1
            }
            """,
        )
        source(
            "Use",
            """
            import demo.with2 as onIt

            class Shelf(val box: PenBox, val own: PenBox, val host: Host, val dsl: Dsl) {
                fun one() = acts.add { box.tool.paint() }
                val two: Map<String, Act> = mapOf("x" to { box.tool.paint() })
                val three by lazy<Act> { { box.tool.paint() } }
                fun four() = Deed { box.tool.paint() }
                fun five() = dsl { box.tool.paint() }
                fun six() = onIt(host) { own.tool.paint() }
                fun seven() = acts.add { own.tool.paint() }
                fun eight() = host.let { box.tool.paint() }
                fun nine() = listOf(1).map { this.box.tool.paint() }
            }
            """,
        )

        // The second of the two properties is the class's as well, listed by its first line.
        val open = listOf(5, 6, 8, 9, 10).joinToString { "$it possible" }
        assertEquals("$open, 11 exact, 12 exact, 13 exact", reached(PEN))
        assertEquals(open, reached(BRUSH))

        // Two classes called so: which of them the functions have as their receiver cannot be told.
        source("Again", "class Host(val own: BrushBox)")
        assertEquals("$open, 11 possible, 12 exact, 13 exact", reached(PEN))
    }

    @Test
    fun `before its body a class has no members but what it is given`() {
        boxes()
        source(
            "Use",
            """
            private val box: BrushBox = brushBox()
            open class Base(val count: Int) {
                val box: PenBox = penBox()
            }
            class One : Base(box.tool.paint())
            class Two(val box: PenBox, val count: Int = box.tool.paint())
            class Three(val count: Int = box.tool.paint()) {
                val box: PenBox = penBox()
                val four = object : Base(box.tool.paint()) {
                    fun five() = box.tool.paint()
                }
            }
            enum class Mode(val box: PenBox, val count: Int) {
                ON(penBox(), box.tool.paint()),
            }
            """,
        )

        assertEquals("7 exact, 10 exact, 11 exact", reached(PEN))
        assertEquals("6 exact, 8 exact, 15 exact", reached(BRUSH))
    }

    @Test
    fun `field is what a property keeps, in what reads or writes it alone`() {
        boxes()
        source(
            "Use",
            """
            class Form(val field: PenBox) {
                var box: BrushBox = brushBox()
                    get() {
                        field.tool.paint()
                        return field
                    }
                fun two() = field.tool.paint()
            }
            class Pad(val field: PenBox) {
                var box: BrushBox = brushBox()
                    set(value) {
                        field = value
                        field.tool.paint()
                    }
            }
            """,
        )

        assertEquals("8 exact", reached(PEN))
        assertEquals("5 exact, 14 exact", reached(BRUSH))
    }

    @Test
    fun `another function of the name, further up or further out, may be the one that is called`() {
        boxes()
        source(
            "Use",
            """
            open class Maker {
                open fun make(): PenBox = penBox()
                fun make(count: Int): BrushBox = brushBox()
                open fun turn() = 1
                open fun halt() = 1
            }
            class Sub : Maker() {
                override fun make(): PenBox = penBox()
                fun turn(times: Int) = 2
                override fun halt() = 2
            }
            class Rack(val sub: Sub)
            fun one(rack: Rack) = rack.sub.make(1).tool.paint()
            fun two(rack: Rack) = rack.sub.turn()
            fun three(rack: Rack) = rack.sub.halt()
            class Shelf {
                fun pick(): PenBox = penBox()
                fun four() = pick(1).tool.paint()
            }
            fun pick(count: Int): BrushBox = brushBox()
            """,
        )

        assertEquals("14 possible, 19 possible", reached(PEN))
        assertEquals("14 possible, 19 possible", reached(BRUSH))
        assertEquals(listOf("15 likely", "15 likely"), listOf(5, 10).map { reached("turn", it, "Use") })
        assertEquals(listOf("16 likely", "16 exact"), listOf(6, 11).map { reached("halt", it, "Use") })
    }

    @Test
    fun `an extension leaves its name to a member that a library's class may have`() {
        source("Hall", "class Crowd : ArrayList<String>()\ndata class Card(val id: Int)\nclass Hall(val crowd: Crowd, val card: Card)")
        source("Crowds", "fun Crowd.clear() = 1\nfun Card.clear() = 2\nfun Card.copy(name: String) = 3")
        source("Pens", "fun Pen.clear() = 1\nfun Pen.copy() = 2")
        source(
            "Use",
            "fun one(hall: Hall) = hall.crowd.clear()\nfun two(hall: Hall) = hall.card.clear()\nfun three(hall: Hall) = hall.card.copy(1)",
        )

        val clear = listOf(2, 3).map { reached("clear", it, "Crowds") }

        assertEquals(listOf("2 likely", "2 likely, 3 exact"), clear)
        assertEquals("2 likely", reached("clear", 2, "Pens"))
        assertEquals("4 likely", reached("copy", 4, "Crowds"))
    }
}
