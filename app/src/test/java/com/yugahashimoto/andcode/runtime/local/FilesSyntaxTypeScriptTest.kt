package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * TypeScript, TSX and JavaScript read from their syntax trees (`andcode-files-syntax-js.py`), and what a name reaches in the
 * other files (`andcode-files-js.py`): through imports, exports and the types that a file writes. Skipped where the host's
 * python3 lacks tree-sitter or their grammars.
 */
class FilesSyntaxTypeScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its TypeScript and JavaScript grammars", readsScriptsByTree())
    }

    private fun writeStore() {
        write(
            STORE,
            "export interface Sink<T> {",
            "  put(item: T): void;",
            "  done: (count: number) => void;",
            "}",
            "export class Store<T> implements Sink<T> {",
            "  #kept: T[] = [];",
            "  private log = new Log();",
            "  constructor(readonly first: Sink<T>) {}",
            "  put(item: T): void { this.first.put(item); this.log.write(); }",
            "  done = (count: number) => { this.put(this.#kept[count]); };",
            "  static open<",
            "    A,",
            "    B",
            "  >(first: Sink<A>): Store<A> {",
            "    return new Store(first);",
            "  }",
            "}",
            "export class Log { write() {} }",
            "export function load(name: string): Store<string>;",
            "export function load(name: number): Store<number>;",
            "export function load(name: unknown): Store<any> {",
            "  const put = () => name;",
            "  put();",
            "  return Store.open(sinks.none);",
            "}",
            "export const sinks = { none: { put() {}, done() {} }, make: () => load('a') };",
            "export default function start() { return load(1); }",
        )
        write(BARREL, "export * from './store';")
    }

    @Test
    fun `an outline lists members, functions held in values, and each signature to where it ends`() {
        writeStore()
        assertEquals(
            listOf(
                "interface Sink  [1-4]",
                "  method put  [2-2]",
                "  method done  [3-3]",
                "class Store  [5-17]",
                "  property kept  [6-6]",
                "  property log  [7-7]",
                "  property first  [8-8]",
                "  method put  [9-9]",
                "  method done  [10-10]",
                "  method open  [11-16]",
                "class Log  [18-18]",
                "  method write  [18-18]",
                "function load  [19-19]",
                "function load  [20-20]",
                "function load  [21-25]",
                "  function put  [22-22]",
                "variable sinks  [26-26]",
                "    method put  [26-26]",
                "    method done  [26-26]",
                "  method make  [26-26]",
                "function start  [27-27]",
            ),
            outline(STORE),
        )
        assertFalse("without a tree no field is listed", outline(STORE, WITHOUT_TREES).joinToString("\n").contains("kept"))
        assertEquals(listOf("$STORE:7: property log in Store"), found("log"))
        assertEquals(listOf("$STORE:18: method write in Log"), found("write"))
    }

    @Test
    fun `a use is of the member that its receiver's written type declares, through modules, calls and elements`() {
        writeStore()
        write(LEGACY, "exports.load = function (name) { return name; };")
        write(
            APP,
            "import { load } from './lib/store';",
            "import { Store, Sink } from './lib';",
            "import * as lib from './lib';",
            "import legacy = require('./legacy');",
            "export const Row = ({ store }: { store: Store<string> }) =>",
            "  <b onClick={() => store.put('x')}>",
            "    {lib.load('b').put('c')}",
            "  </b>;",
            "export function App() {",
            "  const mine: Sink<string> = {",
            "    put(item) {},",
            "    done: () => {},",
            "  };",
            "  mine.put('d');",
            "  legacy.load('no');",
            "  const put = (load: () => void) => load();",
            "  return <Row store={load('a')} />;",
            "}",
            "class Sub extends lib.Store<string> {",
            "  put(item: string) {",
            "    super.put(item);",
            "  }",
            "}",
        )
        val puts = uses("Store.put", STORE, 9)
        assertEquals(
            listOf(
                "6: calls Store.put in Row",
                "7: calls Store.put in Row",
                "14: calls Sink.put in App (likely Store.put)",
                "21: calls Store.put in Sub.put",
            ),
            puts[APP]?.filterNot { DEFINITION in it },
        )
        assertEquals(listOf("10: calls Store.put in Store.done"), puts[STORE]?.filterNot { DEFINITION in it })
        // The other module's function of the name, and a parameter, are none; an element makes a call of its component.
        assertEquals(listOf("1: imports load", "7: calls load in Row", "17: calls load in App"), uses("load", STORE, 21)[APP])
        assertEquals(listOf("15: calls load in App"), uses("load", LEGACY, 1)[APP])
        assertEquals(listOf("17: calls Row in App"), uses("Row", APP, 5)[APP]?.filterNot { DEFINITION in it })
        val path = tool("files_call_path", """{"from": "App", "to": "Log.write", "min_confidence": "exact"}""")
        assertEquals("App calls Row at $APP:17 (exact)", path.lines()[1].trim().substringBefore(" —"))
    }

    @Test
    fun `what another file calls by its own name is found, in what calls it and in what it calls`() {
        writeStore()
        write(
            APP,
            "import begin, { load as get, type Sink as Drain } from './lib/store';",
            "export function run(drain: Drain<number>) {",
            "  begin();",
            "  return get('z');",
            "}",
            "export const other = (get: () => void) => get();",
        )
        assertEquals(listOf("3: calls start in run"), uses("start", STORE, 27)[APP])
        assertEquals(listOf("1: imports load", "4: calls load in run"), uses("load", STORE, 21)[APP])
        assertEquals(listOf("2: uses Sink in run"), uses("Sink", STORE, 1)[APP]?.drop(1))
        val callees = tool("files_callees", """{"symbol": "run"}""")
        assertTrue(callees, callees.contains("$STORE:27 function start") && callees.contains("$STORE:19 function load"))
        val impact = tool("files_impact", """{"symbol": "start", "depth": 1}""")
        assertTrue(impact, impact.contains("3 exact: run — begin();"))
    }

    @Test
    fun `a type and a value of one name are two, and what an interface asks for is no rival of the one that does it`() {
        write(
            STORE,
            "export interface Fault { text: string }",
            "export const Fault = (text: string): Fault => ({ text });",
            "interface Asks { flush(): void }",
            "class Disk implements Asks { flush() {} }",
        )
        write(APP, "import { Fault } from './lib/store';", "let last: Fault;", "last = Fault('a');")
        val impact = tool("files_impact", """{"symbol": "flush"}""")
        assertTrue(impact, impact.startsWith("Impact of method Disk.flush"))
        val uses = uses("Fault", STORE, 1)[APP].orEmpty()
        assertEquals(listOf("1: imports Fault", "2: uses Fault"), uses.take(2))
    }

    @Test
    fun `a script's prototypes, exports and the types in its comments are read`() {
        write(
            LEGACY,
            "function Box(name) { this.name = name; }",
            "Box.prototype.open = function () { return this.shut(); };",
            "Box.prototype.shut = function () {};",
            "exports.load = function (name) { return new Box(name).open(); };",
            "/** @param {Box} box */",
            "exports.close = (box) => box.shut();",
            "/** @type {Record<string, any>} */",
            "const other = {};",
            "other.shut();",
        )
        assertEquals(
            listOf(
                "function Box  [1-1]",
                "  method open  [2-2]",
                "  method shut  [3-3]",
                "function load  [4-4]",
                "function close  [6-6]",
            ),
            outline(LEGACY).filterNot { "other" in it },
        )
        assertEquals(
            listOf("2: calls Box.shut in Box.open", "6: calls Box.shut in close", "9: may call Box.shut"),
            uses("Box.shut", LEGACY, 3)[LEGACY]?.filterNot { DEFINITION in it }?.map { it.replace("likely calls", "may call") },
        )
        assertEquals(listOf("4: calls Box.open in load"), uses("Box.open", LEGACY, 2)[LEGACY]?.filterNot { DEFINITION in it })
    }

    @Test
    fun `implementations come from the tree, over several lines and by another name`() {
        writeStore()
        write(
            APP,
            "import { Store as Kept, type Sink as Drain } from './lib';",
            "class Wide<",
            "  A,",
            "> extends Kept<A>",
            "  implements Drain<A> {}",
            "const plain = { put() {}, done() {} } satisfies Drain<string>;",
        )
        val said = tool("files_find_implementations", """{"symbol": "Sink"}""").lines()
        assertTrue(said.joinToString("\n"), "    2 exact: class Wide" in said)
        assertTrue(said.joinToString("\n"), said.any { it.startsWith("    6 exact: object literal plain — const plain") })
        assertTrue(said.joinToString("\n"), "    5 exact: class Store" in said)
    }

    @Test
    fun `newer forms that the grammar does not know leave the file readable`() {
        write(
            STORE,
            "export interface Box<in out T> {",
            "  (kept: string): Box<T>",
            "  <A extends T>(kept: A): Box<A>",
            "  open(): void",
            "}",
            "export function use(box: Box<string>) { box.open(); }",
        )
        assertEquals(listOf("6: calls Box.open in use"), uses("Box.open", STORE, 4)[STORE]?.filterNot { DEFINITION in it })
        assertEquals("[]", python("print(m.SYNTAX.unpacked(m.SYNTAX.details('typescript', open('$STORE').read()))['err'])"))
    }

    @Test
    fun `a broken line leaves what the line patterns find, and a file without a tree says so`() {
        writeStore()
        write(
            APP,
            "import { load } from './lib';",
            "export function first() { return load('a'); }",
            "const = = (((;",
            "export function second() { return load('b'); }",
        )
        val lines = uses("load", STORE, 21)[APP].orEmpty().joinToString("\n")
        assertTrue(lines, "2: calls load" in lines && "4: calls load" in lines)
        val said = tool(REFERENCES, """{"name": "load", "file": "$STORE", "line": 21}""")
        assertTrue(said, "TypeScript files were read from their syntax trees" in said)
        val without = tool(REFERENCES, """{"name": "load", "file": "$STORE", "line": 21}""", WITHOUT_TREES)
        assertTrue(without, "these are name matches" in without)
    }

    @Test
    fun `a line stays listed where the time to follow its names is spent`() {
        writeStore()
        write(APP, "import {", "  load,", "} from './lib';", "export const all = ['a'].map(load);", "load('b');", "// load")
        val asked =
            listOf(
                "graph = m.MODULES['andcode_files_graph']",
                "graph.CHAIN_BUDGET_S = 0",
                "call = {'name': '$REFERENCES', 'arguments': {'name': 'load', 'file': '$STORE', 'line': 21}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': call})['result']['content'][0]['text'])",
            )
        val lines = python(asked).lines().dropWhile { it != APP }.drop(1).takeWhile { it.startsWith("  ") }
        assertEquals(listOf("2", "4", "5"), lines.map { it.trim().substringBefore(":") })
    }

    @Test
    fun `a rename follows a value that is passed on, and an entry of an object that is said to be of the type`() {
        writeStore()
        write(
            APP,
            "import { load, type Sink } from './lib';",
            "export const all = ['a'].map(load);",
            "export const mine: Sink<string> = {",
            "  put: (item) => {},",
            "  done: () => {},",
            "};",
            "export const other = { put: 1 };",
        )
        tool("files_rename_symbol", """{"symbol": "load", "file": "$STORE", "line": 21, "new_name": "fetchAll", "dry_run": false}""")
        assertTrue(read(APP), read(APP).startsWith("import { fetchAll, type Sink } from './lib';\nexport const all = ['a'].map(fetchAll);"))
        val preview = tool("files_rename_symbol", """{"symbol": "Sink.put", "new_name": "add"}""")
        assertTrue(preview, "+  add: (item) => {}," in preview)
        assertFalse(preview, "+export const other" in preview)
    }

    @Test
    fun `a value that begins as nothing, or is replaced, is also what it is given later`() {
        write(STORE, "export class Client { connect() {} }", "export class Fake { connect() {} }")
        write(
            LEGACY,
            "import { Client, Fake } from './lib/store';",
            "let shared = null;",
            "export function get() { shared = new Client(); shared.connect(); }",
            "export class Field {",
            "  client = null;",
            "  constructor() { this.other = undefined; }",
            "  start() { this.client = new Client(); this.other = new Client(); }",
            "  again() {",
            "    this.client.connect();",
            "    this.other.connect();",
            "  }",
            "}",
            "let either = new Fake();",
            "if (process.env.REAL) either = new Client();",
            "either.connect();",
            "const fake = new Fake();",
            "fake.connect();",
        )
        assertEquals(
            listOf(
                "3: calls Client.connect in get",
                "9: calls Client.connect in Field.again",
                "10: calls Client.connect in Field.again",
                "15: calls Client.connect",
            ),
            uses("Client.connect", STORE, 1)[LEGACY],
        )
    }

    @Test
    fun `what a script or a declaration gives to every file is found where nothing there declares it`() {
        write(
            STORE,
            "export {};",
            "declare global {",
            "  interface Window { launch(): void }",
            "  function everywhere(): void;",
            "}",
            "declare module './plug' { interface Plug { extra(): void } }",
        )
        write("src/lib/plug.ts", "export interface Plug { base(): void }", "export function use(p: Plug) { p.extra(); }")
        write("src/types.d.ts", "interface Conn { connectAll(): void }")
        write("src/old.js", "window.track = function (x) { return x; };")
        write(
            APP,
            "import { Plug } from './lib/plug';",
            "export function a() { window.launch(); }",
            "export function b() { everywhere(); }",
            "export function c(conn: Conn) { conn.connectAll(); }",
            "export function d(everywhere: () => void) { everywhere(); }",
            "export function e() { track(1); }",
        )
        assertEquals(listOf("2: may call Window.launch in a"), uses("Window.launch", STORE, 3)[APP])
        assertEquals(listOf("3: likely calls everywhere in b"), uses("everywhere", STORE, 4)[APP])
        assertEquals(listOf("2: calls Plug.extra in use"), uses("Plug.extra", STORE, 6)["src/lib/plug.ts"])
        assertEquals(listOf("4: calls Conn.connectAll in c"), uses("Conn.connectAll", "src/types.d.ts", 1)[APP])
        assertEquals(listOf("6: likely calls window.track in e"), uses("track", "src/old.js", 1)[APP])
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
    fun `modules that hand each other on, and a broken file full of comments, are answered in time`() {
        val modules = 0 until 10
        modules.forEach { at -> write("src/m$at.ts", (modules - at).joinToString("\n") { "export * from './m$it';" }) }
        write("src/m10.ts", "export * from './lib/store';", "export * from './m0';")
        write("src/m9.ts", "export * from './m10';", "export * from './m0';")
        write(STORE, "export function load() {}")
        write(APP, "import { load } from './m0';", "load();")
        val comments = "/* one */ /* two */\n".repeat(200)
        write(LEGACY, "function a() {}", comments, "const = = (((;", "function b() { a(); }")
        val asked =
            listOf(
                "import time",
                "began = time.monotonic()",
                "said = []",
                "for name, given in (('$REFERENCES', {'name': 'load'}), ('files_outline', {'path': '$LEGACY'})):",
                "    call = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': {'name': name, 'arguments': given}}",
                "    said.append(m.handle(call)['result']['content'][0]['text'])",
                "print('calls load' in said[0], 'function b' in said[1], time.monotonic() - began < 10)",
            )
        assertEquals("True True True", python(asked))
    }

    @Test
    fun `a call that one of several signatures answers is likely, and one on either of two types is sure`() {
        write(
            STORE,
            "class One { visit() {} }",
            "class Two { visit() {} }",
            "declare function pick(kind: 'a'): One;",
            "declare function pick(kind: 'b'): Two;",
            "pick('b').visit();",
            "function any(it: One | Two) { it.visit(); }",
        )
        val listed = uses("One.visit", STORE, 1)[STORE]?.filterNot { DEFINITION in it }
        assertEquals(listOf("5: likely calls One.visit", "6: calls One.visit in any"), listed)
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
    fun `a rename asks about a member of what only a type check knows`() {
        write(STORE, "export class Session { save(x: number) { return x; } }", "export class Draft { save(x: number) { return x; } }")
        val open =
            listOf(
                "all.get('a')!.save(1);",
                "lib.find('b').save(1);",
                "Object.assign(session, { a: 1 }).save(1);",
                "drafts[1].save(1);",
                "for (const each of drafts) each.save(1);",
                "Array.from([session]).find((x) => true)!.save(1);",
                "[...drafts, new Draft()][0].save(1);",
                "[new Draft()].concat(drafts)[1].save(1);",
            )
        write(
            APP,
            "import { Session, Draft } from './lib/store';",
            "import { lib } from 'lib';",
            "declare const all: Map<string, Session>;",
            "const session = new Session();",
            "const drafts = [new Draft()];",
            "drafts.push(session);",
            *open.toTypedArray(),
        )
        val reply = tool("files_rename_symbol", """{"symbol": "Session.save", "file": "$STORE", "line": 1, "new_name": "keep"}""")
        val asked = reply.lines().filter { it.startsWith("  $APP:") }.map { it.substringAfter(": ").substringBefore("  — ") }
        assertEquals(reply, open, asked)
        val listed = uses("Session.save", STORE, 1)[APP].orEmpty().map { it.substringBefore(":").toInt() }
        assertEquals((FIRST_OPEN until FIRST_OPEN + open.size).toList(), listed)
    }

    @Test
    fun `what a script gives something else later is of no one class`() {
        val classes = listOf("class Session { save(x) { return x; } }", "class Draft { save(x) { return x; } }")
        val changes =
            listOf(
                "const held = { it: new Session() }; held.it = new Draft(); held.it.save(1);",
                "const api = { get() { return new Session(); } }; api.get = () => new Draft(); api.get().save(1);",
                "let one = new Session(); function given() { return one; } ({ one } = { one: new Draft() }); given().save(1);",
                "let each = new Session(); function last() { return each; } for (each of [new Draft()]) last().save(1);",
            )
        write(LEGACY, *classes.toTypedArray(), *changes.toTypedArray(), "const kept = { it: new Session() }; kept.it.save(1);")
        val listed = uses("Session.save", LEGACY, 1)[LEGACY].orEmpty().filterNot { DEFINITION in it }
        assertEquals(listOf("3: may", "4: may", "5: may", "6: may"), listed.dropLast(1).map { it.substringBefore(" call") })
        val reply = tool("files_rename_symbol", """{"symbol": "Session.save", "file": "$LEGACY", "line": 1, "new_name": "keep"}""")
        assertTrue(reply, (FIRST_CHANGE until FIRST_CHANGE + changes.size).all { "  $LEGACY:$it: " in reply })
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
    fun `a value of which only a part is known is of no one class`() {
        write(
            LEGACY,
            "class Session { save(x) { return x; } }",
            "class Draft { save(x) { return x; } }",
            "function either(given) { const one = given || new Draft(); one.save(1); }",
            "function spread(given) { const held = { it: new Draft(), ...given }; held.it.save(1); }",
            "const some = { it: new Draft() }; Object.assign(some, { it: new Session() }); some.it.save(1);",
            "const base = { it: new Session() }; const over = { it: new Draft(), ...base }; over.it.save(1);",
        )
        val expected = listOf("3: may", "4: may", "5: may", "6: calls")
        val listed = uses("Session.save", LEGACY, 1)[LEGACY].orEmpty().filterNot { DEFINITION in it }
        assertEquals(expected, listed.map { it.split(" ").take(2).joinToString(" ") })
        val drafts = uses("Draft.save", LEGACY, 2)[LEGACY].orEmpty().filterNot { DEFINITION in it }
        assertEquals(expected.dropLast(1), drafts.map { it.split(" ").take(2).joinToString(" ") })
    }

    @Test
    fun `what a type has under any name, and what is put on the page's object, is followed`() {
        write(STORE, "export class Session { save(x: number) { return x; } }", "export class Draft { save(x: number) { return x; } }")
        write(
            APP,
            "import { Session, Draft } from './lib/store';",
            "declare global { interface Window { session: Session } }",
            "export function all(by: { [name: string]: Session }) { by['a'].save(1); }",
            "window.session.save(2);",
        )
        assertEquals(listOf("3: calls Session.save in all", "4: calls Session.save"), uses("Session.save", STORE, 1)[APP])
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

    /** The outline of [path], without its first line and without the text of each line. */
    private fun outline(
        path: String,
        environment: Map<String, String> = emptyMap(),
    ): List<String> = tool("files_outline", """{"path": "$path"}""", environment).lines().drop(1).map { it.substringBefore("]") + "]" }

    private fun found(name: String): List<String> =
        tool("files_find_symbol", """{"name": "$name"}""").lines().drop(1).map { it.substringBefore("  ") }

    /** What files_find_references says of each line that uses [name], defined in [file] on [line], by the file it is in. */
    private fun uses(
        name: String,
        file: String,
        line: Int,
    ): Map<String, List<String>> {
        val rows = linkedMapOf<String, MutableList<String>>()
        var path = ""
        for (row in tool(REFERENCES, """{"name": "$name", "file": "$file", "line": $line}""").lines()) {
            if (SOURCE.matches(row)) {
                path = row
            } else if (row.startsWith("  ")) {
                rows.getOrPut(path) { mutableListOf() } += row.trim().replace(Regex(": .* — "), ": ")
            }
        }
        return rows
    }

    private companion object {
        const val STORE = "src/lib/store.ts"
        const val BARREL = "src/lib/index.ts"
        const val APP = "src/app.tsx"
        const val LEGACY = "src/legacy.js"
        const val DEFINITION = "[definition"
        const val FIRST_OPEN = 7
        const val FIRST_CHANGE = 3
        const val REFERENCES = "files_find_references"
        val SOURCE = Regex("""src/\S+\.(?:tsx?|js)""")
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")
    }
}
