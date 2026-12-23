package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A Kotlin file's uses read from its syntax tree (`andcode-files-syntax.py`, `details`): what the reading holds,
 * and `files_callees` answered from it where the line patterns could only guess. Skipped where the host's python3
 * lacks tree-sitter or its Kotlin grammar.
 */
class FilesSyntaxReadingScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
    }

    @Test
    fun `the reading tells each definition, each local and each use of a file`() {
        writeRead()
        assertEquals(READ, shown(READ_FILE))
    }

    @Test
    fun `the reading is taken when a tool asks for it, and never without a tree`() {
        writeRead()
        val asked =
            listOf(
                "import pathlib",
                "text = pathlib.Path('src/demo/Read.kt').read_text()",
                "print(sorted(m.SYNTAX.details('kotlin', text)))",
            )
        assertEquals("['anon', 'bare', 'cast', 'def', 'err', 'is', 'lam', 'loc', 'own', 'use']", python(asked))
        assertEquals("None", python(asked.take(2) + "print(m.SYNTAX.details('kotlin', text))", environment = WITHOUT_TREES))
        // A line break the server counts and the parse does not, and a call whose tree budget is spent.
        val limits =
            listOf(
                "import pathlib, time",
                "text = pathlib.Path('src/demo/Read.kt').read_text()",
                "odd = text + '\\f'",
                "print(m.SYNTAX.details('kotlin', odd), m.SYNTAX.details('kotlin', text, time.monotonic() - 1))",
            )
        assertEquals("None None", python(limits))
    }

    @Test
    fun `what the parser leaves out of a file is misread, and so are the statements it made of the declarations beside that`() {
        // How the grammar reads a file depends on its version, so the top of the file is given here: a number of characters each.
        val asked =
            listOf(
                "from types import SimpleNamespace as N",
                "def misread(*children):",
                "    at, nodes = 0, []",
                "    for kind, size in children:",
                "        nodes += [N(type=kind, start_byte=at, end_byte=at + size)] if kind else []",
                "        at += size",
                "    return sorted(m.SYNTAX._left_out(N(root_node=N(children=nodes)), b'x' * at))",
                "known = ('function_declaration', 10)",
                "print(misread(known, ('call_expression', 5), known))",
                "print(misread(known, ('', 7)))",
                "print(misread(('call_expression', 5), known, ('infix_expression', 5), ('ERROR', 2), ('call_expression', 5), known))",
                "print(misread(('call_expression', 5), ('', 7), ('call_expression', 5), known, ('call_expression', 5)))",
            )
        val expected = listOf("[]", "[(10, 17)]", "[(15, 20), (20, 22), (22, 27)]", "[(0, 5), (5, 12), (12, 17)]")
        assertEquals(expected, python(asked).lines())
    }

    @Test
    fun `a call after a lambda's arrow is a call by name, and reaches the member of its class`() {
        kotlin(
            SENDER,
            "class Sender {",
            "    fun send(plan: Int): String {",
            "        val deliver: (Int) -> String = { callDeadline -> deliverWhenAllowed(plan, callDeadline) }",
            "        if (!allowed(plan)) return \"no\"",
            "        return deliver(0)",
            CLOSE,
            "",
            "    private fun allowed(plan: Int) = plan > 0",
            "",
            "    private fun deliverWhenAllowed(plan: Int, callDeadline: Int): String = \"ok\"",
            "}",
        )
        val calls =
            listOf(
                "What method Sender.send ($SENDER:4-8) calls:",
                RESOLVED,
                "  exact    line 5: $SENDER:12 method Sender.deliverWhenAllowed",
                // A call under a negation too: the grammar wraps its callee in the `!`.
                "  exact    line 6: $SENDER:10 method Sender.allowed",
                "Also calls (no definition found in this project): deliver",
            )
        assertEquals(calls, tool(CALLEES, """{"symbol": "Sender.send"}""").lines())
        assertEquals(calls, tool(CALLEES, """{"symbol": "Sender.send"}""", WITHOUT_TREES).lines())
    }

    @Test
    fun `a value in scope that carries the name is what is called`() {
        kotlin(
            "src/demo/Holder.kt",
            "class Holder {",
            "    fun save(): Int = 1",
            "",
            "    fun run(save: () -> Int): Int = save()",
            "}",
        )
        assertEquals(
            listOf("What method Holder.run (src/demo/Holder.kt:6) calls:", "Also calls (no definition found in this project): save"),
            tool(CALLEES, """{"symbol": "Holder.run", "min_confidence": "possible"}""").lines(),
        )
        val byPatterns = tool(CALLEES, """{"symbol": "Holder.run", "min_confidence": "possible"}""", WITHOUT_TREES)
        assertTrue(byPatterns, byPatterns.contains("  exact    line 6: src/demo/Holder.kt:4 method Holder.save"))
    }

    @Test
    fun `a receiver whose type a declaration gives reaches that type's member and its extension, and no other class's`() {
        writeStore()
        kotlin(
            "src/demo/Unrelated.kt",
            "class Unrelated {",
            "    fun save(): Int = 1",
            "}",
        )
        // An extension written for Store in another file, private there: its own file's, which Saver cannot see.
        kotlin(
            "src/demo/Elsewhere.kt",
            "private fun Store.clear() = false",
        )
        val byTree = tool(CALLEES, """{"symbol": "Saver.go", "min_confidence": "possible"}""").lines()
        assertEquals(
            listOf(
                "What method Saver.go ($STORE:17-21) calls:",
                RESOLVED,
                "  exact    line 18: $STORE:7 class DiskStore",
                "  exact    line 20: $STORE:4 method Store.save",
                "  exact    line 20: $STORE:11 function clear",
                "  likely   line 20: $STORE:8 method DiskStore.save",
                "Also calls (no definition found in this project): name.isBlank",
            ),
            byTree,
        )
        // A lambda's parameter with a declared type is a receiver the tree knows the type of.
        assertEquals(
            listOf(
                "What method Saver.each ($STORE:23-25) calls:",
                RESOLVED,
                "  exact    line 24: $STORE:4 method Store.save",
                "  likely   line 24: $STORE:8 method DiskStore.save",
                "Also calls (no definition found in this project): check, forEach, listOf",
            ),
            tool(CALLEES, """{"symbol": "Saver.each", "min_confidence": "possible"}""").lines(),
        )
        // An extension declared in a companion object is reached by the class's own methods.
        assertEquals(
            listOf(
                "What method Saver.wipe ($STORE:29) calls:",
                RESOLVED,
                "  exact    line 29: $STORE:32 method Saver.Companion.empty",
            ),
            tool(CALLEES, """{"symbol": "Saver.wipe"}""").lines(),
        )
        // A parameter that shares the member's name hides the member only for a call by its name alone.
        assertEquals(
            listOf(
                "What method Saver.run ($STORE:27) calls:",
                RESOLVED,
                "  exact    line 27: $STORE:4 method Store.save",
                "  likely   line 27: $STORE:8 method DiskStore.save",
            ),
            tool(CALLEES, """{"symbol": "Saver.run"}""").lines(),
        )
        val byPatterns = tool(CALLEES, """{"symbol": "Saver.go", "min_confidence": "possible"}""", WITHOUT_TREES)
        assertTrue(byPatterns, byPatterns.contains("  possible line 20: src/demo/Unrelated.kt:4 method Unrelated.save"))
        // The private extension of another file is left out; the line patterns list it beside the visible one.
        assertFalse(byTree.any { it.contains("Elsewhere") })
        assertTrue(byPatterns, byPatterns.contains("  likely   line 20: src/demo/Elsewhere.kt:3 function clear"))
    }

    /** A class that stands on another, an extension of Throwable, and a class calling through each kind of receiver. */
    private fun writeField() {
        kotlin(
            FIELD,
            "open class Bin {",
            "    open fun put(): Boolean = true",
            CLOSE,
            "",
            "fun Throwable.plainMessage(): String = message ?: \"\"",
            "",
            "class Field(",
            "    private val bin: Bin,",
            "    val ask: Boolean = true,",
            ") : Bin() {",
            "    override fun put(): Boolean = this.bin.put()",
            "",
            "    fun confirm(other: Field) {",
            "        if (ask) ask(other, 1)",
            CLOSE,
            "",
            "    fun ask(other: Field, times: Int): Boolean = true",
            "",
            "    fun total(times: Int): Int = times",
            "",
            "    private fun Bin.touched(): Bin = this",
            "",
            "    fun flush() {",
            "        fun flush() = Unit",
            "        flush()",
            "        val total = total(1)",
            "        val fresh = Field(bin).first()",
            "        Field(bin).put()",
            "        if (!bin.put()) return",
            "        println(total)",
            CLOSE,
            "",
            "    fun first() = 1",
            "",
            "    fun chain(): Boolean =",
            "        Bin()",
            "            .touched()",
            "            .put()",
            "",
            "    fun tell(): String =",
            "        try {",
            "            error(\"x\")",
            "        } catch (failure: Exception) {",
            "            failure.plainMessage()",
            CLOSE_NESTED,
            CLOSE,
        )
    }

    @Test
    fun `what the line patterns already weighed aright is not lost`() {
        writeField()
        val heads =
            mapOf(
                "Field.put" to "What method Field.put ($FIELD:13) calls:",
                "Field.confirm" to "What method Field.confirm ($FIELD:15-17) calls:",
            )
        for ((symbol, head) in heads) {
            assertEquals(symbol, listOf(head, RESOLVED), tool(CALLEES, """{"symbol": "$symbol"}""").lines().take(2))
        }
        val rows =
            tool(CALLEES, """{"symbol": "Field.flush"}""").lines().map { it.substringAfter("line ") }.filter { it[0].isDigit() }
        assertEquals(
            listOf(
                "27: $FIELD:25 method Field.flush",
                "27: $FIELD:26 function Field.flush.flush", // a local function is the enclosing function's, as before
                "28: $FIELD:21 method Field.total", // the function, not the value its own declaration makes
                "29: $FIELD:9 class Field",
                "29: $FIELD:35 method Field.first",
                "30: $FIELD:13 method Field.put", // the member of a fresh instance, and of no other class
                "31: $FIELD:4 method Bin.put", // a member call under a negation
            ),
            rows,
        )
    }

    @Test
    fun `an extension written for a supertype is kept, and a chain is weighed from its line`() {
        writeField()
        // The parameter is declared Exception; the extension is written for Throwable, a type the tree does not hold.
        assertEquals(
            listOf(
                "What method Field.tell ($FIELD:42-47) calls:",
                RESOLVED,
                "  exact    line 46: $FIELD:7 function plainMessage",
                "Also calls (no definition found in this project): error",
            ),
            tool(CALLEES, """{"symbol": "Field.tell"}""").lines(),
        )
        // A chain the tree does not type is weighed from its line, as the patterns weigh it.
        assertEquals(
            tool(CALLEES, """{"symbol": "Field.chain"}""", WITHOUT_TREES).lines(),
            tool(CALLEES, """{"symbol": "Field.chain"}""").lines(),
        )
    }

    /** A class that stands on another through a middle class and through a type alias, and delegates to a tap. */
    private fun writeDelegating() {
        kotlin(
            DELEGATING,
            "interface Tap {",
            "    fun open(): Boolean",
            CLOSE,
            "",
            "abstract class Grand {",
            "    fun drain(): Int = 1",
            "    fun helper() = 1",
            CLOSE,
            "",
            "open class Middle : Grand()",
            "",
            "typealias Ancestor = Grand",
            "",
            "class Aliased : Ancestor() {",
            "    fun go() = helper()",
            CLOSE,
            "",
            "class Delegating(private val tap: Tap) : Middle(), Tap by tap {",
            "    fun <T> read(key: String): T? = null",
            "",
            "    fun go(): Boolean {",
            "        val typed = read<String>(\"k\")",
            "        val count = typed?.length ?: 0",
            "        val flush = listOf(1).first()",
            "        val mapped = buildList<Int> { add(1) }",
            "        flush()",
            "        drain()",
            "        return open() && count > 0 && mapped.isNotEmpty()",
            "    }",
            "",
            "    fun flush() = 2",
            "",
            "    fun count() = 0",
            "",
            "    private val limit = 10",
            "",
            "    fun within(count: Int): Boolean =",
            "        when {",
            "            count < limit -> {",
            "                drain() > 0",
            "            }",
            "            else -> false",
            CLOSE_NESTED,
            "",
            "    fun qualified(): Boolean = demo.store.flush()",
            "",
            "    fun pick(tap: Tap, all: List<Delegating>): Boolean =",
            "        all.any { tap: Delegating -> tap.go() } && tap.open()",
            CLOSE,
        )
        write("src/demo/store/Store.kt", "package demo.store", "", "fun flush(): Boolean = true")
    }

    @Test
    fun `a delegated member, an inherited one, a typed call and a qualified call are reached`() {
        writeDelegating()
        assertEquals(
            listOf(
                "What method Delegating.go ($DELEGATING:23-31) calls:",
                RESOLVED,
                "  exact    line 24: $DELEGATING:21 method Delegating.read", // one type argument, which the grammar misreads
                "  exact    line 28: $DELEGATING:33 method Delegating.flush", // a value no call can call hides nothing
                "  exact    line 29: $DELEGATING:8 method Grand.drain", // inherited through Middle
                "  exact    line 30: $DELEGATING:4 method Tap.open", // delegated to tap
                // A type argument before a trailing lambda is a call too, and is no definition of the project's.
                "Also calls (no definition found in this project): add, buildList, first, listOf, mapped.isNotEmpty",
            ),
            tool(CALLEES, """{"symbol": "Delegating.go"}""").lines(),
        )
        assertEquals(
            listOf(
                "What method Delegating.qualified ($DELEGATING:47) calls:",
                RESOLVED,
                "  exact    line 47: src/demo/store/Store.kt:3 function flush",
            ),
            tool(CALLEES, """{"symbol": "Delegating.qualified"}""").lines(),
        )
        // A when condition reads `count < limit -> {`: no call of `count` with a type argument, though the grammar
        // gives both the same shape.
        assertEquals(
            listOf(
                "What method Delegating.within ($DELEGATING:39-45) calls:",
                RESOLVED,
                "  exact    line 42: $DELEGATING:8 method Grand.drain",
            ),
            tool(CALLEES, """{"symbol": "Delegating.within"}""").lines(),
        )
    }

    @Test
    fun `a lambda's parameter hides the function's of the same name, and a type alias is followed`() {
        writeDelegating()
        // The lambda's parameter hides the function's of the same name, as it does for Kotlin.
        assertEquals(
            listOf(
                "What method Delegating.pick ($DELEGATING:49-50) calls:",
                RESOLVED,
                "  exact    line 50: $DELEGATING:23 method Delegating.go",
                "  exact    line 50: $DELEGATING:4 method Tap.open",
                "Also calls (no definition found in this project): all.any",
            ),
            tool(CALLEES, """{"symbol": "Delegating.pick"}""").lines(),
        )
        // What a type alias names is stood on too.
        assertEquals(
            listOf("What method Aliased.go ($DELEGATING:17) calls:", RESOLVED, "  exact    line 17: $DELEGATING:9 method Grand.helper"),
            tool(CALLEES, """{"symbol": "Aliased.go"}""").lines(),
        )
    }

    @Test
    fun `the definition asked about is read by tree whatever the call spent finding it`() {
        writeStore()
        // With a second extension of that name, the line patterns can only say likely; the tree says which is reached.
        kotlin(
            "src/demo/Elsewhere.kt",
            "private fun Store.clear() = false",
        )
        val callees =
            python(
                "import json",
                "m.MODULES['andcode_files_graph'].TREE_BUDGET_S = 0.0",
                "request = {'name': 'files_callees', 'arguments': {'symbol': 'Saver.go'}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
            )
        assertTrue(callees, callees.contains("exact    line 20: $STORE:11 function clear"))
        assertFalse(callees, callees.contains("Elsewhere"))
    }

    @Test
    fun `a model served from the disk cache gets its reading too`() {
        writeStore()
        val first = tool(CALLEES, """{"symbol": "Saver.go"}""")
        assertTrue(first, first.contains("  exact    line 20: $STORE:11 function clear"))
        // The second server finds the file's definitions in the cache it keeps on disk, and reads the uses all the same.
        assertEquals(first, tool(CALLEES, """{"symbol": "Saver.go"}"""))
    }

    @Test
    fun `a function reference keeps what it is bound to, a type its qualifier, and a misread part is told by its bytes`() {
        kotlin(
            "src/demo/Bound.kt",
            "object Wake {",
            "    fun pauseFor(session: String) = Unit",
            CLOSE,
            "",
            "class Voice(val token: String?) {",
            "    fun onShow() {",
            "        token?.let(Wake::pauseFor)",
            "        val again = this::onShow",
            CLOSE,
            CLOSE,
        )
        // The grammar writes the first as a navigation and the second as a callable reference: both are references.
        assertEquals(
            listOf("use|9|f|pauseFor|name:Wake|onShow", "use|10|f|onShow|this:|onShow"),
            shown("src/demo/Bound.kt").filter { it.startsWith("use|") && it.contains("|f|") },
        )
        // A type written before the `::` makes the grammar a callable reference; a name in backticks is a name.
        kotlin(
            "src/demo/Kinds.kt",
            "class Holder(val parts: Set<Int>) {",
            "    fun has(): Boolean = parts.takeIf(Set<Int>::isNotEmpty) != null",
            "    fun e(frame: demo.Outer.Inner): Int = 1",
            "    fun again() = `go home`()",
            "    fun deep(state: Outer.Middle.Leaf): Int = 1",
            CLOSE,
        )
        val uses = shown("src/demo/Kinds.kt")
        // A type written before the `::` makes the grammar a callable reference; a name in backticks is a name.
        assertEquals(
            listOf("use|4|f|isNotEmpty|name:Set<Int>|has", "use|6|c|go home||again"),
            uses.filter { it.contains("|f|") || it.contains("|c|") },
        )
        // Each name of a qualified type is a type of its own, reached through what precedes it.
        assertEquals(
            listOf(
                "use|5|t|Outer|name:demo|e",
                "use|5|t|Inner|name:demo member:Outer|e",
                "use|7|t|Middle|name:Outer|deep",
                "use|7|t|Leaf|name:Outer member:Middle|deep",
            ),
            uses.filter { it.contains("|t|") && it.contains(":") },
        )
        write("src/demo/Odd.kt", "package demo", "class D : I { companion object { const val A = 1 } }", "fun after() = D.A")
        assertEquals(
            "[(13, 84)] []",
            python(
                "for path in ('src/demo/Odd.kt', 'src/demo/Bound.kt'):",
                "    src = open(path, 'rb').read()",
                "    print(m.SYNTAX.unpacked(m.SYNTAX.details('kotlin', src.decode()))['err'], end=' ')",
            ),
        )
    }

    @Test
    fun `a use is not read from the part of a file the grammar misreads`() {
        kotlin(
            "src/demo/Misread.kt",
            "class Broken {",
            "    fun ok() = works()",
            "}",
            "class D : I { companion object { const val A = 1 } }",
            "fun after() = D.A",
        )
        assertEquals(
            listOf("def|3|class|Broken||||||", "def|4|method|ok||||||", "use|4|c|works||ok"),
            shown("src/demo/Misread.kt"),
        )
    }

    /** A Kotlin file of the fixture's package, without the lines of the package header. */
    private fun kotlin(
        path: String,
        vararg lines: String,
    ) = write(path, "package demo", "", *lines)

    private fun writeRead() {
        kotlin(
            READ_FILE,
            "open class Base(open val id: Int) {",
            "    fun close() = Unit",
            "}",
            "",
            "interface Sink {",
            "    fun flush(): Boolean",
            "}",
            "",
            "fun String.shout() = uppercase()",
            "",
            "class Reader(",
            "    val name: String,",
            "    private val sink: Sink,",
            ") : Base(1), Sink {",
            "    override val id: Int get() = name.length",
            "    override fun flush(): Boolean = true",
            "",
            "    fun read(path: String, limit: Int = 10): String {",
            "        val (head, tail) = path.split(\"::\")",
            "        val text: String = File(path).load(limit)",
            "        for (part in listOf(head, tail)) { println(part) }",
            "        try {",
            "            check(sink.flush())",
            "        } catch (e: IllegalStateException) {",
            "            return e.message ?: \"\"",
            CLOSE_NESTED,
            "        listOf(text).forEach { line: String -> log(line, ::close) }",
            "        return if (text.isBlank()) name.shout() else text + Base::class.simpleName",
            CLOSE,
            "",
            "    companion object {",
            "        const val LIMIT = 10",
            CLOSE,
            "}",
        )
    }

    /**
     * An interface, a class that stands on it, an extension of the interface, and a class that calls through a declared type.
     */
    private fun writeStore() {
        kotlin(
            STORE,
            "interface Store {",
            "    fun save(): Boolean",
            "}",
            "",
            "class DiskStore : Store {",
            "    override fun save() = true",
            "}",
            "",
            "fun Store.clear() = save()",
            "",
            "class Saver(",
            "    private val store: Store,",
            "    path: String,",
            ") {",
            "    fun go(): Boolean {",
            "        val disk: Store = DiskStore()",
            "        val name: String = path",
            "        return store.save() && disk.clear() && name.isBlank()",
            CLOSE,
            "",
            "    fun each(disk: Store) {",
            "        listOf(disk).forEach { item: Store -> check(item.save()) }",
            CLOSE,
            "",
            "    fun run(save: () -> Boolean, disk: Store): Boolean = disk.save()",
            "",
            "    fun wipe(): Boolean = store.empty()",
            "",
            "    companion object {",
            "        fun Store.empty(): Boolean = true",
            CLOSE,
            "}",
        )
    }

    /**
     * What the reading of [path] holds, a line per definition (kind, name, parameters, return type, type, receiver,
     * supertypes, modifiers), per local (name, type, last line, whether a call calls it) and per use (kind, name, what
     * stands before the dot, the definition it sits in).
     */
    private fun shown(path: String): List<String> =
        python(
            "import pathlib",
            "src = pathlib.Path('$path').read_bytes()",
            "reading = m.SYNTAX.unpacked(m.SYNTAX.details('kotlin', src.decode()))",
            "line = lambda at: src[:at].count(b'\\n') + 1",
            "for start, d in sorted(reading['def'].items()):",
            "    print('|'.join(['def', str(line(start))] + [str(x) for x in d[2:3] + d[0:1] + d[4:]]))",
            "for name, typed, start, end, callable in reading['loc']:",
            "    print('|'.join(['local', str(line(start)), name, typed, str(line(end)), callable]))",
            "for name, at, kind, steps, owner in reading['use']:",
            "    chain = ' '.join(a + ':' + b for a, b in steps)",
            "    print('|'.join(['use', str(line(at)), kind, name, chain, reading['def'].get(owner, ('-',))[0]]))",
        ).lines()

    private companion object {
        const val CALLEES = "files_callees"
        const val READ_FILE = "src/demo/Read.kt"
        const val SENDER = "src/demo/Sender.kt"
        const val STORE = "src/demo/Store.kt"
        const val FIELD = "src/demo/Field.kt"
        const val DELEGATING = "src/demo/Delegating.kt"

        /** The server run as where the guest has no tree-sitter: every language answers by line pattern. */
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")

        /** Fixture lines that close a class or a function and, one level further in, a block; the heading of resolved calls. */
        const val CLOSE = "    }"
        const val CLOSE_NESTED = "        }"
        const val RESOLVED = "Calls (resolved in this project):"

        /** What src/demo/Read.kt reads as: every definition, every local, every use, in the order of the file. */
        val READ =
            listOf(
                "def|3|class|Base||||||open",
                "def|3|property|id|||Int|||open",
                "def|4|method|close||||||",
                "def|7|interface|Sink||||||",
                "def|8|method|flush||Boolean||||",
                "def|11|function|shout||||String||",
                "def|13|class|Reader|||||Base,Sink|",
                "def|14|property|name|||String|||",
                "def|15|property|sink|||Sink|||private",
                "def|17|property|id|||Int|||override",
                "def|18|method|flush||Boolean||||override",
                "def|20|method|read|path:String,limit:Int|String||||",
                "def|33|object|Companion||||||companion",
                "def|34|property|LIMIT||||||const",
                // An accessor may have a backing field.
                "local|17|field|Int|17|",
                "local|20|path|String|31|",
                "local|20|limit|Int|31|",
                "local|21|head||31|",
                "local|21|tail||31|",
                "local|22|text|String|31|",
                "local|23|part||23|",
                "local|26|e|IllegalStateException|28|",
                "local|29|line|String|29|f",
                "use|3|t|Int||id",
                "use|4|v|Unit||close",
                "use|8|t|Boolean||flush",
                "use|11|t|String||shout",
                "use|11|c|uppercase||shout",
                "use|14|t|String||name",
                "use|15|t|Sink||sink",
                "use|16|t|Base||Reader",
                "use|16|t|Sink||Reader",
                "use|17|t|Int||id",
                "use|17|v|name||id",
                "use|17|r|length|name:name|id",
                "use|18|t|Boolean||flush",
                "use|20|t|String||read",
                "use|20|t|Int||read",
                "use|20|t|String||read",
                "use|21|v|path||read",
                "use|21|m|split|name:path|read",
                "use|22|t|String||read",
                "use|22|c|File||read",
                "use|22|v|path||read",
                "use|22|m|load|name:File call:|read",
                "use|22|v|limit||read",
                "use|23|c|listOf||read",
                "use|23|v|head||read",
                "use|23|v|tail||read",
                "use|23|c|println||read",
                "use|23|v|part||read",
                "use|25|c|check||read",
                "use|25|v|sink||read",
                "use|25|m|flush|name:sink|read",
                "use|26|t|IllegalStateException||read",
                "use|27|v|e||read",
                "use|27|r|message|name:e|read",
                "use|29|c|listOf||read",
                "use|29|v|text||read",
                "use|29|m|forEach|name:listOf call:|read",
                "use|29|t|String||read",
                "use|29|c|log||read",
                "use|29|v|line||read",
                "use|29|f|close||read",
                "use|30|v|text||read",
                "use|30|m|isBlank|name:text|read",
                "use|30|v|name||read",
                "use|30|m|shout|name:name|read",
                "use|30|v|text||read",
                "use|30|v|Base||read",
                "use|30|r|simpleName|name:Base member:class|read",
            )
    }
}
