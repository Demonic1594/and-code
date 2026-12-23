package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What a rename stands on: which characters of a file are code (`andcode-files-text.py`), which module of the project an import
 * of JavaScript names (`andcode-files-packages.py`), and what the graph (`andcode-files-graph.py`) reads of imports, bases and
 * definitions.
 */
class FilesRenameReadingScriptTest : FilesScriptProject() {
    /** [source] in [language] with a dot for each character of a comment, a string or, with [markup], of the text between two tags. */
    private fun codeOf(
        language: String,
        source: String,
        markup: Boolean = false,
    ): String {
        val request = JSONObject().put("language", language).put("source", source).put("markup", markup)
        val output =
            python(
                "import json",
                "given = json.loads(r'''$request''')",
                "texts, code = m.TEXT.parts(given['source'], given['language'], given['markup'])",
                "shown = list(given['source'])",
                "for start, end, _ in texts:",
                "    inner = [(low, high) for low, high in code if start <= low and high <= end]",
                "    for at in range(start, end):",
                "        if shown[at] != '\\n' and not any(low <= at < high for low, high in inner):",
                "            shown[at] = '·'",
                "print(json.dumps(''.join(shown)))",
            )
        return JSONArray("[$output]").getString(0)
    }

    private fun graph(vararg lines: String): String = python(listOf("graph = m.MODULES['andcode_files_graph']") + lines)

    @Test
    fun `an expression in a string is code and a string in it is text again`() {
        val cases =
            listOf(
                Triple(
                    KOTLIN,
                    "val a = \"x \${if (b) \"none\" else name(1)} y \$name z\" + name",
                    "val a = ·····if (b) ······ else name(1)·····name··· + name",
                ),
                Triple(
                    JS,
                    "const a = `x \${xs.map(x => `\${name(x)} name`)} name`;",
                    "const a = ·····xs.map(x => ···name(x)·······)·······;",
                ),
                Triple(
                    "csharp",
                    "var a = \$\"x {name(1)} {{name}}\" + \"{name}\";",
                    "var a = ·····name(1)··········· + ········;",
                ),
                Triple(
                    "swift",
                    "let a = \"x \\(name(\"b\")) name\" + name",
                    "let a = ·····name(···)······· + name",
                ),
                Triple(
                    "ruby",
                    "a = \"x #{name(\"b\")} name\" + '#{name}' # name",
                    "a = ·····name(···)······· + ········· ······",
                ),
            )

        cases.forEach { (language, source, code) -> assertEquals(code, codeOf(language, source)) }
    }

    @Test
    fun `a comment in a comment, a quote between quotes and a name between backquotes`() {
        assertEquals("························ name ·······", codeOf(KOTLIN, "/* one /* two */ name */ name // name"))
        assertEquals("when (c) { ··· -> name; ···· -> `my name` }", codeOf(KOTLIN, "when (c) { '\"' -> name; '\\'' -> `my name` }"))
        assertEquals(
            "val raw = ················name(···)······· + name",
            codeOf(KOTLIN, "val raw = \"\"\"a \"quoted\" \${name(\"b\")} \\\"\"\"\" + name"),
        )
    }

    @Test
    fun `a slash divides or begins an expression, and an angle compares or begins a tag`() {
        assertEquals(
            "const r = a / name / b; const q = ········.test(name);",
            codeOf(JS, "const r = a / name / b; const q = /name\"/g.test(name);"),
        )
        assertEquals(
            "return ··········.test(name) ? ······ : name;",
            codeOf(JS, "return /[/\"]name/.test(name) ? \"name\" : name;"),
        )
        val typed = "const f = <T,>(x: T) => name; const g = a < name && b > c;"
        assertEquals(typed, codeOf("typescript", typed, markup = true))
    }

    @Test
    fun `a file that begins with a tag or an expression is read to its end`() {
        assertEquals("<b>····</b>", codeOf(JS, "<b>name</b>", markup = true))
        assertEquals("······.test(name)", codeOf(JS, "/name/.test(name)"))
        val unclosed = "<b>{name ".repeat(40)
        assertEquals(unclosed, codeOf(JS, unclosed, markup = true))
    }

    @Test
    fun `what stands between two tags is text, and what stands in braces there is code`() {
        val source =
            """
            const a = (
              <p title="name" size={name("a")}>
                It's name {name} // name
                <Name.Item {...name} /> name
              </p>
            );
            """.trimIndent()
        val code =
            """
            const a = (
              <p title=······ size={name(···)}>
            ··············{name}········
            ····<Name.Item {...name} />·····
            ··</p>
            );
            """.trimIndent()

        assertEquals(code, codeOf(JS, source, markup = true))
    }

    @Test
    fun `an import by a package's name, by its own imports or by a path setting is a module of the project`() {
        write(
            "packages/core/package.json",
            """{"name": "@acme/core", "main": "dist/index.js",""",
            """ "exports": {".": {"types": "./dist/index.d.ts"}, "./fmt": "./dist/fmt.js", "./parts/*": "./dist/parts/*.js"},""",
            """ "imports": {"#db": {"node": "./src/db/node.js", "default": "./src/db/web.js"}}}""",
        )
        write("packages/web/package.json", """{"name": "web", "dependencies": {"react": "18", "@acme/core": "*"}}""")
        write("packages/web/tsconfig.json", """{"extends": "../../tsconfig.base.json"}""")
        write(
            "tsconfig.base.json",
            "{",
            "  // what the others extend",
            """  "compilerOptions": {"paths": {"@/*": ["./packages/web/src/*"], "@/kit/*": ["./packages/kit/*"],}},""",
            "}",
        )
        val asked =
            listOf(
                Triple("@acme/core", "web", "packages/core/src/index"),
                Triple("@acme/core/fmt", "web", "packages/core/src/fmt"),
                Triple("@acme/core/parts/row", "web", "packages/core/src/parts/row"),
                Triple("#db", "core", "packages/core/src/db/web"),
                Triple("@/list", "web", "packages/web/src/list"),
                Triple("@/kit/row", "web", "packages/kit/row"),
                Triple("react", "web", ELSEWHERE),
                Triple("node:fs", "web", ELSEWHERE),
                Triple("path", "web", ELSEWHERE),
                Triple("#db", "web", "unknown"),
                Triple("react", "core", "unknown"),
            )
        val requests = JSONArray(asked.map { (spec, folder, module) -> JSONArray(listOf(spec, folder, module)) })

        val output =
            graph(
                "import json, os",
                "root = os.getcwd()",
                "packages = graph._js_packages(root)",
                "for spec, folder, module in json.loads(r'''$requests'''):",
                "    caller = f'{root}/packages/{folder}/src/a.ts'",
                "    inside = packages.inside(spec, caller)",
                "    elsewhere = '$ELSEWHERE' if packages.outside(spec, caller) else 'unknown'",
                "    named = sorted(os.path.relpath(each, root) for each in inside or ())",
                "    print(spec, folder, module if module in named else named or elsewhere)",
            )

        assertEquals(asked.joinToString("\n") { (spec, folder, module) -> "$spec $folder $module" }, output)
    }

    @Test
    fun `an import in a comment is none, and a comment in an import is no part of it`() {
        val source =
            listOf(
                "/** import { old } from './old' */",
                "import {",
                "  first, // the first one",
                "  second as other, /* and { more } */",
                "} from './kit'",
                "import * as all from './all'",
            ).joinToString("\n")

        val output =
            graph(
                "import json",
                "text = json.loads(r'''${JSONArray(listOf(source))}''')[0]",
                "names = graph._build_model(text, 'typescript', [])['js']",
                "print('\\n'.join(f'{name} {module} {there}' for name, (module, there) in sorted(names.items())))",
            )

        assertEquals("all ./all *\nfirst ./kit first\nother ./kit second", output)
    }

    @Test
    fun `the bases of a Python class are read whatever they are written like`() {
        val bases =
            listOf("(Base)", "[T](Base[T], other.Mixin)", "(_Private, metaclass=Meta)", "(lower, Dict[str, List[int]])", "(make(Base))")

        val output =
            graph(
                "print('\\n'.join(' '.join(graph._PY_SUPER_NAME.findall(graph._python_bases(each))) for each in ${bases.map { "'$it'" }}))",
            )

        assertEquals("Base\nBase Mixin\n_Private\nlower Dict\nmake", output)
    }

    @Test
    fun `a Python function under a condition is a definition`() {
        write(
            "kit.py",
            "import sys",
            "",
            "if sys.platform == 'win32':",
            "    def where():",
            "        return 1",
            "else:",
            "    try:",
            "        import missing",
            "    except ImportError:",
            "        def where():",
            "            return 2",
            "",
            "print(where())",
        )

        val reply = tool("files_find_symbol", """{"name": "where", "path": "kit.py"}""")

        assertEquals(reply, listOf("4", "10"), Regex("""kit\.py:(\d+)""").findAll(reply).map { it.groupValues[1] }.toList())
    }

    @Test
    fun `a form feed and a line separator end no line, neither for a definition nor for a use`() {
        write(
            "a.js",
            "const t = 'a\u2028b'\n\u000C\nexport function show(x) { return x }\nexport const go = () => show('\u2028', show(1))",
        )
        write("K.kt", "package d\n\nval t = \"a\u2028b\"\n\u000C\nfun draw(x: Int) = x\n\nfun go() = \"\u2028\" + draw(draw(1))")

        val outline = tool(OUTLINE, """{"path": "K.kt"}""")
        val script = tool("files_rename_symbol", """{"symbol": "show", "new_name": "paint", "dry_run": false}""")
        val kotlin = tool("files_rename_symbol", """{"symbol": "draw", "new_name": "paint", "dry_run": false}""")

        assertTrue(outline, "function draw  [5-5]  fun draw(x: Int) = x" in outline.lines())
        assertEquals(
            script,
            "const t = 'a\u2028b'\n\u000C\nexport function paint(x) { return x }\nexport const go = () => paint('\u2028', paint(1))\n",
            File(project, "a.js").readText(),
        )
        assertEquals(
            kotlin,
            "package d\n\nval t = \"a\u2028b\"\n\u000C\nfun paint(x: Int) = x\n\nfun go() = \"\u2028\" + paint(paint(1))\n",
            File(project, "K.kt").readText(),
        )
        assertTrue(kotlin, kotlin.contains("@@ -3,5 +3,5 @@"))
    }

    @Test
    fun `a definition is read whole after a form feed, a line separator or a carriage return`() {
        write("A.java", "package p;\n\u000C\n\u000C\npublic class A {\n    public int alpha() {\n        return 1;\n    }\n}")
        write("s.ts", "const sep = 'a\u2028b'\n// one\rtwo\n\nexport function beta() {\n  return 2\n}")

        val java = tool("files_read_symbol", """{"name": "A.alpha"}""")
        val script = tool("files_read_symbol", """{"name": "beta"}""")

        assertTrue(java, "return 1;" in java && "5-7" in java)
        assertTrue(script, "return 2" in script && "4-6" in script)
    }

    @Test
    fun `a declaration with its parameters below it ends with them where it has no body`() {
        write("Log.kt", LOG)
        write(
            "s.ts",
            "export function build(\n  a: number,\n): [\n  number,\n  string,\n] {\n  return [a, '']\n}\n\n" +
                "export type Make = (\n  a: number,\n) => void\n\nexport const rest = { make: 1 }",
        )

        val kotlin = tool(OUTLINE, """{"path": "Log.kt"}""")
        val script = tool(OUTLINE, """{"path": "s.ts"}""")
        val used = tool(IMPACT, """{"symbol": "Log.Entry"}""")

        assertTrue(kotlin, "[4-8]" in kotlin)
        assertTrue(script, "[1-8]" in script)
        assertTrue(used, "10 exact: Log (use)" in used)
    }

    @Test
    fun `a declaration with its parameters below it holds a body that follows on lines of its own`() {
        write(
            "a.kt",
            "fun twice(x: Int) = x * 2\n\nfun total(\n    xs: List<Int>,\n): Int = xs\n    .map { twice(it) }\n    .sum()\n\n" +
                "fun after() = 1",
        )
        write(
            "b.ts",
            "export function total(\n  xs: number[],\n): number\n// adds them up\n{\n  return half(1);\n}\n\n" +
                "function half(x: number) {\n  return x;\n}",
        )

        val kotlin = tool(OUTLINE, """{"path": "a.kt"}""")
        val script = tool(OUTLINE, """{"path": "b.ts"}""")

        assertTrue(kotlin, "[3-7]" in kotlin)
        assertTrue(script, "[1-7]" in script)
    }

    @Test
    fun `a call in a list or between brackets is no method of the class around it`() {
        write("a.ts", "export class A {\n  all = [\n    build(1),\n    other(\n      2,\n    ),\n  ];\n\n  go() {\n    return 1;\n  }\n}")

        val refusal = runCatching { tool(IMPACT, """{"symbol": "other"}""") }.exceptionOrNull()?.message.orEmpty()
        val found = tool(IMPACT, """{"symbol": "go"}""")

        assertTrue(refusal, "No definition of 'other' found" in refusal)
        assertTrue(found, "Impact of method A.go (a.ts:9-11)" in found)
    }

    @Test
    fun `no definition is called constructor in a script`() {
        write("a.ts", "export class A {\n  constructor(x: number) {\n    this.x = x\n  }\n  self(): A {\n    return this\n  }\n}")
        write("b.ts", "import { A } from './a'\n\nexport const one = new A(1)")

        val refusal = runCatching { tool(IMPACT, """{"symbol": "A.constructor"}""") }.exceptionOrNull()?.message.orEmpty()

        assertTrue(refusal, "No definition of 'A.constructor' found" in refusal)
    }

    companion object {
        private const val JS = "javascript"
        private const val KOTLIN = "kotlin"
        private const val ELSEWHERE = "elsewhere"
        private const val OUTLINE = "files_outline"
        private const val IMPACT = "files_impact"
        private val LOG =
            """
            package p

            class Log {
                data class Entry(
                    val a: Int = 0,
                    val b: Int = 1,
                    val c: Int = 2,
                )

                private val all = mutableListOf<Entry>()

                init {
                    all.clear()
                }
            }
            """.trimIndent()
    }
}
