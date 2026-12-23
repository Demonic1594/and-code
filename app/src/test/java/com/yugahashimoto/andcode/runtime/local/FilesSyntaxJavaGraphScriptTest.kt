package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * What files_impact, files_callees and files_find_implementations (`andcode-files-graph.py`) say of Java read from its
 * syntax tree: which class a use by a name alone or through super reaches, across files, and which methods override one.
 * Skipped where the host's python3 lacks tree-sitter or its Java grammar.
 */
class FilesSyntaxJavaGraphScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Java grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_java"))
    }

    @Test
    fun `a static method is the one of the class before the dot, whatever its return type is written like`() {
        write(PAIR, DEMO, "class Pair<L, R> {", "    static <L, R> Pair<L, R> of(L left, R right) { return null; }", "}")
        write(
            "src/demo/Fixed.java",
            DEMO,
            "class Fixed<L, R> extends Pair<L, R> {",
            "    static <L, R> Fixed<L, R> of(L left, R right) { return null; }",
            "    static Object one() { return Fixed.of(1, 2); }",
            "    static Object two() { return Pair.of(1, 2); }",
            "}",
        )
        assertEquals(listOf("exact line 4: method Fixed.of"), callees("Fixed.one"))
        assertEquals(listOf("exact line 5: method Pair.of"), callees("Fixed.two"))
        assertEquals(listOf("5 exact: Fixed.two"), callers("Pair.of"))
    }

    @Test
    fun `super and a name alone reach what is inherited from several files up`() {
        write(TOP, DEMO, A_TOP, "    void clear() {}", SHUT, "}")
        write("src/demo/Middle.java", DEMO, "class Middle extends Top {", "}")
        write(
            LOW,
            DEMO,
            "class Low extends Middle {",
            "    void clear() { super.clear(); }",
            "    void end() { shut(); this.shut(); }",
            "}",
        )
        write("src/demo/Else.java", DEMO, "class Else {", "    void clear() {}", SHUT, "}")
        assertEquals(listOf("3 exact: Low.clear"), callers("Top.clear"))
        assertEquals(listOf("4 exact: Low.end"), callers(TOP_SHUT))
        assertEquals(emptyList<String>(), callers("Else.clear"))
        assertEquals(emptyList<String>(), callers("Else.shut"))
    }

    @Test
    fun `a name alone is looked for from the innermost class out, what that inherits first`() {
        write("src/demo/Walk.java", DEMO, "class Walk {", "    int next() { return 0; }", "}")
        write(
            "src/demo/Tree.java",
            DEMO,
            "class Tree {",
            "    int next(int after) { return after; }",
            "    int size() { return 1; }",
            "    class Keys extends Walk {",
            "        int key() { return next(); }",
            "        int left() { return size(); }",
            "    }",
            "}",
        )
        assertEquals(listOf("exact line 6: method Walk.next"), callees("Tree.Keys.key"))
        assertEquals(listOf("exact line 7: method Tree.size"), callees("Tree.Keys.left"))
    }

    @Test
    fun `an overload further up is no more than possible, and one the class has itself comes first`() {
        write(TOP, DEMO, A_TOP, SHUT, "    void shut(String why) {}", "}")
        write(LOW, DEMO, "class Low extends Top {", SHUT, "    void end() { shut(); }", "}")
        assertEquals(listOf("exact line 4: method Low.shut", "possible line 4: method Top.shut"), callees("Low.end"))
    }

    @Test
    fun `super in an object without a name is the class it is made of`() {
        write(TOP, DEMO, A_TOP, SHUT, "}")
        write(
            LOW,
            DEMO,
            "class Low {",
            "    Top made = new Top() {",
            "        @Override",
            "        void shut() { super.shut(); }",
            "    };",
            "}",
        )
        assertEquals(listOf("5 exact: Low.shut"), callers(TOP_SHUT))
        val renamed = """{"symbol": "$TOP_SHUT", "new_name": "close", "dry_run": false}"""
        assertTrue(tool("files_rename_symbol", renamed).contains("3 occurrence(s) in 2 file(s)"))
        assertTrue(read(LOW).contains("void close() { super.close(); }"))
    }

    @Test
    fun `only what takes the same overrides a method`() {
        write(
            "src/demo/Sink.java",
            DEMO,
            "interface Sink<T> {",
            "    void put(int at);",
            "    void put(String at);",
            "    void take(T one);",
            "}",
        )
        write(
            "src/demo/Pipe.java",
            DEMO,
            "class Pipe implements Sink<Long> {",
            "    public void put(int at) {}",
            "    public void put(String at) {}",
            "    void put(int at, int more) {}",
            "    public void take(Long one) {}",
            "    static void take(long one) {}",
            "    void take() {}",
            "}",
        )
        assertEquals("overrides put at 3", overrides("Sink.put", 3))
        assertEquals("overrides put at 4", overrides("Sink.put", 4))
        // What a type parameter became is not told, so it stays; the static one and the one that takes nothing do not.
        assertEquals("overrides take at 6", overrides("Sink.take", 5))
    }

    private fun callees(symbol: String): List<String> =
        tool("files_callees", """{"symbol": "$symbol", "min_confidence": "$LOWEST"}""").lines().filter { " line " in it }.map {
            it.trim().replace(Regex(" +line "), " line ").replace(Regex(": \\S+ "), ": ")
        }

    private fun callers(symbol: String): List<String> =
        tool("files_impact", """{"symbol": "$symbol", "depth": 1, "min_confidence": "$LOWEST"}""").lines()
            .filter { it.startsWith("    ") }.map { it.trim().substringBefore(" — ") }

    private fun overrides(
        symbol: String,
        line: Int,
    ): String =
        tool("files_find_implementations", """{"symbol": "$symbol", "file": "src/demo/Sink.java", "line": $line}""").lines()
            .single { "class Pipe" in it }.substringAfter(", ")

    private companion object {
        const val TOP = "src/demo/Top.java"
        const val LOW = "src/demo/Low.java"
        const val A_TOP = "class Top {"
        const val SHUT = "    void shut() {}"
        const val TOP_SHUT = "Top.shut"
        const val PAIR = "src/demo/Pair.java"
        const val DEMO = "package demo;"
        const val LOWEST = "possible"
    }
}
