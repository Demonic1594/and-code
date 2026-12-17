package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `files_check` on JSON with comments and trailing commas (`andcode-files-mcp.py`, `_check_json`): clean in
 * the files whose format allows them, which a strict parser called broken in 20 of a fresh VS Code checkout's
 * 22 problems, and an error everywhere else.
 */
class FilesCheckJsoncScriptTest : FilesMcpScriptHarness() {
    private val withComments =
        "{\n  // compiler options\n  \"compilerOptions\": {\"strict\": true,},\n  \"include\": [\"src\"], /* only */\n}"

    @Test
    fun `comments and trailing commas are clean where the file format allows them`() {
        for (file in listOf(
            "tsconfig.json",
            "tsconfig.test.json",
            "jsconfig.json",
            "x.code-workspace",
            ".vscode/settings.json",
            ".vscode/tasks.json",
            ".devcontainer/devcontainer.json",
            "web/language-configuration.json",
            "deno.json",
        )) {
            assertNull(file, check(file, withComments))
        }
        // The same text is an error in any other .json file, as it is to the program that reads it.
        for (file in listOf("config/settings.json", "package.json", "notes.code-workspace.json")) {
            assertTrue(file, check(file, withComments)!!.startsWith("line 2: "))
        }
    }

    @Test
    fun `a real error in such a file is still reported, on its own line`() {
        assertTrue(check("tsconfig.json", "{\n  // comment\n  \"a\": [1, 2,],\n  \"b\": ,\n}")!!.startsWith("line "))
        assertTrue(check(".vscode/settings.json", "{\n\t\"a\": 1\n\t\"b\": 2\n}")!!.startsWith("line 3: "))
        // A comment mark, or a comma before a brace, inside a string is text.
        assertNull(check("tsconfig.json", "{\"u\": \"http://x, }\", \"v\": 1 // c\n}"))
        assertNull(check("config/settings.json", "{\"debug\": true}"))
    }

    @Test
    fun `check lists only the file that is broken`() {
        write("tsconfig.json", "{", "  // strict", "  \"compilerOptions\": {\"strict\": true,},", "}")
        write("config/bad.json", "{", "  // not allowed here", "  \"a\": 1,", "}")
        val report = tool("files_check", """{"lint": false}""", setup = NO_TYPESCRIPT)
        assertTrue(report, report.lines().first().startsWith("Checked 7 file(s) (3 json, 1 python); 1 problem(s)"))
        assertTrue(report, report.lines()[1].startsWith("config/bad.json: json syntax: line 2: "))
        assertTrue(report, report.lines().none { it.startsWith("tsconfig.json") })
    }

    @Test
    fun `a code-workspace file is checked as the JSON with comments it is`() {
        // It was left out of the check altogether: only .json reached the checker.
        assertEquals("json", python("from pathlib import Path", "print(m._checker_for(Path('top.code-workspace'))[0])"))
        write("top.code-workspace", "{", "  // folders", "  \"folders\": [{ \"path\": \".\" },]", "}")
        val report = tool("files_check", """{"paths": ["top.code-workspace"], "lint": false}""")
        assertTrue(report, report.startsWith("Checked 1 file(s) (1 json); 0 problem(s)"))
    }

    private fun check(
        file: String,
        text: String,
    ): String? {
        val asked = python("import json", "from pathlib import Path", "print(json.dumps(m._check_json(Path(r'''$file'''), r'''$text''')))")
        return JSONObject("{\"v\": $asked}").optString("v").ifEmpty { null }
    }
}
