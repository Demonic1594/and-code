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
        const val REFERENCES = "files_find_references"
        val SOURCE = Regex("""src/\S+\.(?:tsx?|js)""")
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")
    }
}
