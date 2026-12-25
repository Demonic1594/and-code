package com.yugahashimoto.andcode.runtime.local

import org.junit.Assume.assumeTrue
import org.junit.Before

/**
 * What the tests of TypeScript and JavaScript read by their syntax trees share. Skipped where the host's python3 lacks tree-sitter
 * or their grammars.
 */
open class FilesSyntaxScriptProject : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its TypeScript and JavaScript grammars", readsScriptsByTree())
    }

    protected fun rename(
        symbol: String,
        file: String,
        line: Int,
        name: String,
    ) = tool("files_rename_symbol", """{"symbol": "$symbol", "file": "$file", "line": $line, "new_name": "$name", "dry_run": false}""")

    /** What files_find_references says of each line that uses [name], defined in [file] on [line], by the file it is in. */
    protected fun uses(
        name: String,
        file: String,
        line: Int,
    ): Map<String, List<String>> {
        val rows = linkedMapOf<String, MutableList<String>>()
        var path = ""
        for (row in tool("files_find_references", """{"name": "$name", "file": "$file", "line": $line}""").lines()) {
            if (SOURCE.matches(row)) {
                path = row
            } else if (row.startsWith("  ")) {
                rows.getOrPut(path) { mutableListOf() } += row.trim().replace(Regex(": .* — "), ": ")
            }
        }
        return rows
    }

    private companion object {
        val SOURCE = Regex("""src/\S+\.(?:tsx?|js)""")
    }
}
