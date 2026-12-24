package com.yugahashimoto.andcode.runtime.local

import org.junit.Assume.assumeTrue
import org.junit.Before

/**
 * What the tests of Java's call graph share: the answers of files_callees and files_impact, a line each. Skipped where the
 * host's python3 lacks tree-sitter or its Java grammar.
 */
open class FilesJavaProject : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Java grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_java"))
    }

    /** What [symbol] calls, down to what is only possible, as "exact line 4: method Fixed.of". */
    protected fun callees(symbol: String): List<String> =
        tool("files_callees", """{"symbol": "$symbol", "min_confidence": "$LOWEST"}""").lines().filter { " line " in it }.map {
            it.trim().replace(Regex(" +line "), " line ").replace(Regex(": \\S+ "), ": ")
        }

    /** What uses [symbol] itself, down to what is only possible, as "5 exact: Fixed.two". */
    protected fun callers(
        symbol: String,
        depth: Int = 1,
        line: Int? = null,
    ): List<String> =
        tool("files_impact", """{"symbol": "$symbol", "depth": $depth, "line": $line, "min_confidence": "$LOWEST"}""").lines()
            .filter { it.startsWith("    ") }.map { it.trim().substringBefore(" — ") }

    protected companion object {
        const val DEMO = "package demo;"
        private const val LOWEST = "possible"
    }
}
