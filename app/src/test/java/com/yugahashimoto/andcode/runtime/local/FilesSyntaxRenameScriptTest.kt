package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** What a rename in a TypeScript or JavaScript file does with what its syntax tree knows, see [FilesSyntaxTypeScriptTest]. */
class FilesSyntaxRenameScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its TypeScript and JavaScript grammars", readsScriptsByTree())
    }

    @Test
    fun `a rename leaves a parameter of the name in a file that hands the function on`() {
        write(STORE, "export function load(x: number) { return x; }")
        val service =
            listOf(
                "import { load } from './lib/store';",
                "export { load };",
                "export class Service {",
                "  run(load: (x: number) => number) {",
                "    return load(1);",
                "  }",
                "}",
                "load(2);",
            )
        write(APP, service.joinToString("\n"))
        tool("files_rename_symbol", """{"symbol": "load", "file": "$STORE", "new_name": "pull", "dry_run": false}""")
        val wanted = service.mapIndexed { at, line -> if (at in listOf(0, 1, 7)) line.replace("load", "pull") else line }
        assertEquals(wanted, read(APP).trimEnd().lines())
    }

    @Test
    fun `a rename takes a value for the one of its block, its function or its prototype`() {
        write(STORE, "export class Session { save(x: number) { return x; } }", "export class Draft { save(x: number) { return x; } }")
        val sessions =
            listOf(
                "const a = (n: number) => { switch (n) { case 1: { const item = new Session(); item.save(1); } } item.save(2); };",
                "function run(item: Session): 'a' | 'b' { item.save(1); return 'a'; }",
                "const b = (n: number) => n ? (item: Session) => 1 : () => item.save(2);",
                "function c(item: Session) { return (n: number) => n ? (item: Draft) => item.save(2) : () => item.save(1); }",
                "item.save(2);",
            )
        write(APP, "import { Session, Draft } from './lib/store';", "const item = new Draft();", *sessions.toTypedArray())
        write(
            LEGACY,
            "function Page() {}",
            "Page.prototype.load = function (x) { return x; };",
            "Page.prototype.show = function () { this.load(1); };",
            "function Other() {}",
            "Other.prototype.load = function (x) { return x; };",
            "Other.prototype.show = function () { this.load(2); };",
        )
        rename("Session.save", STORE, 1, "keep")
        assertEquals(sessions.map { it.replace("save(1)", "keep(1)") }, read(APP).lines().drop(2).filter(String::isNotBlank))
        rename("Page.load", LEGACY, 2, "open")
        assertTrue(read(LEGACY), "this.open(1)" in read(LEGACY) && "this.load(2)" in read(LEGACY))
    }

    @Test
    fun `a rename leaves the method of a class that nothing says the module of`() {
        write(STORE, "export class Client { send(x: number) { return x; } }")
        write(
            APP,
            "import { Client } from 'some-http';",
            "import { Client as Own } from './lib/store';",
            "const theirs = new Client();",
            "theirs.send(1);",
            "new Own().send(2);",
        )
        val call = """{"symbol": "Client.send", "file": "$STORE", "line": 1, "new_name": "post", "leave_unsure": true, "dry_run": false}"""
        tool("files_rename_symbol", call)
        assertTrue(read(APP), "theirs.send(1);\nnew Own().post(2);" in read(APP))
    }

    @Test
    fun `a rename follows a name that an export hands on under another`() {
        val exports =
            listOf(
                "export { load as other };",
                "export { load as default };",
                "export {",
                "  load as several,",
                "};",
                "export type { Load as Shape };",
                "namespace Tools { export import take = load; }",
            )
        write(STORE, "export function load(x: number) { return x; }", "export class Load {}")
        write(BARREL, "import { load, Load } from './store';", *exports.toTypedArray())
        rename("load", STORE, 1, "fetchAll")
        rename("Load", STORE, 2, "Loaded")
        val renamed = exports.map { it.replace(Regex("\\bload\\b"), "fetchAll").replace("{ Load", "{ Loaded") }
        assertEquals(listOf("import { fetchAll, Loaded } from './store';") + renamed, read(BARREL).trim().lines())
    }

    @Test
    fun `a rename of a function leaves the method of a value that hides its module`() {
        write(STORE, "export function save(x: number) { return x; }")
        write("src/lib/session.ts", "export class Session {", "  save(x: number) { return x; }", "}")
        write(
            APP,
            "import * as store from './lib/store';",
            "import { Session } from './lib/session';",
            "export function own() { const store = new Session(); store.save(2); }",
            "store.save(1);",
        )
        rename("save", STORE, 1, "keep")
        assertTrue(read(APP), "store.save(2); }\nstore.keep(1);" in read(APP))
    }

    @Test
    fun `a rename takes the member that is given another function along`() {
        write(STORE, "export class Session { save(x: number) { return x; } }", "export class Draft { save(x: number) { return x; } }")
        write(
            APP,
            "import { Session, Draft } from './lib/store';",
            "const session = new Session();",
            "session.save = (x) => x;",
            "const draft = new Draft();",
            "draft.save = (x) => x;",
        )
        rename("Session.save", STORE, 1, "keep")
        assertTrue(read(APP), "session.keep = (x) => x;" in read(APP) && "draft.save = (x) => x;" in read(APP))
    }

    private fun rename(
        symbol: String,
        file: String,
        line: Int,
        name: String,
    ) = tool("files_rename_symbol", """{"symbol": "$symbol", "file": "$file", "line": $line, "new_name": "$name", "dry_run": false}""")

    private companion object {
        const val STORE = "src/lib/store.ts"
        const val BARREL = "src/lib/index.ts"
        const val APP = "src/app.tsx"
        const val LEGACY = "src/legacy.js"
    }
}
