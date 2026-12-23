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

        // What a function of the project's own takes is not asked, so the sixth is open too.
        assertEquals((5..10).joinToString { "$it possible" } + ", 11 exact", reached(PEN))
        assertEquals((5..10).joinToString { "$it possible" }, reached(BRUSH))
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

        assertEquals(THE_ONLY_CALL, reached(PEN))
        assertEquals(THE_ONLY_CALL, reached(BRUSH))
    }

    @Test
    fun `a library's type may be the receiver of a lambda that is not given to what declares it`() {
        boxes()
        source("Dsl", "val String.tool: Brush get() = brush()\nopen class Holder(val f: Thread.() -> Int)\nfun <T> same(x: T): T = x")
        source(
            "Use",
            """
            class Screen(val name: PenBox) {
                val one: Thread.() -> Int = same { name.tool.paint() }
                fun two() = object : Holder({ name.tool.paint() }) {}
                fun three() = listOf(1).map { name.tool.paint() }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 exact", reached(PEN))
    }

    @Test
    fun `a coroutine's scope and what Compose remembers hide no name of the class`() {
        boxes()
        source(
            "Use",
            """
            import androidx.compose.runtime.remember
            import kotlinx.coroutines.launch

            class Screen(val box: PenBox, val coroutineContext: PenBox, val scope: Any) {
                fun one() = scope.launch { box.tool.paint() }
                fun two() = scope.launch { coroutineContext.tool.paint() }
                fun three() = remember { box.tool.paint() }
                fun four() = scope.async { box.tool.paint() }
            }
            """,
        )

        // The last is imported from nowhere.
        assertEquals("6 exact, 7 possible, 8 exact, 9 possible", reached(PEN))
    }

    @Test
    fun `only what may be given a function with a receiver takes one of Kotlin's names`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            enum class Mode {
                // the first of them
                single, last;
                operator fun invoke(block: Host.() -> Int) = 1
            }
            fun <F> List<(Int) -> F>.find(
                f: F,
            ) = 1
            class Tool(val count: Int) {
                fun map(what: String, block: suspend () -> Unit) = 1
                private fun filter(what: Host) = 1
                fun all(): Int {
                    val any = 1
                    return any
                }
            }
            """,
        )
        source(
            "Use",
            """
            class Screen(val box: PenBox, val rows: List<Int>) {
                fun one() = Mode.last { box.tool.paint() }
                fun two() = rows.find { box.tool.paint() == 1 }
                fun three() = rows.count { box.tool.paint() == 1 }
                fun four() = rows.map { box.tool.paint() }
                fun five() = rows.filter { box.tool.paint() == 1 }
                fun six() = rows.any { box.tool.paint() == 1 }
                fun seven() = rows.first { box.tool.paint() == 1 }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 exact, 6 exact, 7 exact, 8 exact, 9 exact", reached(PEN))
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

    @Test
    fun `a function that is called for what it gives back says nothing of the lambda that is given to that`() {
        boxes()
        source("Slot", "class Host(val box: BrushBox)\nclass Slot {\n    operator fun invoke(block: Host.() -> Int) = 1\n}")
        source(
            "Use",
            """
            class Screen(val box: PenBox, val slots: List<Slot>, val rows: List<Int>) {
                fun one() = slots.first()({ box.tool.paint() })
                fun two() = (slots.last()) { box.tool.paint() }
                fun three() = rows.first({ box.tool.paint() == 1 })
                fun four() = rows.joinToString(",") { box.tool.paint().toString() }
                fun five(): Host.() -> Int = rows.fold({ box.tool.paint() }) { all, _ -> all }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 exact, 6 exact, 7 possible", reached(PEN))
    }

    @Test
    fun `a declaration of one of Kotlin's names is found whatever stands before it`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            abstract class Kit {
                abstract fun size(x: Int): Int
                lateinit var filter: Host
                abstract fun last(n: Int): Int
                abstract fun /* the one */ single(what: Host): Int
            }
            enum class Mode(val made: () -> Unit = {}) {
                First {
                    override fun number() = 1
                },
                first({ }) {
                    override fun number() = 2
                };
                abstract fun number(): Int
            }
            class Map
            val find: Map = Map()
            """,
        )
        source(
            "Use",
            """
            class Screen(val box: PenBox, val rows: List<Int>) {
                fun one() = rows.filter { box.tool.paint() == 1 }
                fun two() = rows.first { box.tool.paint() == 1 }
                fun three() = rows.find { box.tool.paint() == 1 }
                fun four() = rows.last { box.tool.paint() == 1 }
                fun five() = rows.single { box.tool.paint() == 1 }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 possible, 6 exact, 7 possible", reached(PEN))
    }

    @Test
    fun `an invoke written for a type inside a class makes any value of the project one that is called`() {
        boxes()
        source("Dsl", "class Host(val box: BrushBox)\nopen class Tags {\n    operator fun String.invoke(block: Host.() -> Int) = 1\n}")
        source(
            "Use",
            """
            class Page(val box: PenBox, val count: String, val rows: List<Int>) : Tags() {
                fun one() = count { box.tool.paint() }
                fun two() = rows.map { box.tool.paint() }
            }
            """,
        )

        assertEquals("3 possible, 4 exact", reached(PEN))
    }

    @Test
    fun `a function kept in a value or given back is not taken for one that a call of that name is given`() {
        boxes()
        source(
            "Slot",
            """
            class Host(val box: BrushBox)
            class Slot(val host: Host) {
                operator fun invoke(block: Host.() -> Int) = host.block()
            }
            """,
        )
        source(
            "Use",
            """
            class Screen(val box: PenBox, val slots: List<Slot>) {
                fun one(host: Host): Int {
                    val first: Host.() -> Int = { box.tool.paint() }
                    return first(host)
                }
                fun filter(): Host.() -> Int = { box.tool.paint() }
                fun map(n: Int): Host.() -> Int { return { box.tool.paint() } }
                fun two() = (slots.firstOrNull() ?: slots.last()) { box.tool.paint() }
                fun three() = slots.map { box.tool.paint() }
            }
            """,
        )

        assertEquals("4 possible, 7 possible, 8 possible, 9 possible, 10 exact", reached(PEN))
    }

    @Test
    fun `the values of an enum are found after a declaration that ends like the start of theirs`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            class Point(val x: Int)
            enum class Mode(val count: Int) {
                first(1),
                last(2);
                operator fun invoke(block: Host.() -> Int) = 1
            }
            """,
        )
        source("Use", "class Screen(val box: PenBox) {\n    fun one() = Mode.first { box.tool.paint() }\n}")

        assertEquals(THE_ONLY_CALL, reached(PEN))
    }

    @Test
    fun `what Java holds under a known name counts, as it may be a value that is called`() {
        boxes()
        write(
            "src/demo/Kit.java",
            "package demo;",
            "public class Kit<F> {",
            "    public F filter;",
            "    public F getLast() { return filter; }",
            "    public F getMAP() { return filter; }",
            "}",
        )
        write("src/demo/Mode.java", "package demo;", "public enum Mode { any, find }")
        source("Dsl", "class Host(val box: BrushBox)")
        source(
            "Use",
            """
            class Screen(val box: PenBox, val kit: Kit<(Host.() -> Int) -> Int>) {
                fun one() = kit.filter { box.tool.paint() }
                fun two() = kit.last { box.tool.paint() }
                fun three() = kit.map { box.tool.paint() }
                fun four() = Mode.find { box.tool.paint() }
                fun five() = listOf(1).first { box.tool.paint() }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 possible, 6 possible, 7 exact", reached(PEN))
        assertEquals("3 possible, 4 possible, 5 possible, 6 possible", reached(BRUSH))
    }

    @Test
    fun `an annotation or a comment inside a declaration hides no name`() {
        boxes()
        source(
            "Dsl",
            """
            annotation class Named(val name: String)
            class Host(val box: BrushBox)
            class Slot
            fun @receiver:Named("a/b = {c}") Slot.last(block: Host.() -> Int) = 1
            fun /* gives the block **/ first(block: Host.() -> Int) = 1
            enum /* of the ways */ class Mode { any, find; operator fun invoke(block: Host.() -> Int) = 1 }
            """,
        )
        source(
            "Use",
            """
            class Screen(val box: PenBox, val slot: Slot) {
                fun one() = slot.last { box.tool.paint() }
                fun two() = first { box.tool.paint() }
                fun three() = Mode.find { box.tool.paint() }
                fun four() = listOf(1).map { box.tool.paint() }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 possible, 6 exact", reached(PEN))
        assertEquals("3 possible, 4 possible, 5 possible", reached(BRUSH))
    }

    @Test
    fun `a comment after its name hides no declaration`() {
        boxes()
        source(
            "Dsl",
            """
            class Host(val box: BrushBox)
            class Slot {
                operator fun invoke(block: Host.() -> Int) = 1
                fun first /* of them */ (block: Host.() -> Int) = 1
            }
            class Kit(slot: Slot) {
                val last // the slot
                    : Slot = slot
                val any /* the slot */ : Slot = slot
            }
            """,
        )
        source(
            "Use",
            """
            class Screen(val box: PenBox, val slot: Slot, val kit: Kit) {
                fun one() = slot.first { box.tool.paint() }
                fun two() = kit.last { box.tool.paint() }
                fun three() = kit.any { box.tool.paint() }
                fun four() = listOf(1).map { box.tool.paint() }
            }
            """,
        )

        assertEquals("3 possible, 4 possible, 5 possible, 6 exact", reached(PEN))
        assertEquals("3 possible, 4 possible, 5 possible", reached(BRUSH))
    }

    private companion object {
        const val THE_ONLY_CALL = "3 possible"
    }
}
