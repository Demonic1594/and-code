package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What a rename in a TypeScript or JavaScript file does with what its syntax tree knows, see [FilesSyntaxTypeScriptTest]. */
class FilesSyntaxRenameScriptTest : FilesSyntaxScriptProject() {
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
    fun `a rename whose time for the trees is spent goes by the text`() {
        write(STORE, "export function save(x: number) { return x; }")
        write(BARREL, "import { save } from './store';", "export { save as other };", "save(1);")
        python(
            "graph = m.MODULES['andcode_files_graph']",
            "graph.CHAIN_BUDGET_S = 0",
            "given = {'symbol': 'save', 'file': '$STORE', 'line': 1, 'new_name': 'keep', 'dry_run': False}",
            "call = {'name': 'files_rename_symbol', 'arguments': given}",
            "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})['result']['content'][0]['text'])",
        )
        assertEquals("import { keep } from './store';\nexport { keep as other };\nkeep(1);", read(BARREL).trim())
    }

    @Test
    fun `a rename asks about the entry of an object that a function gives as the type`() {
        write(STORE, "export interface Repo {", "  save(x: number): number;", "}")
        for (entry in listOf("save(x) { return x; },", "save: (x) => x,", "...given, save(x) { return given.save(x); },")) {
            write(
                APP,
                "import { Repo } from './lib/store';",
                "export function made(given: Repo): Repo {",
                "  return {",
                "    $entry",
                "  };",
                "}",
            )
            val reply = tool("files_rename_symbol", """{"symbol": "Repo.save", "file": "$STORE", "line": 2, "new_name": "keep"}""")
            assertTrue(reply, "  $APP:4" in reply)
        }
    }

    @Test
    fun `a rename asks about what is put on a value of a declared type`() {
        write("src/lib/options.d.ts", "export interface Options {", "  event(x: number): number;", "}")
        write("src/lib/made.js", "/** @type {import('./options').Options} */", "const options = {};", "export default options;")
        write(
            LEGACY,
            "import options from './lib/made';",
            "const old = options.event;",
            "options.event = (e) => old(e);",
        )
        val given = """{"symbol": "Options.event", "file": "src/lib/options.d.ts", "line": 2, "new_name": "keep"}"""
        val reply = tool("files_rename_symbol", given)
        assertTrue(reply, "  $LEGACY:2: " in reply && "  $LEGACY:3: " in reply)
    }

    @Test
    fun `a rename whose time for the trees is spent takes the uses of a constant inside of a function along`() {
        val text =
            listOf(
                "export const api = (() => {",
                "  const save = (x: number) => {",
                "    return x;",
                "  };",
                "  save(2);",
                "  return save;",
                "})();",
            )
        write(STORE, *text.toTypedArray())
        python(
            "m.MODULES['andcode_files_graph'].CHAIN_BUDGET_S = 0",
            "given = {'symbol': 'save', 'file': '$STORE', 'line': 2, 'new_name': 'keep', 'dry_run': False}",
            "m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': {'name': 'files_rename_symbol', 'arguments': given}})",
        )
        assertEquals(text.map { it.replace("save", "keep") }, read(STORE).trim().lines())
    }

    @Test
    fun `a rename goes the same way after another call on the same server`() {
        write(STORE, "export interface Repo {", "  save(x: number): number;", "}")
        write(
            APP,
            "import { Repo } from './lib/store';",
            "export function made(): Repo {",
            "  return {",
            "    save(x) { return x; },",
            "  };",
            "}",
        )
        val reply =
            python(
                "import time",
                "def ask(tool, **given):",
                "    call = {'name': tool, 'arguments': given}",
                "    said = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})",
                "    return said['result']['content'][0]['text']",
                "ask('files_find_references', name='save', file='$STORE', line=2)",
                "time.sleep(m.MODULES['andcode_files_graph'].CHAIN_BUDGET_S + 0.05)",
                "print(ask('files_rename_symbol', symbol='save', file='$STORE', line=2, new_name='keep'))",
            )
        assertTrue(reply, "  $APP:4: " in reply)
    }

    @Test
    fun `a rename takes the uses of what a namespace has along`() {
        for (declared in listOf("type save<T> = T[];", "interface save<T> { it: T }", "class save<T> { it?: T }")) {
            val text = listOf("export namespace Tools {", "  $declared", "  export type Kept = save<number>;", "}")
            write(STORE, *text.toTypedArray())
            rename("save", STORE, 2, "Box")
            assertEquals(text.map { it.replace("save", "Box") }, read(STORE).trim().lines())
        }
    }

    @Test
    fun `a rename knows a local by its blocks without time for the trees`() {
        val text =
            listOf(
                "export interface Made { it: number }",
                "function other(save: number) { return save; }",
                "export function Made() {",
                "  class save {}",
                "  return new save();",
                "}",
                "export function last(save: number) { return save; }",
            )
        write(STORE, *text.toTypedArray())
        python(
            "m.MODULES['andcode_files_graph'].CHAIN_BUDGET_S = 0",
            "given = {'symbol': 'save', 'file': '$STORE', 'line': 4, 'new_name': 'Kept', 'dry_run': False}",
            "m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': {'name': 'files_rename_symbol', 'arguments': given}})",
        )
        assertEquals(text.mapIndexed { at, line -> if (at in 3..4) line.replace("save", "Kept") else line }, read(STORE).trim().lines())
    }

    @Test
    fun `a rename follows what a namespace has by the name of that`() {
        write(STORE, "export namespace Tools {", "  export type Box<T> = T[];", "}")
        write(APP, "import { Tools } from './lib/store';", "export type Kept = Tools.Box<number>;")
        rename("Box", STORE, 2, "Case")
        assertTrue(read(APP), "Tools.Case<number>" in read(APP))
    }

    @Test
    fun `a rename takes a value for the one of its block, its function or its prototype`() {
        write(STORE, "export class Session { save(x: number) { return x; } }", "export class Draft { save(x: number) { return x; } }")
        val sessions =
            listOf(
                "const a = (n: number) => { switch (n) { case 1: { const item = new Session(); item.save(1); } } item.save(2); };",
                "function run(item: Session): 'a' | 'b' { item.save(1); return 'a'; }",
                "const b = (n: number) => n ? (item: Session) => 1 : () => item.save(2);",
                "item.save(2);",
            )
        write(APP, "import { Session, Draft } from './lib/store';", "const item = new Draft();", *sessions.toTypedArray())
        val around = "export function c(item: Session) { return (n: number) => n ? (item: Draft) => item.save(2) : () => item.save(1); }"
        write("src/around.ts", "import { Session, Draft } from './lib/store';", around)
        write(
            LEGACY,
            "function Page() {}",
            "Page.prototype.load = function (x) { return x; };",
            "Page.prototype.show = function () { this.load(1); };",
            "function Other() {}",
            "Other.prototype.load = function (x) { return x; };",
            "Other.prototype.show = function () { this.load(2); };",
        )
        val asked = tool("files_rename_symbol", """{"symbol": "Session.save", "file": "$STORE", "line": 1, "new_name": "keep"}""")
        assertEquals(asked, listOf("  src/around.ts:2: $around"), asked.lines().filter { "  — " in it }.map { it.substringBefore("  — ") })
        File(project, "src/around.ts").delete()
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
    fun `a rename of a function asks about the method of a value that hides its module`() {
        write(STORE, "export function save(x: number) { return x; }")
        write("src/lib/session.ts", "export class Session {", "  save(x: number) { return x; }", "}")
        write(
            APP,
            "import * as store from './lib/store';",
            "import { Session } from './lib/session';",
            "export function own() { const store = new Session(); store.save(2); }",
            "store.save(1);",
        )
        val reply = tool("files_rename_symbol", """{"symbol": "save", "file": "$STORE", "line": 1, "new_name": "keep"}""")
        assertTrue(reply, "  $APP:3: " in reply)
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

    private companion object {
        const val STORE = "src/lib/store.ts"
        const val BARREL = "src/lib/index.ts"
        const val APP = "src/app.tsx"
        const val LEGACY = "src/legacy.js"
    }
}
