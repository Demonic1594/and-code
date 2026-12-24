package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a name of Java means by the language's own rules, in the tools that follow uses (`andcode-files-graph.py`): nested
 * types and what hands them down, `Outer.super`, interfaces, and the methods of an object without a name.
 */
class FilesSyntaxJavaNamesScriptTest : FilesJavaProject() {
    @Test
    fun `a value whose type is written with the class around it, or with its package, is of that type`() {
        write("src/demo/Holder.java", DEMO, "public class Holder {", "    public static class Part { public void turn() {} }", "}")
        write(USER, DEMO, A_USER, "    void one(Holder.Part part) { part.turn(); }", "}")
        write("src/far/Far.java", FAR, "class Far {", "    void two(demo.Holder.Part part) { part.turn(); }", "}")
        write("src/far/Holder.java", FAR, "class Holder {", "    static class Part { void turn() {} }", "}")
        assertEquals(listOf("3 exact: User.one", "3 exact: Far.two"), callers("demo.Holder.Part.turn"))
        assertEquals(emptyList<String>(), callers("far.Holder.Part.turn"))
        rename("demo.Holder.Part.turn", "spin")
        assertTrue(read(USER).contains("part.spin()"))
    }

    @Test
    fun `what a method returns says what the next call is one of`() {
        write(TABLE, DEMO, "class Table {", "    static Table of(int size) { return null; }", "    Table self() { return this; }", "}")
        write(USER, DEMO, A_USER, "    Table one(Table table) { return table.self().of(6); }", "}")
        rename("Table.of", "with")
        assertTrue(read(USER).contains("table.self().with(6)"))
    }

    @Test
    fun `a nested type is inherited, and an import of all that a class has brings it in`() {
        write(TABLE, DEMO, "public class Table {", "    public static class Cell {}", "}")
        write("src/demo/Sheet.java", DEMO, "class Sheet extends Table {", "    Cell make() { return new Cell(); }", "}")
        write("src/far/Far.java", FAR, "import demo.Table.*;", "class Far {", "    Object two() { return new Cell(); }", "}")
        write("src/demo/Lone.java", DEMO, "class Lone {", "    static class Cell {}", "    Cell three() { return new Cell(); }", "}")
        write("src/demo/Near.java", DEMO, "class Near {", "    Object four(Sheet.Cell it) { return it; }", "}")
        assertEquals(listOf("3 exact: Near.four (use)", "3 exact: Sheet.make (use)", "4 exact: Far.two"), callers("Table.Cell"))
        assertEquals(listOf("4 exact: Lone.three (use)"), callers("Lone.Cell"))
        rename("Table.Cell", "Box")
        assertTrue(read("src/demo/Sheet.java").contains("Box make() { return new Box(); }"))
        assertTrue(read("src/demo/Lone.java").contains("Cell three()"))
    }

    @Test
    fun `super after a class is what that class stands on`() {
        write(
            USER,
            DEMO,
            "class Job { void step() {} }",
            "class Plan { void step() {} }",
            "class User extends Plan {",
            "    Job one = new Job() { void go() { User.super.step(); } };",
            "    class In extends Job {",
            "        void two() { User.super.step(); }",
            "        void three() { super.step(); }",
            "        Runnable four() { return User.super::step; }",
            "    }",
            "}",
        )
        val said = callers("Plan.step")
        assertEquals(listOf("5 exact: User.one.go", "7 exact: User.In.two", "9 exact: User.In.four (ref)"), said)
        assertEquals(listOf("8 exact: User.In.three"), callers("Job.step"))
        rename("Plan.step", "leap")
        assertTrue(read(USER).contains("void two() { User.super.leap(); }"))
        assertTrue(read(USER).contains("void three() { super.step(); }"))
    }

    @Test
    fun `a static method of an interface is not inherited`() {
        write(
            USER,
            DEMO,
            A_USER,
            "    interface Sink { static void open() {} }",
            "    static void open() {}",
            "    static class Pipe implements Sink {",
            "        void go() { open(); }",
            "    }",
            "}",
        )
        assertEquals(listOf("6 exact: User.Pipe.go"), callers("User.open"))
        assertEquals(emptyList<String>(), callers("User.Sink.open"))
    }

    @Test
    fun `a name that no class around has is what a static import brings in`() {
        for (name in listOf("Tools", "Others")) {
            val methods = "public static int size() { return 1; } public static int none() { return 1; }"
            write("src/far/$name.java", FAR, "public class $name { $methods }")
        }
        write(
            USER,
            DEMO,
            "import static far.Tools.size;",
            "import static far.Others.*;",
            A_USER,
            "    int one() { return size(); }",
            "    int two() { return none(); }",
            "}",
            "class Held extends java.util.ArrayList<String> {",
            "    int three() { return size(); }",
            "}",
        )
        // What a class of a library hands down comes first, and is not known.
        assertEquals(listOf("5 exact: User.one", "9 likely: Held.three"), callers("Tools.size").sorted())
        assertEquals(listOf("6 likely: User.two"), callers("Others.none"))
        assertEquals(emptyList<String>(), callers("Others.size") + callers("Tools.none"))
    }

    @Test
    fun `a rename leaves alone what a static import brings in from another class`() {
        write("src/far/Tools.java", FAR, "public class Tools { public static int twice(int it) { return it; } }")
        write("src/demo/Hook.java", DEMO, "interface Hook { default void twice() {} }")
        write("src/demo/Child.java", DEMO, "class Child extends User implements Hook {}")
        write(USER, DEMO, "import static far.Tools.twice;", A_USER, "    int one() { return twice(1); }", "}")
        rename("Hook.twice", "again")
        assertTrue(read(USER).contains("return twice(1);"))
    }

    @Test
    fun `a method of an object in a field is none of the class around it`() {
        write(
            USER,
            DEMO,
            A_USER,
            "    void run() {}",
            "    void work() {}",
            "    final Runnable task = new Runnable() {",
            "        public void run() { User.this.run(); work(); }",
            "    };",
            "}",
        )
        write("src/demo/Caller.java", DEMO, "class Caller {", "    void go(User user) { user.run(); }", "}")
        assertEquals(listOf("3 exact: Caller.go", "6 exact: User.task.run"), callers("User.run"))
        assertEquals(listOf("6 exact: User.task.run"), callers("User.work", depth = 2))
    }

    @Test
    fun `what was read by line pattern is read again once the grammar is there`() {
        write("src/demo/Shape.java", DEMO, "interface Shape {", "    double area();", "}")
        write(USER, DEMO, A_USER, "    double one(Shape shape) { return shape.area(); }", "}")
        val asked =
            listOf(
                "graph = m.HANDLERS['files_impact'].__globals__",
                "print(sorted(s['n'] for s in next(iter(graph['models_for'](['src/demo/Shape.java']).values()))['syms']))",
            )
        val without = listOf("import sys", "sys.modules['tree_sitter_java'] = None")
        assertEquals("['Shape']", python(asked, before = without))
        assertEquals("['Shape', 'area']", python(asked))
        assertEquals(listOf("3 exact: User.one"), callers("Shape.area"))
    }

    private fun rename(
        symbol: String,
        name: String,
    ) = tool("files_rename_symbol", """{"symbol": "$symbol", "new_name": "$name", "dry_run": false}""")

    private companion object {
        const val FAR = "package far;"
        const val USER = "src/demo/User.java"
        const val TABLE = "src/demo/Table.java"
        const val A_USER = "class User {"
    }
}
