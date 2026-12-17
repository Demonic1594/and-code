package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Go to definition through an import (`andcode-files-mcp.py`, `_imported_definition`): a language server
 * stops at the line that imports a name, where the name is bound; the tool then reads the relative module
 * for the declaration it exports.
 */
class FilesDefinitionImportScriptTest : FilesScriptProject() {
    @Before
    fun addModules() {
        write(
            "src/vs/base/common/lifecycle.ts",
            "export interface IDisposable {",
            "\tdispose(): void;",
            "}",
            "",
            "export abstract class Disposable implements IDisposable {",
            "\tpublic dispose(): void { }",
            "}",
        )
        write(
            "src/vs/editor/standalone/monarch/monarchLexer.ts",
            "import { something } from './x';",
            "",
            "import { Disposable, IDisposable } from '../../../base/common/lifecycle.js';",
            "",
            "export class MonarchTokenizer extends Disposable {",
            "}",
        )
        write(
            "src/vs/editor/multi.ts",
            "import {",
            "\tIDisposable,",
            "\tDisposable as Disc,",
            "} from '../base/common/lifecycle.js';",
            "export const f = (x: Disc) => x",
        )
        write("src/web/widget.ts", "import Build from './lifecycle-index';", "export const make = () => new Build()")
        write("src/web/lifecycle-index.ts", "export default class Build {", "\trun() { }", "}")
        write("src/pkg/__init__.py", "")
        write("src/pkg/a.py", "import json", "", "", "def render(x):", "    return json.dumps(x)")
        write("src/pkg/c.py", "from .a import render as draw", "", "", "def main():", "    return draw(1)")
        write("src/ns.ts", "import * as life from './vs/base/common/lifecycle'", "import fs from 'fs'")
        write("src/web/util.helpers.ts", "export function helpers(): number {", "    return 1", "}")
        // The file a dotted specifier must not be taken for: ./util.helpers is not util with a suffix to swap.
        write("src/web/util.ts", "export function helpers(): number {", "    return 2", "}")
        write("src/web/dotted.ts", "import { helpers } from './util.helpers';", "export const h = helpers")
        // A re-export of a local name names no module; the import below it is another statement.
        write("src/web/reexport.ts", "export { Build };", "", "import { x } from './lifecycle-index';")
    }

    @Test
    fun `a definition that is an import is followed to the declaration`() {
        assertEquals(
            "[\"src/vs/base/common/lifecycle.ts:5\", \"src/vs/base/common/lifecycle.ts:1\", \"src/vs/base/common/lifecycle.ts:5\", " +
                "\"src/vs/base/common/lifecycle.ts:1\", \"src/web/lifecycle-index.ts:1\", \"src/pkg/a.py:4\"]",
            answers(
                """[('src/vs/editor/standalone/monarch/monarchLexer.ts', 3, 'Disposable'),
                    ('src/vs/editor/standalone/monarch/monarchLexer.ts', 3, 'IDisposable'),
                    ('src/vs/editor/multi.ts', 3, 'Disc'), ('src/vs/editor/multi.ts', 2, 'IDisposable'),
                    ('src/web/widget.ts', 1, 'Build'), ('src/pkg/c.py', 1, 'draw')]""",
            ),
        )
    }

    @Test
    fun `nothing is followed for a namespace import, a package, a missing module or a line that is no import`() {
        assertEquals(
            "[null, null, null, null, null, null]",
            answers(
                """[('src/ns.ts', 1, 'life'), ('src/ns.ts', 2, 'fs'),
                    ('src/vs/editor/standalone/monarch/monarchLexer.ts', 1, 'something'),
                    ('src/vs/base/common/lifecycle.ts', 5, 'Disposable'),
                    ('src/vs/editor/multi.ts', 5, 'Disc'), ('src/pkg/c.py', 5, 'draw')]""",
            ),
        )
    }

    @Test
    fun `a dotted module name is kept whole, and a statement that names no module takes none from a later line`() {
        assertEquals(
            "[\"src/web/util.helpers.ts:1\", null]",
            answers("""[('src/web/dotted.ts', 1, 'helpers'), ('src/web/reexport.ts', 1, 'Build')]"""),
        )
    }

    @Test
    fun `an inline type import and a top-level value are followed to their declarations`() {
        write("src/web/dep.ts", "export let globalVersion = 0", "", "export class Link {", "}")
        write("src/web/effect.ts", "import { type Link, globalVersion } from './dep'", "let l: Link = null!", "globalVersion++")
        // The two causes the cold go-to-definition stopped at the import for: `type` before the name, and a
        // declaration the symbol index had no entry for.
        assertEquals(
            "[\"src/web/dep.ts:3\", \"src/web/dep.ts:1\"]",
            answers("""[('src/web/effect.ts', 1, 'Link'), ('src/web/effect.ts', 1, 'globalVersion')]"""),
        )
    }

    /** [cases], a Python list of (file, line, name), asked of `_imported_definition` with the project as it is. */
    private fun answers(cases: String): String =
        python(
            "import json",
            "from pathlib import Path",
            "show = lambda found: None if found is None else '%s:%d' % (m._show(found[0]), found[1])",
            "print(json.dumps([show(m._imported_definition(Path(path), line, name, Path('.'))) for path, line, name in $cases]))",
        )
}
