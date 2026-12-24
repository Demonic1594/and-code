package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Java read from its syntax tree (`andcode-files-syntax-java.py`): the definitions no modifier stands before, which the
 * line patterns pass over, and what each name of a file means: a local, a member of the receiver's class, or something of
 * a library. Skipped where the host's python3 lacks tree-sitter or its Java grammar.
 */
class FilesSyntaxJavaScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Java grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_java"))
    }

    @Test
    fun `an outline lists fields, methods without a modifier, and what is declared in a method`() {
        write(
            STORE,
            DEMO,
            "",
            "@Deprecated",
            "class Store<T extends Comparable<T>> extends Base implements Sink {",
            "    static final int LIMIT = 3, STEPS[] = {",
            "        1, 2 };",
            "    private java.util.Map<String, T> items;",
            "    Store(int size) { super(size); }",
            "    @Override",
            "    public void put(T item) {",
            "        class Local { void go() {} }",
            "        Runnable later = new Runnable() { public void run() { put(item); } };",
            "    }",
            "    <R> R",
            "        make(java.util.function.Function<T, R> by, T... from) { return null; }",
            "    enum Mode { FAST { int steps() { return 1; } }, SLOW; int steps() { return 9; } }",
            "    interface Sink { int MOST = 9; void put(Object item); }",
            "    record Pair(int first, String second) { Pair { check(first); } }",
            "    @interface Note { String value() default \"\"; }",
            "}",
        )
        assertEquals(
            listOf(
                "class Store  [4-20]",
                "  property LIMIT  [5-5]",
                "  property STEPS  [5-6]",
                "  property items  [7-7]",
                "  method put  [10-13]",
                "    class Local  [11-11]",
                "      method go  [11-11]",
                "    method run  [12-12]",
                "  method make  [15-15]",
                "  class Mode  [16-16]",
                "      method steps  [16-16]",
                "    method steps  [16-16]",
                "  interface Sink  [17-17]",
                "    property MOST  [17-17]",
                "    method put  [17-17]",
                "  class Pair  [18-18]",
                "    property first  [18-18]",
                "    property second  [18-18]",
                "  interface Note  [19-19]",
                "    method value  [19-19]",
            ),
            outline(STORE).map { it.substringBefore("]") + "]" },
        )
    }

    @Test
    fun `a definition that no word of Java's stands before is found by its name`() {
        write(
            STORE,
            DEMO,
            "class Store {",
            "    int size;",
            "    int first, second;",
            "    String",
            "    label() { return new Store().label(); }",
            "}",
        )
        write(
            USER,
            DEMO,
            A_USER,
            "    int size(Store s) { return s.size; }",
            "    String other() { return label(); }",
            "}",
        )
        assertEquals(listOf("$STORE:3: property size in Store", "$USER:3: method size in User"), found("size"))
        assertEquals(listOf("$STORE:4: property second in Store"), found("second"))
        assertEquals(listOf("$STORE:6: method label in Store"), found("label"))
        // The line that may define a name is told by what stands around it there, and so is every other one.
        val asked =
            listOf(
                "for line in ('int size;', 'int a, size = 2', 'List<T> size(', 'int[] size)', 'T... size)', 'size() {',",
                "             'class size<T>', 'int size // it',",
                "             'x.size()', 'new size()', 'return size;', 'f(size)', 'if (size == 2)', 'renew size;', 'sizes = 1',",
                "             'int resize;'):",
                "    print(m._may_define_line('    ' + line, 'java', 'size'), end=' ')",
            )
        val yes = List(8) { "True" }
        val no = listOf(FALSE, FALSE, FALSE, FALSE, FALSE, "True", FALSE, FALSE)
        assertEquals(yes + no, python(asked).trim().split(" "))
    }

    @Test
    fun `a use is of the class its receiver is declared as, and never a local's or a library's`() {
        write(STORE, DEMO, "class Store extends Base {", "    void save() { flush(); }", "    void flush() {}", "}")
        write(BASE, DEMO, "class Base {", "    void close() {}", "}")
        write(OTHER_STORE, "package other;", "public class Store {", "    public void save() {}", "}")
        write(
            USER,
            DEMO,
            "import java.io.Writer;",
            A_USER,
            "    private Store store;",
            "    void one(Writer save) { store.save(); this.store.save(); }",
            "    void two(Writer store) { store.save(); }",
            "    void three(Object any) { if (any instanceof Store kept) { kept.save(); } ((Store) any).save(); }",
            "    void four() { for (var each : all()) { each.save(); } String text = \"\"; text.save(); new Store().save(); }",
            "    void five() { java.util.function.Consumer<Store> by = Store::save; store.close(); }",
            "}",
        )
        write(
            "src/demo/Far.java",
            DEMO,
            "import other.Store;",
            "class Far {",
            "    void six(Store store) { store.save(); }",
            "}",
        )
        assertEquals(
            listOf(
                "5: calls Store.save in User.one",
                "7: calls Store.save in User.three",
                "8: calls Store.save in User.four",
                "9: uses Store.save in User.five",
            ),
            uses(SAVE, STORE, 3)[USER],
        )
        // The other class of the name is there with its definition only.
        assertEquals(setOf(STORE, USER, OTHER_STORE), uses(SAVE, STORE, 3).keys)
        assertEquals(listOf("4: calls Store.save in Far.six"), uses(SAVE, OTHER_STORE, 3)["src/demo/Far.java"])
        // Inherited: the file of the class it is called on says nothing of it.
        assertEquals(listOf("9: calls Base.close in User.five"), uses("Base.close", BASE, 3)[USER])
    }

    @Test
    fun `a constructor is a use of its class, and a method hides the inherited one that takes the same`() {
        write(
            STORE,
            DEMO,
            "record Store(int size) {",
            "    Store {",
            "        if (size < 0) throw new IllegalArgumentException(); }",
            "    Store(String text) { this(text.length()); }",
            "}",
        )
        val listed = uses("Store", STORE, 2)[STORE].orEmpty()
        assertEquals(listOf("3: uses Store in Store", "5: uses Store in Store"), listed.drop(1))
        write(BASE, DEMO, "class Base {", "    void open(int at) {}", "    void open(String at) {}", "}")
        write(USER, DEMO, "class User extends Base {", "    void open(int at) {}", "    void one() { open(1); }", "}")
        // No @Override says so, and what takes a text is still there.
        assertEquals(null, uses("Base.open", BASE, 3)[USER]?.firstOrNull { it.startsWith("4") && "Base.open" in it })
        assertEquals("4: calls User.open in User.one", uses("User.open", USER, 3)[USER]?.last())
    }

    @Test
    fun `a class before the dot is taken for that class, and one of Java's own for no other`() {
        write(
            CLOCK,
            DEMO,
            "class Clock {",
            "    static long now() { return 0; }",
            "    static int max(int a, int b) { return a; }",
            "}",
        )
        write(
            USER,
            DEMO,
            "import java.time.Instant;",
            A_USER,
            "    long one() { return Clock.now(); }",
            "    Object two() { return Instant.now(); }",
            "    int three() { return Math.max(1, 2); }",
            "}",
        )
        assertEquals(listOf("4: calls Clock.now in User.one"), uses("Clock.now", CLOCK, 3)[USER])
        assertEquals(null, uses("Clock.max", CLOCK, 4)[USER])
    }

    @Test
    fun `where the grammar misreads a part of a file the line patterns add what they find there`() {
        write(
            STORE,
            DEMO,
            "class Store {",
            "    int kept;",
            "    public void broken( {",
            "    }",
            "    public int after() { return 1; }",
            "}",
        )
        val lines = outline(STORE).joinToString("\n")
        assertTrue(lines, lines.contains("method after"))
        assertTrue(lines, lines.contains("class Store"))
        assertFalse("without a tree no field is listed", outline(STORE, WITHOUT_TREES).joinToString("\n").contains("kept"))
    }

    /** The outline of [path], without its first line. */
    private fun outline(
        path: String,
        environment: Map<String, String> = emptyMap(),
    ): List<String> = tool("files_outline", """{"path": "$path"}""", environment).lines().drop(1)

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
        for (row in tool("files_find_references", """{"name": "$name", "file": "$file", "line": $line}""").lines()) {
            if (row.endsWith(".java")) {
                path = row
            } else if (row.startsWith("  ")) {
                rows.getOrPut(path) { mutableListOf() } += row.trim().replace(Regex(": .* — "), ": ")
            }
        }
        return rows
    }

    private companion object {
        const val STORE = "src/demo/Store.java"
        const val USER = "src/demo/User.java"
        const val BASE = "src/demo/Base.java"
        const val CLOCK = "src/demo/Clock.java"
        const val OTHER_STORE = "src/other/Store.java"
        const val DEMO = "package demo;"
        const val A_USER = "class User {"
        const val SAVE = "Store.save"
        const val FALSE = "False"
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")
    }
}
