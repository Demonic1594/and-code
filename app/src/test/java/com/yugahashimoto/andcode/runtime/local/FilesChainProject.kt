package com.yugahashimoto.andcode.runtime.local

import org.junit.Assume.assumeTrue
import org.junit.Before

/** A project of two classes, Pen and Brush, which both have a `paint`, for asking which of them a chain of receivers reaches. */
abstract class FilesChainProject : FilesScriptProject() {
    @Before
    fun writeTools() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
        source("Tools", "class Pen {\n    fun paint(): Int = 1\n}\nclass Brush {\n    fun paint(): Int = 2\n}")
    }

    /** Writes [text] to src/<package>/<name>.kt, below the line of its package. */
    protected fun source(
        name: String,
        text: String,
        inPackage: String = "demo",
    ) = write("src/$inPackage/$name.kt", "package $inPackage\n${text.trimIndent().trim()}")

    /** Two more classes, each with a `tool` of one of those. */
    protected fun boxes() =
        source(
            "Boxes",
            """
            class PenBox(val tool: Pen)
            class BrushBox(val tool: Brush)
            fun penBox() = PenBox(Pen())
            fun brushBox() = BrushBox(Brush())
            """,
        )

    /** The lines files_impact lists as callers of [symbol] (of the one at [line] of [file]), with how sure it is of each. */
    protected fun reached(
        symbol: String,
        line: Int? = null,
        file: String = "Other",
        confidence: String = "possible",
    ): String {
        val at = if (line == null) "" else """"file": "src/demo/$file.kt", "line": $line, """
        val reply = tool("files_impact", """{"symbol": "$symbol", $at"depth": 1, "min_confidence": "$confidence"}""")
        return ROW.findAll(reply).map { it.groupValues }.sortedBy { it[1].toInt() }.joinToString { "${it[1]} ${it[2]}" }
    }

    protected companion object {
        const val PEN = "Pen.paint"
        const val BRUSH = "Brush.paint"
        val ROW = Regex("""(?m)^\s+(\d+) (exact|likely|possible): """)
    }
}
