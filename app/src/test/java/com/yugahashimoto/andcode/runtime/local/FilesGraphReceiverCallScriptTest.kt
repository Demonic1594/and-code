package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A call made through a field of the caller's own class (`this._store.dispose()`, `self.sink.render(...)`,
 * `this.store.save()`), where the file says what class the field has from the field itself: its initializer or
 * its declared type. The call graph tools (`andcode-files-graph.py`) resolve it to that class's method as
 * exact, with the fields of each class read apart from the others', and leave alone a field whose class the
 * file does not say and a same-named method of a class the field is not. Skipped where python3 is missing.
 */
class FilesGraphReceiverCallScriptTest : FilesGraphProject() {
    /** `Disposable._store` is made a `DisposableStore`: `this._store.dispose()` is that class's dispose. */
    @Test
    fun `a call through a field initialized with new is the method of the class it was made as`() {
        write(
            "web/lifecycle.ts",
            "export abstract class Disposable {",
            "    private readonly _store = new DisposableStore();",
            "    private readonly _late = makeSink();",
            "",
            "    public dispose(): void {",
            "        this._store.dispose();",
            "        this._late.flush();",
            "    }",
            "}",
            "",
            "export class DisposableStore {",
            "    public dispose(): void {",
            "    }",
            "",
            "    public add(item: unknown): unknown {",
            "        return item;",
            "    }",
            "}",
            "",
            "export class Other {",
            "    private readonly _store = new Sink();",
            "",
            "    public close(): void {",
            "        this._store.dispose();",
            "    }",
            "}",
            "",
            "export class Sink {",
            "    public flush(): void {",
            "    }",
            "}",
            "",
            "export function makeSink(): Sink {",
            "    return new Sink();",
            "}",
        )
        listOf(false, true).forEach { bare ->
            val callees = tool("files_callees", """{"symbol": "Disposable.dispose", "file": "web/lifecycle.ts"}""", bare)
            assertTrue(callees, callees.startsWith("What method Disposable.dispose (web/lifecycle.ts:5-8) calls:"))
            assertTrue(callees, callees.contains("exact    line 6: web/lifecycle.ts:12 method DisposableStore.dispose"))
            // makeSink() does not say what class _late has: the only flush stays likely, as it was.
            assertTrue(callees, callees.contains("likely   line 7: web/lifecycle.ts:29 method Sink.flush"))
            assertFalse("a field whose class the file does not say", callees.contains("exact    line 7:"))

            val impact = tool("files_impact", """{"symbol": "DisposableStore.dispose", "file": "web/lifecycle.ts", "depth": 1}""", bare)
            assertTrue(impact, impact.contains("    6 exact: Disposable.dispose — this._store.dispose();"))
            // Other._store is a Sink, which has no dispose: the same field name there is no caller.
            assertFalse("a same-named method of a class the field is not", impact.contains("Other.close"))

            val path = tool("files_call_path", """{"from": "Disposable.dispose", "to": "DisposableStore.dispose"}""", bare)
            assertTrue(path, path.startsWith("Disposable.dispose reaches DisposableStore.dispose in 1 call(s), confidence exact:"))
            assertTrue(path, path.contains("Disposable.dispose calls DisposableStore.dispose at web/lifecycle.ts:6 (exact)"))
        }
    }

    /** Two classes declare a field of the same name as different types: each call through it is its own class's. */
    @Test
    fun `a field's declared type is read for each class on its own`() {
        write(
            "web/plumbing.ts",
            "export class Faucet {",
            "    private readonly _sink: Sink = new Sink();",
            "",
            "    public start(): void {",
            "        this._sink.seal();",
            "    }",
            "}",
            "",
            "export class Tank {",
            "    private readonly _sink: Basin = new Basin();",
            "",
            "    public start(): void {",
            "        this._sink.seal();",
            "    }",
            "}",
            "",
            "export class Basin {",
            "    public seal(): void {",
            "    }",
            "}",
            "",
            "export class Sink {",
            "    public seal(): void {",
            "    }",
            "}",
            "",
            "export class Wired {",
            "    private readonly _pool: Basin;",
            "",
            "    constructor() {",
            "        this._pool = new Basin();",
            "    }",
            "",
            "    public drain(): void {",
            "        this._pool.seal();",
            "    }",
            "}",
        )
        write(
            "app/src/main/kotlin/holder/Holders.kt",
            "package holder",
            "",
            "import store.DiskStore",
            "import store.Store",
            "",
            "class Holder(private val store: DiskStore) {",
            "    fun flush() = this.store.save()",
            "}",
            "",
            "class Base(private val store: Store) {",
            "    fun go() = this.store.save()",
            "}",
        )
        listOf(false, true).forEach { bare ->
            val faucet = tool("files_callees", """{"symbol": "Faucet.start", "file": "web/plumbing.ts"}""", bare)
            assertTrue(faucet, faucet.contains("exact    line 5: web/plumbing.ts:23 method Sink.seal"))
            assertFalse("Tank's _sink is a Basin, Faucet's is a Sink", faucet.contains("Basin.seal"))
            val tank = tool("files_callees", """{"symbol": "Tank.start", "file": "web/plumbing.ts"}""", bare)
            assertTrue(tank, tank.contains("exact    line 13: web/plumbing.ts:18 method Basin.seal"))
            assertFalse(tank, tank.contains("Sink.seal"))
            val wired = tool("files_callees", """{"symbol": "Wired.drain", "file": "web/plumbing.ts"}""", bare)
            assertTrue(wired, wired.contains("exact    line 35: web/plumbing.ts:18 method Basin.seal"))

            val disk = tool("files_impact", """{"symbol": "DiskStore.save", "depth": 1}""", bare)
            assertTrue(disk, disk.contains("    7 exact: Holder.flush — fun flush() = this.store.save()"))
            // Base.store is declared as the Store interface, which DiskStore implements.
            assertTrue(disk, disk.contains("    11 likely: Base.go — fun go() = this.store.save()"))
            val viaStore = tool("files_impact", """{"symbol": "Store.save", "depth": 1}""", bare)
            assertTrue(viaStore, viaStore.contains("    11 exact: Base.go — fun go() = this.store.save()"))
            assertTrue(viaStore, viaStore.contains("    7 likely: Holder.flush — fun flush() = this.store.save()"))
        }
    }

    /** `self.sink = Report()` in one class and `self.sink = Ledger()` in another: each show calls its own. */
    @Test
    fun `a call through a field assigned to self is the method of the class it was made as`() {
        write(
            "tools/basket.py",
            "from tools.report import Report",
            "",
            "",
            "class Basket:",
            "    def __init__(self):",
            "        self.sink = Report()",
            "",
            "    def show(self):",
            "        self.sink.render([])",
            "",
            "",
            "class Tote:",
            "    def __init__(self):",
            "        self.sink = Ledger()",
            "",
            "    def show(self):",
            "        self.sink.render([])",
            "",
            "",
            "class Ledger:",
            "    def render(self, rows):",
            "        return rows",
        )
        listOf(false, true).forEach { bare ->
            val report = tool("files_impact", """{"symbol": "Report.render", "file": "tools/report.py", "depth": 1}""", bare)
            assertTrue(report, report.contains("    9 exact: Basket.show — self.sink.render([])"))
            assertFalse("Tote.sink is a Ledger", report.contains("Tote.show"))

            val ledger = tool("files_impact", """{"symbol": "Ledger.render", "file": "tools/basket.py", "depth": 1}""", bare)
            assertTrue(ledger, ledger.startsWith("Impact of method Ledger.render (tools/basket.py:21-22), callers to depth 1:"))
            assertTrue(ledger, ledger.contains("    17 exact: Tote.show — self.sink.render([])"))
            assertFalse("Basket.sink is a Report", ledger.contains("Basket.show"))

            val callees = tool("files_callees", """{"symbol": "Basket.show", "file": "tools/basket.py"}""", bare)
            assertTrue(callees, callees.contains("exact    line 9: tools/report.py:5 method Report.render"))
            assertFalse(callees, callees.contains("Ledger.render"))
        }
    }

    /** A minified bundle is one long line: the field search must not read all of it again for every match. */
    @Test
    fun `a long minified line with many fields does not slow the call graph down`() {
        write(
            "web/bundle.js",
            "class Store {",
            "  save() {}",
            "}",
            "class App {",
            "  constructor() { " + "this.s = new Store(); ".repeat(12000) + "}",
            "  run() {",
            "    this.s.save()",
            "  }",
            "}",
        )
        val started = System.nanoTime()
        val callees = tool("files_callees", """{"symbol": "App.run", "file": "web/bundle.js"}""")
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(callees, callees.startsWith("What method App.run"))
        assertTrue("took $seconds s", seconds < 20)
    }
}
