package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which member a call of Java is of, in `andcode-files-graph.py`: what a class has from others by the rules of the language,
 * what a use can get at, and which overload takes what is given.
 */
class FilesSyntaxJavaMembersScriptTest : FilesJavaProject() {
    @Test
    fun `a field does not stand in the way of a method of its name`() {
        write(BASE, DEMO, A_BASE, "    int size() { return 1; }", "}")
        write(
            USER,
            DEMO,
            A_USER,
            "    private int size;",
            "    int one() { return size() + size; }",
            "    class In {",
            "        private int size;",
            "        int two() { return size(); }",
            "    }",
            "}",
        )
        assertEquals(listOf(ONE_AT_FOUR, "7 exact: User.In.two"), callers("Base.size"))
    }

    @Test
    fun `what a pattern matched is of that type only where it did, and a field in between hides a parameter`() {
        write(
            USER,
            DEMO,
            THE_USER,
            "    int text;",
            "    void only(int number) {}",
            "    void only(String text) {}",
            "    void one(Object any) { if (any instanceof String text) { only(text); } }",
            "    void two(Object any) { if (any instanceof String text) { text.trim(); } only(text); }",
            "    void three(Object any) { if (!(any instanceof String text)) { return; } only(text); }",
            "    void four(String text) { class In { int text; void in() { only(text); } } }",
            "}",
        )
        // The type of a field is not looked up: there each of them may be meant.
        val either = "9 exact: User.four.In.in"
        assertEquals(listOf("7 exact: User.two", either), callers("User.only", line = 4))
        assertEquals(listOf("6 exact: User.one", "7 exact: User.two", "8 exact: User.three", either), callers("User.only", line = 5))
    }

    @Test
    fun `a field of a class in a method hides a parameter of that method`() {
        write(BASE, DEMO, A_BASE, RUN, "}")
        write("src/demo/Next.java", DEMO, "class Next {", RUN, "}")
        write(
            USER,
            DEMO,
            THE_USER,
            "    void one(Base it) {",
            "        class In { Next it; void in() { it.run(); } }",
            "        it.run();",
            "    }",
            "}",
        )
        assertEquals(listOf("5 exact: User.one"), callers(BASE_RUN))
        assertEquals(listOf("4 exact: User.one.In.in"), callers(NEXT_RUN))
        tool("files_rename_symbol", """{"symbol": "$NEXT_RUN", "new_name": "go", "dry_run": false}""")
        assertTrue(read(USER).contains("it.go(); } }\n        it.run();"))
    }

    @Test
    fun `a pattern that is denied gives its name to what follows only where its branch leaves`() {
        write(BASE, DEMO, A_BASE, "    int run() { return 1; }", "}")
        write("src/demo/Next.java", DEMO, "class Next {", "    int run() { return 2; }", "}")
        write(
            USER,
            DEMO,
            THE_USER,
            "    Base it;",
            "    int one(Object any) { if (!(any instanceof Next it)) { return 0; } return it.run(); }",
            "    int two(Object any) { if (!(any instanceof Next it)) { any.hashCode(); } return it.run(); }",
            "}",
        )
        assertEquals(listOf(ONE_AT_FOUR), callers(NEXT_RUN))
        assertEquals(listOf(TWO_AT_FIVE), callers(BASE_RUN))
    }

    @Test
    fun `the value of a pattern is there only where the condition held`() {
        write(BASE, DEMO, A_BASE, "    int run() { return 1; }", "}")
        write("src/demo/Next.java", DEMO, "class Next {", "    int run() { return 2; }", "}")
        val fields =
            listOf(
                "any instanceof Next it ? 0 : it.run()",
                "!(any instanceof Next it) ? it.run() : 0",
                "any instanceof Next it || it.run() > 0 ? 1 : 0",
                "Math.max(any instanceof Next it ? 1 : 0, it.run())",
            )
        val values =
            listOf(
                "any instanceof Next it ? it.run() : 0",
                "!(any instanceof Next it) ? 0 : it.run()",
                "any instanceof Next it && it.run() > 0 ? 1 : 0",
                "!(any instanceof Next it) || it.run() > 0 ? 1 : 0",
            )
        val methods = (fields + values).mapIndexed { at, value -> "    int m$at(Object any) { return $value; }" }
        write(USER, (listOf(DEMO, THE_USER, "    Base it;") + methods + "}").joinToString("\n"))
        assertEquals((0..3).map { "${it + 4} exact: User.m$it" }, callers(BASE_RUN))
        assertEquals((4..7).map { "${it + 4} exact: User.m$it" }, callers(NEXT_RUN))
    }

    @Test
    fun `a static import may name a class that only inherits the method`() {
        write("src/far/Top.java", FAR, "public class Top {", "    public static void run() {}", "}")
        write("src/far/Low.java", FAR, "public class Low extends Top {}")
        write(BASE, DEMO, A_BASE, "}")
        write(USER, DEMO, "import static far.Low.run;", A_USER, "    void one() { run(); }", "}")
        write("src/demo/All.java", DEMO, "import static far.Low.*;", "class All {", "    void two() { run(); }", "}")
        assertEquals(listOf(ONE_AT_FOUR, "4 likely: All.two"), callers("Top.run"))
        write("src/far/Kit.java", FAR, "public class Kit {", "    public static Top top() { return null; }", "    public void go() {}", "}")
        write("src/far/Top.java", FAR, "public class Top {", "    public static void run() {}", "    public void walk() {}", "}")
        write("src/demo/Chain.java", DEMO, "import static far.Kit.*;", "class Chain {", "    void three() { top().walk(); }", "}")
        assertEquals(listOf("4 exact: Chain.three"), callers("Top.walk"))
    }

    @Test
    fun `what a package keeps to itself is no member in another one`() {
        write("src/far/Top.java", FAR, "public class Top {", RUN, "    protected void go() {}", "}")
        write(
            USER,
            DEMO,
            A_USER,
            RUN,
            "    class In extends far.Top {",
            "        void one() { run(); go(); }",
            "    }",
            "}",
        )
        assertEquals(listOf("5 exact: User.In.one"), callers("User.run"))
        assertEquals(emptyList<String>(), callers("Top.run"))
        assertEquals(listOf("5 exact: User.In.one"), callers("Top.go"))
    }

    @Test
    fun `a class may have a name of any letters, and an interface below another goes first`() {
        write("src/far/Élan.java", FAR, "public class Élan {", "    public void run() {}", "}")
        write(USER, DEMO, "import far.Élan;", A_USER, "    void one(Élan it) { it.run(); }", "}")
        assertEquals(listOf(ONE_AT_FOUR), callers("Élan.run"))
        assertEquals(listOf("4 exact: User.one (use)"), callers("Élan"))
        write("src/demo/One.java", DEMO, "interface One {", "    default void hi() {}", "}")
        write("src/demo/Two.java", DEMO, "interface Two extends One {", "    default void hi() {}", "}")
        write("src/demo/Both.java", DEMO, "class Both implements One, Two {", "    void go() { hi(); }", "}")
        assertEquals(listOf("3 exact: Both.go"), callers("Two.hi"))
        assertEquals(emptyList<String>(), callers("One.hi"))
    }

    @Test
    fun `a type of Java's own is none of the project's that ends alike`() {
        write("src/demo/Many.java", DEMO, "interface Many {", "    interface Entry { int hashCode(); }", "}")
        write(
            USER,
            DEMO,
            "import java.util.Map;",
            THE_USER,
            "    int one(Map.Entry<String, String> it) { return it.hashCode(); }",
            "    int two(Many.Entry it) { return it.hashCode(); }",
            "}",
        )
        assertEquals(listOf(TWO_AT_FIVE), callers("Many.Entry.hashCode"))
        // What stands on the project's own is no more one of Java's, and what stands on Java's may be.
        write("src/demo/Mine.java", DEMO, "class Mine implements Many.Entry {", "    public int hashCode() { return 1; }", "}")
        val body = "    public int hashCode() { return 1; }"
        write("src/demo/Its.java", DEMO, "import java.util.Map;", "abstract class Its implements Map.Entry<String, String> {", body, "}")
        assertEquals(listOf("5 likely: User.two"), callers("Mine.hashCode"))
        assertEquals(listOf("4 likely: User.one"), callers("Its.hashCode"))
    }

    @Test
    fun `a value of a type parameter has what the type it extends has`() {
        write(BASE, DEMO, A_BASE, RUN, "}")
        write(
            USER,
            DEMO,
            "class User<T extends Base> {",
            "    T held;",
            "    void one(java.util.List<T> all) { for (T each : all) { each.run(); } }",
            "    <R extends Base> void two(R it) { it.run(); held.run(); }",
            "    <R> void three(R it) { it.hashCode(); }",
            "    void show(CharSequence... all) {}",
            "    void show(Object all) {}",
            "    void four(String[] all) { show(all); }",
            "}",
        )
        assertEquals(listOf(ONE_AT_FOUR, TWO_AT_FIVE), callers(BASE_RUN))
        assertEquals(listOf("9 exact: User.four"), callers("User.show", line = 7))
        assertEquals(emptyList<String>(), callers("User.show", line = 8))
    }

    @Test
    fun `Java looks for a method without boxing first, then with it, and last for any number of arguments`() {
        write(
            USER,
            DEMO,
            A_USER,
            "    void put(long it) {}",
            "    void put(Integer it) {}",
            "    void put(Object it) {}",
            "    void put(int... it) {}",
            "    void one() { put(1); }",
            "    void two() { put(\"x\"); }",
            "    void three() { put(1, 2); }",
            "    void four(boolean it) { put(it); }",
            "}",
        )
        assertEquals(listOf("7 exact: User.one"), callers(PUT, line = 3))
        assertEquals(emptyList<String>(), callers(PUT, line = 4))
        assertEquals(listOf("8 exact: User.two", "10 exact: User.four"), callers(PUT, line = 5))
        assertEquals(listOf("9 exact: User.three"), callers(PUT, line = 6))
    }

    private companion object {
        const val USER = "src/demo/User.java"
        const val BASE = "src/demo/Base.java"
        const val A_USER = "class User extends Base {"
        const val A_BASE = "class Base {"
        const val FAR = "package far;"
        const val ONE_AT_FOUR = "4 exact: User.one"
        const val RUN = "    void run() {}"
        const val BASE_RUN = "Base.run"
        const val NEXT_RUN = "Next.run"
        const val THE_USER = "class User {"
        const val TWO_AT_FIVE = "5 exact: User.two"
        const val PUT = "User.put"
    }
}
