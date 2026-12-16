package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * `files_find_symbol` reading a name's uses from the lines the search returns (`andcode-files-mcp.py`,
 * `_mentioning_lines` and `_may_define_line`), where it read every file that mentioned a popular name twice
 * more to tell whether one of its lines could define it.
 */
class FilesFindSymbolLinesScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `find_symbol answers the same from the lines ripgrep returns as from reading every file`() {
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
        assertEquals("[true, false, false, false, true, true, true, true]", judged)
    }

    @Test
    fun `the search hands back the lines that hold the name`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        write("web/uses.ts", "import { User } from './app'", "export const u: User = { id: 1 }")
        write("web/more.ts", "// User is a type")
        val found =
            python(
                "import json",
                "from pathlib import Path",
                "found = m._mentioning_lines(Path(r'''${project.canonicalPath}'''), 'User')",
                "print(json.dumps(sorted((key.name, value) for key, value in found.items())))",
            )
        assertEquals(
            "[[\"app.ts\", [\"export interface User { id: number }\", \"export function loadUser(id: number) {\"]], " +
                "[\"more.ts\", [\"// User is a type\"]], " +
                "[\"uses.ts\", [\"import { User } from './app'\", \"export const u: User = { id: 1 }\"]]]",
            found,
        )
    }
}
