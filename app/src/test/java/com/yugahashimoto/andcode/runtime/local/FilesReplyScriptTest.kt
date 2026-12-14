package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Replies of the files server that a device test found misleading: a file with one syntax error that
 * showed no symbols at all, a reply longer than the budget it was given, an installed linter that was
 * skipped without a word, and test advice that repeated the call it answered.
 */
class FilesReplyScriptTest : FilesScriptProject() {
    @Test
    fun `a python file with a syntax error still lists its definitions`() {
        write(
            "tool/broken.py",
            "class Report:",
            "    def render(self):",
            "        pass",
            "",
            "def c01():",
            "    return 1",
            "",
            "def broken(:",
            "    pass",
        )

        assertTrue(tool("files_find_symbol", """{"name": "c01"}""").contains("broken.py:5: function c01"))
        val map = tool("files_project_map", """{"path": "tool/broken.py"}""")
        assertTrue(map, map.contains("class Report") && map.contains("method render") && map.contains("function broken"))
    }

    @Test
    fun `a cut reply stays within max_chars, notice included`() {
        write("many.txt", *Array(400) { "needle on line $it with some text after it" })

        val reply = tool("files_search", """{"pattern": "needle", "max_chars": 300}""")

        assertTrue(reply, reply.length <= 300)
        assertTrue(reply, reply.endsWith("narrow the path or raise max_chars"))
    }

    @Test
    fun `an installed linter the project does not configure is named, not passed over in silence`() {
        write("tool/a.py", "x: int = 'a'")
        write("web/app.ts", "let x: number = 'a'")
        val bin = folder.newFolder("bin")
        for (name in listOf("pyright", "tsc")) {
            File(bin, name).apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
        }
        val reply =
            python(
                "import json, os",
                "os.environ['PATH'] = r'''${bin.absolutePath}''' + os.pathsep + os.environ['PATH']",
                "request = {'name': 'files_check', 'arguments': {'linters': ['pyright', 'tsc']}}",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "print(result['content'][0]['text'])",
            )

        assertTrue(reply, reply.contains("pyright is installed but was not run: it runs only where the project configures it"))
        assertTrue(reply, reply.contains("tsc is installed but was not run: it runs only where the project configures it (tsconfig.json)"))
    }

    @Test
    fun `with scope all and nothing to run, the advice is not to pass scope all`() {
        // A Python project asked for its Go tests: there are none to run, whatever the scope.
        write("pyproject.toml", "[project]", "name = \"demo\"")
        val reply = callTool("files_run_tests", """{"scope": "all", "runner": "go"}""")

        assertTrue(reply, reply.startsWith("Nothing to run for"))
        assertFalse(reply, reply.contains("Pass scope: \"all\""))
    }
}
