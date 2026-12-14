package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The targeted reading tools (`andcode-files-read.py`) the `and-code-files` MCP server loads, run
 * under the host's python3 against a small project. Definitions are read whole, with their doc
 * comment and only the imports they use, the same with the call graph's models, without them and
 * with every program hidden; slices of many files come back in one reply within its budget.
 * Skipped where python3 is missing.
 */
class FilesReadScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var cache: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        cache = folder.newFolder("cache")
        write(
            "src/demo/Greeter.kt",
            "package demo",
            "",
            "import java.util.UUID",
            "import kotlin.math.max",
            "import demo.util.Helper as H",
            "",
            "/**",
            " * Says hello.",
            " */",
            "@Suppress(\"unused\")",
            "class Greeter(private val name: String) {",
            "    fun text(): String = \"Hello, \$name\"",
            "",
            "    /** Loud text. */",
            "    fun loud(): String {",
            "        val id = UUID.randomUUID()",
            "        return text().uppercase() + max(1, 2) + \"}\"",
            "    }",
            "}",
            "",
            "fun render() {",
            "    println(\"{ not a brace\")",
            "}",
        )
        write(
            "tools/report.py",
            "import json",
            "import os",
            "from collections import (",
            "    OrderedDict,",
            "    defaultdict,",
            ")",
            "",
            "",
            "class Report:",
            "    @property",
            "    def size(self):",
            "        return len(os.sep)",
            "",
            "    def render(self, rows):",
            "        return json.dumps(rows)",
            "",
            "",
            "def render():",
            "    return defaultdict(list)",
        )
        write(
            "web/app.ts",
            "import React, { useState } from 'react';",
            "import { unused } from './x';",
            "import * as path from 'path';",
            "",
            "export function render(a: number): string {",
            "  const [s] = useState(path.sep);",
            "  return s;",
            "}",
        )
        write("notes/big.txt", *(1..3000).map { "line $it" }.toTypedArray())
        File(project, "notes/blob.bin").writeBytes(byteArrayOf(1, 0, 2))
    }

    @Test
    fun `a method comes with its doc comment and only the imports it uses`() {
        listOf(Mode.GRAPH, Mode.NO_GRAPH, Mode.NO_PROGRAMS).forEach { mode ->
            val text = tool("files_read_symbol", """{"name": "Greeter.loud"}""", mode)
            assertTrue(text, text.startsWith("== src/demo/Greeter.kt:15-18 method Greeter.loud (4 lines)\nimports: 2 of 3"))
            assertTrue(text, text.contains("3\timport java.util.UUID\n 4\timport kotlin.math.max\n"))
            assertFalse(text, text.contains("Helper"))
            assertTrue(text, text.contains("14\t    /** Loud text. */\n15\t    fun loud(): String {"))
            assertTrue("$mode: $text", text.endsWith("18\t    }"))
        }
    }

    @Test
    fun `an outline shows where each definition ends in brace languages`() {
        listOf(Mode.GRAPH, Mode.NO_GRAPH).forEach { mode ->
            // ctags gives no end line for Kotlin or TypeScript, so before, these showed only the start.
            val kotlin = tool("files_outline", """{"path": "src/demo/Greeter.kt"}""", mode)
            assertTrue("$mode: $kotlin", kotlin.contains("method loud  [15-18]"))
            assertTrue("$mode: $kotlin", kotlin.contains("function render  [21-23]"))
            val typescript = tool("files_outline", """{"path": "web/app.ts"}""", mode)
            assertTrue("$mode: $typescript", typescript.contains("function render  [5-8]"))
        }
    }

    @Test
    fun `names may be qualified, numbered, several, or found by file and line`() {
        val several = tool("files_read_symbol", """{"name": ["Report.size", "report.render", "/Report/render"]}""")
        // One import list for the file, covering every definition read from it.
        assertTrue(several, several.contains("== tools/report.py:11-12 method Report.size (2 lines)\nimports: 3 of 3\n"))
        assertTrue(several, several.contains("method Report.size") && several.contains("10\t    @property"))
        assertTrue(several, several.contains("== tools/report.py:18-19 function render"))
        assertTrue(several, several.contains("== tools/report.py:14-15 method Report.render"))
        assertTrue(several, several.contains("imports: shown with the first definition from this file above"))

        // Sorted by path and line: Greeter.kt, report.py's two, then app.ts.
        val second = tool("files_read_symbol", """{"name": "render[3]"}""")
        assertTrue(second, second.startsWith("== web/app.ts:5-8 function render"))
        assertTrue(second, second.contains("1\timport React, { useState } from 'react';") && !second.contains("unused"))
        assertTrue(second, second.contains("3\timport * as path from 'path';"))

        val ambiguous = tool("files_read_symbol", """{"name": "render", "max_results": 1}""")
        assertTrue(ambiguous, ambiguous.contains("'render': 4 definitions, first 1 shown"))
        assertTrue(ambiguous, ambiguous.contains("  web/app.ts:5 function render"))

        val around = tool("files_read_symbol", """{"file": "src/demo/Greeter.kt", "line": 17}""")
        assertTrue(around, around.startsWith("== src/demo/Greeter.kt:15-18 method Greeter.loud"))

        val missing = tool("files_read_symbol", """{"name": "Nowhere"}""")
        assertTrue(missing, missing.startsWith("'Nowhere': no definition found"))
    }

    @Test
    fun `body false gives the signature and the members`() {
        val text = tool("files_read_symbol", """{"name": "Greeter", "body": false, "imports": "none"}""")
        assertEquals(
            listOf(
                "== src/demo/Greeter.kt:11-19 class Greeter (9 lines)",
                " 7\t/**",
                " 8\t * Says hello.",
                " 9\t */",
                "10\t@Suppress(\"unused\")",
                "11\tclass Greeter(private val name: String) {",
                "  \t⋮",
                "members:",
                "  12 method text",
                "  15-18 method loud",
            ).joinToString("\n"),
            text,
        )
    }

    @Test
    fun `slices of many files come back in one reply, merged, with errors kept apart`() {
        val text =
            tool(
                "files_read_slices",
                """{"slices": ["tools/report.py:9-12", "tools/report.py:11-15", "web/app.ts#L5-L6",
                    {"path": "src/demo/Greeter.kt", "start": 21, "end": -1}, "src/demo/Greeter.kt:1",
                    "missing.kt:3", "notes/blob.bin", "src", "web/app.ts:99"]}""",
            )
        assertTrue(text, text.startsWith("== tools/report.py (19 lines): 9-15\n 9\tclass Report:\n"))
        assertTrue(text, text.contains("15\t        return json.dumps(rows)\n\n== web/app.ts (8 lines): 5-6\n"))
        assertTrue(text, text.contains("== src/demo/Greeter.kt (23 lines): 1, 21-23\n 1\tpackage demo\n  \t⋮\n21\tfun render() {"))
        assertTrue(text, text.contains("missing.kt: no such file or directory: missing.kt"))
        assertTrue(text, text.contains("notes/blob.bin: binary file, not shown"))
        assertTrue(text, text.contains("src: is a directory"))
        assertTrue(text, text.contains("web/app.ts:99: past the end, the file has 8 line(s)"))

        val context = tool("files_read_slices", """{"slices": ["web/app.ts:6"], "context": 1, "line_numbers": false}""")
        assertEquals(
            "== web/app.ts (8 lines): 5-7\nexport function render(a: number): string {\n  const [s] = useState(path.sep);\n  return s;",
            context,
        )
    }

    @Test
    fun `replies stay within max_chars and say which lines are left`() {
        val text =
            tool(
                "files_read_slices",
                """{"slices": ["notes/big.txt:1-400", "notes/big.txt:900-1300", "web/app.ts:1-2"], "max_chars": 900}""",
            )
        assertTrue("${text.length}", text.length <= 900)
        assertTrue(text, text.contains(" not shown (reply budget); read them with files_read_slices ['notes/big.txt:"))
        assertTrue(text, text.contains(", 900-1300 not shown") && text.contains("'notes/big.txt:900-1300']"))
        // The short slice keeps all of itself; the long one gets the rest.
        assertTrue(
            text,
            text.endsWith("== web/app.ts (8 lines): 1-2\n1\timport React, { useState } from 'react';\n2\timport { unused } from './x';"),
        )

        listOf(500, 800, 3000).forEach { budget ->
            val symbols = tool("files_read_symbol", """{"name": ["Greeter", "render", "Report"], "max_chars": $budget}""")
            assertTrue("$budget: ${symbols.length}", symbols.length <= budget)
        }
    }

    @Test
    fun `a comment on an import line, and a Go import by its module, cost no import`() {
        write(
            "go/hi.go",
            "package hi",
            "",
            "import \"fmt\"",
            "",
            "func Hi() {",
            "    fmt.Println(\"hi\")",
            "}",
        )
        write(
            "py/dump.py",
            "import json  # noqa: F401 - re-exported",
            "import os",
            "",
            "",
            "def dump():",
            "    return json.dumps(os.getcwd())",
        )
        write(
            "kt/Size.kt",
            "package kt",
            "",
            "import java.io.File // the file",
            "import java.util.Locale /* the locale */",
            "",
            "class Size {",
            "    fun size(f: File): String = f.path.lowercase(Locale.ROOT)",
            "}",
        )

        // The name a body uses is not to be taken from a comment, nor the keyword of a Go import.
        val go = tool("files_read_symbol", """{"name": "Hi", "file": "go/hi.go"}""")
        assertTrue(go, go.contains("imports: 1 of 1\n1\tpackage hi\n \t⋮\n3\timport \"fmt\"\n"))

        val python = tool("files_read_symbol", """{"name": "dump", "file": "py/dump.py"}""")
        assertTrue(python, python.contains("imports: 2 of 2\n1\timport json  # noqa: F401 - re-exported\n2\timport os\n"))

        val kotlin = tool("files_read_symbol", """{"name": "Size.size", "file": "kt/Size.kt"}""")
        assertTrue(kotlin, kotlin.contains("imports: 2 of 2\n1\tpackage kt\n \t⋮\n3\timport java.io.File // the file\n"))
    }

    @Test
    fun `a slice that is not one fails no other slice, and open ranges join the closed ones`() {
        val text =
            tool(
                "files_read_slices",
                """{"slices": ["tools/report.py:1-2", "", "tools/report.py:3\n4", "web/app.ts", "web/app.ts:1",
                    "web/app.ts:8", "web/app.ts:8-"]}""",
            )

        // Each bad slice is named on its own; the good ones still come back.
        assertTrue(text, text.contains("tools/report.py (19 lines): 1-2\n1\timport json\n2\timport os\n"))
        assertTrue(text, text.contains("'': not a slice: "))
        assertTrue(text, text.contains("'tools/report.py:3\\n4': not a slice: "))

        // A whole file, its first line, its last and its last to the end are one range: the file.
        assertTrue(text, text.contains("== web/app.ts (8 lines)\n1\timport React, { useState } from 'react';\n"))
    }

    private enum class Mode { GRAPH, NO_GRAPH, NO_PROGRAMS }

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    /** A tool's reply text, failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
        mode: Mode = Mode.GRAPH,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val reply =
            JSONObject(
                python(
                    "import json, os",
                    "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${cache.canonicalPath}'''",
                    "os.chdir(r'''${project.canonicalPath}''')",
                    // Without the call graph module, definitions end where the server's own finder says.
                    if (mode != Mode.GRAPH) "m.MODULES.pop('andcode_files_graph', None)" else "",
                    // Hides ripgrep and ctags, as on a guest that lacks them.
                    if (mode == Mode.NO_PROGRAMS) "m._which = lambda *names: None" else "",
                    "request = json.loads(r'''$request''')",
                    "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                    "print(json.dumps(reply['result']))",
                ),
            )
        check(!reply.optBoolean("isError")) { reply.toString() }
        return reply.getJSONArray("content").getJSONObject(0).getString("text")
    }

    /** Loads the files server, which loads the scripts beside it, as module `m` and runs [lines]. */
    private fun python(vararg lines: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        // -B: loading the scripts must not leave a __pycache__ beside them in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
