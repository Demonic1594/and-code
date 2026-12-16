package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `files_read_symbol` finding the file its `file` names (`andcode-files-read.py`, `_the_file`): from the
 * folder given in `path` as well as from the current directory, where an agent that passed the folder used to
 * be told `no such file or directory` for a file that is there.
 */
class FilesReadSymbolFileScriptTest : FilesScriptProject() {
    @Test
    fun `file is taken from the folder given in path, as it is from the current directory`() {
        write("src/demo/nested/Deep.kt", "package demo.nested", "", "class Deep {", "    fun dig(): Int = 1", "}")
        val fromPath = tool("files_read_symbol", """{"name": "Deep", "file": "demo/nested/Deep.kt", "path": "src", "body": false}""")
        assertTrue(fromPath, fromPath.startsWith("== src/demo/nested/Deep.kt:3-5 class Deep (3 lines)"))
        assertEquals(fromPath, tool("files_read_symbol", """{"name": "Deep", "file": "src/demo/nested/Deep.kt", "body": false}"""))
        assertEquals(
            "== src/demo/nested/Deep.kt:3-5 class Deep (3 lines)",
            tool("files_read_symbol", """{"file": "demo/nested/Deep.kt", "line": 3, "path": "src", "body": false}""").lines()[0],
        )
        // A file that is in neither place is still an error.
        assertEquals(
            "ERROR file must be a file",
            callTool("files_read_symbol", """{"name": "Deep", "file": "demo/nowhere.kt", "path": "src"}"""),
        )
    }
}
