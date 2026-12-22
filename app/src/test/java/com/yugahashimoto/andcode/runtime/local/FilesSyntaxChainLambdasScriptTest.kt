package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

/** Lambdas whose receiver may be what a name in them belongs to, where the name of the function they go to hides it. */
class FilesSyntaxChainLambdasScriptTest : FilesChainProject() {
    @Test
    fun `a value written for a type may be the receiver's in a lambda`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            fun scoped(block: Host.() -> Int) = 1
            fun interface Deed {
                fun Host.go(): Int
            }
            fun take(deed: Deed) = 1
            val Host.lid: BrushBox get() = box
            """,
        )
        write("src/lids/Lids.kt", "package lids", "import demo.*", "val Host.cap: BrushBox get() = box")
        source(
            "Use",
            """
            import lids.cap as rim

            class Screen(val lid: PenBox, val rim: PenBox, val own: PenBox) {
                fun one() = scoped { lid.tool.paint() }
                fun two() = take { lid.tool.paint() }
                fun three() = scoped { listOf(1).map { lid.tool.paint() }.first() }
                fun four() = scoped { rim.tool.paint() }
                fun Host.five() = rim.tool.paint()
                fun six() = scoped { own.tool.paint() }
                fun seven() = listOf(1).map { lid.tool.paint() }
            }
            """,
        )

        val open = (5..9).joinToString { "$it possible" }
        assertEquals("$open, 10 exact, 11 exact", reached(PEN))
        assertEquals(open, reached(BRUSH))
    }

    @Test
    fun `a name of Kotlin's own functions says nothing where the project has one of that name`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            class Slot {
                operator fun invoke(block: Host.() -> Int) = 1
            }
            class Kit<F> {
                fun first(f: F) = 1
            }
            fun scoped(block: Host.() -> Int) = 1
            """,
        )
        source(
            "Use",
            """
            import demo.scoped as map

            class Screen(val box: PenBox, val filter: Slot, val kit: Kit<Host.() -> Int>) {
                fun one() = filter { box.tool.paint() }
                fun two() = kit.first { box.tool.paint() }
                fun three() = map { box.tool.paint() }
                fun four() = listOf(1).any { box.tool.paint() == 1 }
                fun five(): Int {
                    fun <T> all(block: T) = block
                    val made: Host.() -> Int = all { box.tool.paint() }
                    return 1
                }
            }
            """,
        )

        assertEquals("5 possible, 6 possible, 7 possible, 8 exact, 11 possible", reached(PEN))
        assertEquals("5 possible, 6 possible, 7 possible, 11 possible", reached(BRUSH))
    }

    @Test
    fun `a receiver under another name for a library's type, or of an operator, may be that of any lambda`() {
        boxes()
        source("Duo", "typealias Duo = Pair<BrushBox, Int>\nclass Kit {\n    var content: (Duo.() -> Int)? = null\n}")
        source(
            "Use",
            """
            class Screen(val first: PenBox, val kit: Kit) {
                fun one() {
                    kit.content = same { first.tool.paint() }
                }
                fun two() = listOf(1).map { first.tool.paint() }
            }
            """,
        )

        assertEquals("4 possible, 6 exact", reached(PEN))

        source("Duo", "class Host(val first: BrushBox)\nclass Kit {\n    operator fun get(block: Host.() -> Int) = 1\n}")
        source("Use", "class Screen(val first: PenBox, val kit: Kit) {\n    fun one() = kit[{ first.tool.paint() }]\n}")

        assertEquals("3 possible", reached(PEN))
        assertEquals("3 possible", reached(BRUSH))
    }

    @Test
    fun `where part of a class could not be read, a name further out may not be the one that is meant`() {
        boxes()
        source(
            "Use",
            """
            val made: BrushBox = brushBox()
            val edge: PenBox = penBox()
            class Multi {
                fun one() = edge.tool.paint()
                companion object { val edge: BrushBox get() = made }
            }
            class Plain {
                fun two() = edge.tool.paint()
            }
            """,
        )

        assertEquals("5 possible, 9 exact", reached(PEN))
        assertEquals("5 possible", reached(BRUSH))
    }
}
