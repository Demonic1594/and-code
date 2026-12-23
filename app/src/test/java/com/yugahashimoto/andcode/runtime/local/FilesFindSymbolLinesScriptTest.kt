package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * `files_find_symbol` letting the search say which files can define a name (`andcode-files-mcp.py`,
 * `_defining_candidates`, `_rg_defining_files` and `_may_define_line`), where it read every file that mentioned
 * a popular name twice more to tell whether one of its lines could define it.
 */
class FilesFindSymbolLinesScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `find_symbol answers the same from the search as from reading every file`() {
        write(
            "web/uses.ts",
            "import { User } from './app'",
            "export const u: User = { id: 1 }",
            "export class Loader {",
            "  load(u: User) { return u }",
            "}",
        )
        write("web/more.ts", "// User is a type", "export type Wrapper = User")
        for (arguments in listOf(
            """{"name": "User"}""",
            """{"name": "User", "kind": "interface"}""",
            """{"name": "Report.render"}""",
            """{"name": "Loader.load"}""",
            """{"name": "load", "exact": false}""",
        )) {
            assertEquals(arguments, tool("files_find_symbol", arguments, withoutPrograms = true), tool("files_find_symbol", arguments))
        }
    }

    @Test
    fun `whether a line can hold a definition is judged the way a whole file was`() {
        val judged =
            python(
                "import json",
                "from pathlib import Path",
                "print(json.dumps([m._may_define_line(line, language, 'Disposable') for line, language in [",
                "    ('export class A extends Disposable {', 'typescript'),",
                "    ('\\timport { Disposable } from \\'./lifecycle.js\\';', 'typescript'),",
                "    ('  readonly none = Disposable.None;', 'typescript'),",
                "    ('  public dispose(x: Disposable): void {', 'typescript'),",
                "    ('class Sub(Disposable):', 'python'),",
                "    ('fun Disposable() {', 'kotlin'),",
                "    ('const Disposable = 1', 'javascript'),",
                "    ('type Disposable interface {}', 'go'),",
                "]]))",
            )
        // Where a tree reads scripts, what stands right before and after the name tells: what a class stands on defines nothing.
        val extended = !readsScriptsByTree()
        assertEquals("[$extended, false, false, false, true, true, true, true]", judged)
    }

    @Test
    fun `the search names the files that can define a name, with no line of text coming back`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        write("web/uses.ts", "import { User } from './app'", "export const u: User = { id: 1 }")
        // One long line holding the name thousands of times, as a bundled file does: asked for the lines,
        // the search handed that line back for every match on it.
        write("web/bundle.js", "var s = '" + "User ".repeat(6000) + "';")
        write("web/onlyUse.ts", "let x = 1", "return x as User")
        val kept =
            python(
                "import json",
                "from pathlib import Path",
                "real = m._rg",
                "m._rg = lambda: None",
                "without = m._defining_candidates(Path(r'''${project.canonicalPath}'''), 'User')",
                "m._rg = real",
                "with_ = m._defining_candidates(Path(r'''${project.canonicalPath}'''), 'User')",
                "print(json.dumps([sorted(key.name for key in without), sorted(key.name for key in with_)]))",
            )
        // app.ts defines User and the other two have a defining word before it on a line, which is not all that is asked
        // where a tree reads scripts; onlyUse.ts only uses it.
        val files = if (readsScriptsByTree()) "[\"app.ts\"]" else "[\"app.ts\", \"bundle.js\", \"uses.ts\"]"
        assertEquals("[$files, $files]", kept)
    }

    @Test
    fun `a name with a dollar sign is found with the search as without it`() {
        write("web/c.js", "function \$foo() {}", "export class \$Bar {}")
        write("web/d.js", "x = \$foo() + new \$Bar()")
        for (name in listOf("\$foo", "\$Bar")) {
            val arguments = """{"name": "$name"}"""
            val found = tool("files_find_symbol", arguments)
            assertTrue(found, found.contains("1 definition(s) of '$name'"))
            assertEquals(arguments, tool("files_find_symbol", arguments, withoutPrograms = true), found)
        }
    }

    @Test
    fun `a folder that cannot be read is left out of the files outside git`() {
        write("ok/a.py", "x = 1")
        write("locked/b.py", "y = 2")
        val listed =
            python(
                "import json, os",
                "from pathlib import Path",
                "real = os.scandir",
                "def scandir(path):",
                "    if str(path).endswith('locked'):",
                "        raise PermissionError(13, 'Permission denied', str(path))",
                "    return real(path)",
                "m.os.scandir = scandir",
                "m._git_root = lambda path: None",
                "print(json.dumps([p.name for p in m.list_files(Path(r'''${project.canonicalPath}'''))]))",
            )
        assertTrue(listed, listed.contains("\"a.py\""))
        assertFalse(listed, listed.contains("\"b.py\""))
    }

    @Test
    fun `top-level values are definitions and locals are not, and a field is one where a tree reads it`() {
        write(
            "web/dep.ts",
            "export let globalVersion = 0",
            "const MAX = 3",
            "export class Dep {",
            "  version = 0",
            "}",
            "function f() {",
            "  const local = 1",
            "}",
        )
        write("tools/conf.py", "LIMIT: int = 4", "if LIMIT == 4:", "    pass", "def g():", "    inner = 1")
        val found =
            listOf("globalVersion", "MAX", "LIMIT", "local", "inner", "version").map { name ->
                tool("files_find_symbol", "{\"name\": \"$name\"}").lineSequence().first()
            }
        assertEquals(
            listOf(
                "1 definition(s) of 'globalVersion'",
                "1 definition(s) of 'MAX'",
                "1 definition(s) of 'LIMIT'",
            ),
            found.take(3),
        )
        assertTrue(found.toString(), found.subList(3, 5).all { it.startsWith("No definition of") })
        assertEquals(readsScriptsByTree(), found.last() == "1 definition(s) of 'version'")
    }
}
