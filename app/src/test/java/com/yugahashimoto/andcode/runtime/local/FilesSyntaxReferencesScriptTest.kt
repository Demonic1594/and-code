package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * References and callers resolved against the definitions the syntax tree gives (`andcode-files-graph.py`, from the
 * reading of andcode-files-syntax.py): where the guest has the tree, `files_find_references` lists the uses that reach
 * the definition, each with the definition using it, and `files_impact` places every call as the parse does. Skipped
 * where the host's python3 lacks tree-sitter or its Kotlin grammar.
 */
class FilesSyntaxReferencesScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
    }

    @Test
    fun `references list the uses that reach the definition, each with the definition using it`() {
        writeBook()
        assertEquals(
            listOf(
                "4 use(s) of 'title' (asked as Book.title) in 1 file(s)",
                NOTE,
                BOOK,
                TITLE,
                TITLE_REFERENCE,
                "  10: return title() + make() + chapter(title())  — calls Book.title in Book.summary",
                "  14: fun cover(book: Book): String = book.title()  — calls Book.title in cover",
                // The parameter of that name in chapter's declaration, and the call of it: no use of the method.
                OTHERS,
            ),
            tool(REFERENCES, BOOK_TITLE).lines(),
        )
        // With every line asked for, each is listed, and the parameter's is the one that says nothing.
        assertEquals(
            listOf(
                "5 use(s) of 'title' (asked as Book.title) in 1 file(s)",
                NOTE_TEXT,
                BOOK,
                TITLE,
                "  6: fun chapter(title: String): String = title.uppercase()",
                TITLE_REFERENCE,
                "  10: return title() + make() + chapter(title())  — calls Book.title in Book.summary",
                "  14: fun cover(book: Book): String = book.title()  — calls Book.title in cover",
            ),
            tool(REFERENCES, """{"name": "Book.title", "text": true}""").lines(),
        )
    }

    @Test
    fun `without a tree every line that mentions the name is listed, as before`() {
        writeBook()
        assertEquals(
            listOf(
                "5 use(s) of 'title' (asked as Book.title) in 1 file(s)",
                "Language servers are off in AndCode's settings, so these are name matches, comments and strings included.",
                BOOK,
                TITLE,
                "  6: fun chapter(title: String): String = title.uppercase()",
                "  9: val make = ::title",
                "  10: return title() + make() + chapter(title())  — calls Book.title",
                "  14: fun cover(book: Book): String = book.title()  — calls Book.title",
            ),
            tool(REFERENCES, BOOK_TITLE, WITHOUT_TREES).lines(),
        )
    }

    @Test
    fun `the file and line given pick one definition among several of a name`() {
        kotlin(
            FILM,
            "class Film(private val director: String) {",
            "    fun title(): String = director",
            "",
            "    fun label(): String = title()",
            CLOSE,
        )
        writeBook()
        // The other definition of the name is listed as what it is; the lines that use it are counted, not listed.
        val expected =
            listOf(
                "3 use(s) of 'title' in 2 file(s)",
                noteOf(2),
                BOOK,
                "  4: [definition of Book.title] fun title(): String = name",
                FILM,
                "  4: [definition] fun title(): String = director",
                "  6: fun label(): String = title()  — calls Film.title in Film.label",
                leftOut(count = 4),
            )
        assertEquals(expected, tool(REFERENCES, """{"name": "title", "file": "src/demo/Film.kt"}""").lines())
        // A line inside one of the file's definitions tells them apart the same way.
        assertEquals(expected, tool(REFERENCES, """{"name": "title", "file": "src/demo/Film.kt", "line": 4}""").lines())
        // A file that defines nothing of the name leaves every use listed, each as whose, and says why.
        val none = tool(REFERENCES, """{"name": "title", "file": "src/demo/Report.kt"}""").lines()
        assertEquals("7 use(s) of 'title' in 2 file(s)", none[0])
        assertTrue(none.toString(), none.contains("  4: [definition of Book.title] fun title(): String = name"))
        assertTrue(none.toString(), none.contains(TITLE_REFERENCE))
        assertEquals(
            "The symbol index has no definition of 'title' in the file or on the line given; every use of it is listed.",
            none.last(),
        )
    }

    @Test
    fun `impact finds the caller inside a lambda, and none in a value of the name`() {
        kotlin(
            SENDER,
            "class Sender {",
            "    fun send(plan: Int): String {",
            "        val deliver: (Int) -> String = { callDeadline -> deliverWhenAllowed(plan, callDeadline) }",
            "        val count = plan + 1",
            "        return if (count > 0) deliver(0) else deliverWhenAllowed(1, 2)",
            CLOSE_INNER,
            "",
            "    private fun deliverWhenAllowed(plan: Int, callDeadline: Int): String = \"ok\"",
            "",
            "    fun count(): Int = 0",
            CLOSE,
        )
        val head = "Impact of method Sender.deliverWhenAllowed ($SENDER:10), callers to depth 2:"
        // The line patterns take the lambda's arrow for a member access: that call is left out as unlikely.
        val byPatterns = tool(IMPACT, """{"symbol": "Sender.deliverWhenAllowed"}""", WITHOUT_TREES).lines()
        assertEquals(head, byPatterns[0])
        assertEquals(
            listOf(
                "  $SENDER",
                "    7 exact: Sender.send — return if (count > 0) deliver(0) else deliverWhenAllowed(1, 2)",
            ),
            byPatterns.takeLast(3).dropLast(1),
        )
        assertEquals("Left out: 1 use(s) below min_confidence.", byPatterns.last())
        val byTree = tool(IMPACT, """{"symbol": "Sender.deliverWhenAllowed"}""").lines()
        assertEquals(head, byTree[0])
        assertEquals(
            listOf(
                "Depth 1, direct callers (break if the signature or behaviour changes):",
                "  $SENDER",
                "    5 exact: Sender.send — val deliver: (Int) -> String = { callDeadline -> deliverWhenAllowed(plan, callDeadline) }",
            ),
            byTree.takeLast(3),
        )
        // A value of the name in scope is what is read where it is read: no use of the method of that name.
        val count = "Impact of method Sender.count ($SENDER:12), callers to depth 2:"
        assertEquals(listOf(count, "No callers found."), tool(IMPACT, """{"symbol": "Sender.count"}""").lines())
        // The line patterns took the value's two lines for possible uses of the method.
        val counted = tool(IMPACT, """{"symbol": "Sender.count"}""", WITHOUT_TREES).lines()
        assertEquals("Left out: 2 use(s) below min_confidence.", counted.last())
    }

    @Test
    fun `a definition asked about is the tree's on a cold cache, whatever the call spent finding its file`() {
        // The tree budget is spent on the first file a call reads, which only mentions the name here: the file that
        // defines it is answered by line pattern, which end the method at its parameter list, and read by tree then.
        kotlin(
            "src/demo/ACaller.kt",
            "class ACaller {",
            "    fun one() = Holder.make()",
            CLOSE,
        )
        kotlin(
            "src/demo/Holder.kt",
            "class Holder {",
            "    companion object Factory {",
            "        fun make(",
            "            plan: Int,",
            "        ): String =",
            "            \"ok\" + plan",
            CLOSE_INNER,
            CLOSE,
        )
        val reply = impactWithoutTreeBudget("Holder.Factory.make")
        assertTrue(reply, reply.startsWith("Impact of method Holder.Factory.make (src/demo/Holder.kt:5-8), callers to depth 2:"))
        // Weighed against the tree's one definition of the name, where the line patterns saw two.
        assertTrue(reply, reply.contains("    4 exact: ACaller.one — fun one() = Holder.make()"))
    }

    @Test
    fun `a member read of another type and a type named are no use of a function of that name`() {
        kotlin(FILM, "class Film(private val director: String)")
        kotlin(FACTORY, "fun Film(director: String): Film = Film(director)")
        kotlin(
            SHELF,
            "class Shelf(val films: List<Film>) {",
            "    fun size(): Int =",
            "        films.size",
            "",
            "    val count: Int get() = size()",
            CLOSE,
        )
        // The list's size is read inside the method of that name: a member read reaches no method.
        assertEquals(
            listOf(
                "2 use(s) of 'size' (asked as Shelf.size) in 1 file(s)",
                NOTE,
                SHELF,
                "  4: [definition] fun size(): Int =",
                "  7: val count: Int get() = size()  — calls Shelf.size in Shelf",
                leftOut("size"),
            ),
            tool(REFERENCES, """{"name": "Shelf.size"}""").lines(),
        )
        // The function is asked about by its file: the list's element type names the class, not the function.
        assertEquals(
            listOf(
                "2 use(s) of 'Film' in 2 file(s)",
                noteOf(3),
                FACTORY,
                "  3: [definition] fun Film(director: String): Film = Film(director)",
                FILM,
                "  3: [definition of Film] class Film(private val director: String)",
                leftOut("Film"),
            ),
            tool(REFERENCES, """{"name": "Film", "file": "src/demo/Factory.kt"}""").lines(),
        )
    }

    @Test
    fun `a function reference bound to a receiver reaches the method as surely as a call`() {
        kotlin(
            "src/demo/Ref.kt",
            "class Sender {",
            "    companion object {",
            "        fun pauseFor(session: String) = Unit",
            CLOSE_INNER,
            CLOSE,
            CLOSE,
            "",
            "class Voice(val token: String?) {",
            "    fun onShow() {",
            "        token?.let(Sender::pauseFor)",
            CLOSE_INNER,
            CLOSE,
        )
        // The grammar writes the reference as a navigation: a member read of the class would reach no method.
        val row = "    12 exact: Voice.onShow (ref) — token?.let(Sender::pauseFor)"
        assertEquals(row, tool(IMPACT, """{"symbol": "Sender.pauseFor"}""").lines().last())
        // The line patterns list it the same way.
        assertEquals(row, tool(IMPACT, """{"symbol": "Sender.pauseFor"}""", WITHOUT_TREES).lines().last())
    }

    @Test
    fun `in a file the grammar misread in part, what the tree does not hold is the line patterns' find`() {
        // The grammar makes an error node of the class on one line and of all that follows it.
        write("src/demo/Misread.kt", "package demo", "class D : I { companion object { const val A = 1 } }", "", "fun caller() = deliver()")
        kotlin("src/demo/Post.kt", "fun deliver(): String = \"ok\"")
        val impact = tool(IMPACT, """{"symbol": "deliver"}""").lines()
        assertEquals("    4 exact: caller — fun caller() = deliver()", impact.last())
        // For references the line is a call the patterns labelled, not one the tree found to be no use.
        assertEquals(
            listOf(
                "2 use(s) of 'deliver' in 2 file(s)",
                noteOf(2),
                "src/demo/Misread.kt",
                "  4: fun caller() = deliver()  — calls deliver",
                "src/demo/Post.kt",
                "  3: [definition] fun deliver(): String = \"ok\"",
            ),
            tool(REFERENCES, """{"name": "deliver"}""").lines(),
        )
    }

    @Test
    fun `a class is used by what stands before its member, by a qualified nested name and by an import`() {
        kotlin(
            DEFS,
            "class Holder {",
            "    companion object {",
            "        fun make(): Holder = Holder()",
            CLOSE_INNER,
            CLOSE,
            "",
            "enum class Color { RED }",
            "",
            "sealed class Outer {",
            "    class Inner : Outer()",
            CLOSE,
        )
        kotlin(
            USE,
            "import demo.Holder.make as build",
            "",
            "class Use(val color: Color) {",
            "    fun a(): Holder = Holder.make()",
            "    fun b(value: Outer): Boolean = value is Outer.Inner",
            CLOSE,
        )
        assertEquals(
            listOf(
                "4 use(s) of 'Holder' in 2 file(s)",
                noteOf(2),
                DEFS,
                "  3: [definition] class Holder {",
                "  5: fun make(): Holder = Holder()  — creates Holder in Holder.Companion.make",
                USE,
                "  3: import demo.Holder.make as build  — imports Holder",
                "  6: fun a(): Holder = Holder.make()  — uses Holder in Use.a",
            ),
            tool(REFERENCES, """{"name": "Holder"}""").lines(),
        )
        assertEquals(
            listOf(
                "2 use(s) of 'Color' in 2 file(s)",
                noteOf(2),
                DEFS,
                "  9: [definition] enum class Color { RED }",
                USE,
                "  5: class Use(val color: Color) {  — uses Color in Use",
            ),
            tool(REFERENCES, """{"name": "Color"}""").lines(),
        )
        // Kotlin reaches a nested class through the outer one without an import.
        assertEquals(
            listOf(
                "2 use(s) of 'Inner' (asked as Outer.Inner) in 2 file(s)",
                noteOf(2),
                DEFS,
                "  12: [definition] class Inner : Outer()",
                USE,
                "  7: fun b(value: Outer): Boolean = value is Outer.Inner  — uses Outer.Inner in Use.b",
            ),
            tool(REFERENCES, """{"name": "Outer.Inner"}""").lines(),
        )
        val impact = tool(IMPACT, """{"symbol": "Holder"}""").lines()
        assertEquals("    6 exact: Use.a (use) — fun a(): Holder = Holder.make()", impact.last())
    }

    @Test
    fun `a nested class is used through three names, and one of another class is not it, however that one is written`() {
        kotlin(
            "src/demo/Defs.kt",
            "sealed class Outer {",
            "    class Middle {",
            "        class Leaf",
            CLOSE_INNER,
            CLOSE,
            "",
            "sealed class PatchDiffState {",
            "    object Unavailable : PatchDiffState()",
            CLOSE,
        )
        kotlin(STATE, "sealed class RuntimeState {", "    object Unavailable : RuntimeState()", CLOSE)
        kotlin(
            USE,
            "import demo.RuntimeState.Unavailable",
            "import demo.RuntimeState as RS",
            "",
            "class Use(val patch: Outer.Middle.Leaf) {",
            "    fun a(value: Any): Boolean = value is Outer.Middle.Leaf",
            "    fun b(state: PatchDiffState): Boolean = state is PatchDiffState.Unavailable",
            "    fun c(state: RS): Boolean = state is RS.Unavailable",
            "    fun d(value: Any): Boolean = value is demo.RuntimeState.Unavailable",
            CLOSE,
        )
        // Every name of the type is a use of the class it names, reached through what precedes it.
        assertEquals(
            listOf(
                "3 use(s) of 'Leaf' (asked as Outer.Middle.Leaf) in 2 file(s)",
                noteOf(2),
                DEFS,
                "  5: [definition] class Leaf",
                USE,
                "  6: class Use(val patch: Outer.Middle.Leaf) {  — uses Outer.Middle.Leaf in Use",
                "  7: fun a(value: Any): Boolean = value is Outer.Middle.Leaf  — uses Outer.Middle.Leaf in Use.a",
            ),
            tool(REFERENCES, """{"name": "Outer.Middle.Leaf"}""").lines(),
        )
        // The file imports another class's Unavailable: a use written PatchDiffState.Unavailable is not it, whichever
        // way that other one is written in the file, by its import, through an alias, or with its package.
        assertEquals(
            listOf(
                "3 use(s) of 'Unavailable' (asked as PatchDiffState.Unavailable) in 3 file(s)",
                noteOf(3),
                DEFS,
                "  10: [definition] object Unavailable : PatchDiffState()",
                STATE,
                "  4: [definition of RuntimeState.Unavailable] object Unavailable : RuntimeState()",
                USE,
                "  8: fun b(state: PatchDiffState): Boolean = state is PatchDiffState.Unavailable" +
                    "  — likely uses PatchDiffState.Unavailable in Use.b",
                leftOut("Unavailable", 3),
            ),
            tool(REFERENCES, """{"name": "PatchDiffState.Unavailable"}""").lines(),
        )
        assertEquals(
            listOf(
                "5 use(s) of 'Unavailable' (asked as RuntimeState.Unavailable) in 3 file(s)",
                noteOf(3),
                DEFS,
                "  10: [definition of PatchDiffState.Unavailable] object Unavailable : PatchDiffState()",
                STATE,
                "  4: [definition] object Unavailable : RuntimeState()",
                USE,
                "  3: import demo.RuntimeState.Unavailable  — imports RuntimeState.Unavailable",
                "  9: fun c(state: RS): Boolean = state is RS.Unavailable  — uses RuntimeState.Unavailable in Use.c",
                "  10: fun d(value: Any): Boolean = value is demo.RuntimeState.Unavailable  — uses RuntimeState.Unavailable in Use.d",
                leftOut("Unavailable"),
            ),
            tool(REFERENCES, """{"name": "RuntimeState.Unavailable"}""").lines(),
        )
    }

    @Test
    fun `a reference written with a name alone reaches the member, whatever value of that name is in scope`() {
        kotlin(
            BOOK,
            "class Book {",
            "    fun title(): String = \"ok\"",
            "",
            "    fun refer(title: () -> Unit) {",
            "        val bound = ::title",
            CLOSE_INNER,
            CLOSE,
        )
        // The parameter carries the name; `::title` cannot refer to it, as a local is never referred to with `::`.
        assertEquals(
            listOf(
                "2 use(s) of 'title' (asked as Book.title) in 1 file(s)",
                NOTE,
                BOOK,
                "  4: [definition] fun title(): String = \"ok\"",
                "  7: val bound = ::title  — uses Book.title in Book.refer",
                OTHERS,
            ),
            tool(REFERENCES, BOOK_TITLE).lines(),
        )
    }

    /** What the reply says of the lines a tree found to be no use of [name], [count] of them. */
    private fun leftOut(
        name: String = "title",
        count: Int = 1,
    ): String = OTHERS.replace("'title'", "'$name'").replace("1 other", "$count other")

    /** The note where the tree read every file that mentions the name, [files] of them. */
    private fun noteOf(files: Int): String = NOTE.replace("1 of the 1 file(s)", "$files of the $files file(s)")

    private fun impactWithoutTreeBudget(symbol: String): String =
        python(
            "import json",
            "m.MODULES['andcode_files_graph'].TREE_BUDGET_S = 0.0",
            "request = {'name': 'files_impact', 'arguments': {'symbol': '$symbol'}}",
            "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
        )

    private fun kotlin(
        path: String,
        vararg lines: String,
    ) = write(path, "package demo", "", *lines)

    /** A method, a reference to it, a call through a declared type, and a parameter that carries its name. */
    private fun writeBook() {
        kotlin(
            BOOK,
            "class Book(val name: String) {",
            "    fun title(): String = name",
            "",
            "    fun chapter(title: String): String = title.uppercase()",
            "",
            "    fun summary(): String {",
            "        val make = ::title",
            "        return title() + make() + chapter(title())",
            CLOSE_INNER,
            CLOSE,
            "",
            "fun cover(book: Book): String = book.title()",
        )
    }

    private companion object {
        const val REFERENCES = "files_find_references"
        const val BOOK_TITLE = """{"name": "Book.title"}"""
        const val IMPACT = "files_impact"
        const val BOOK = "src/demo/Book.kt"
        const val FILM = "src/demo/Film.kt"
        const val SENDER = "src/demo/Sender.kt"
        const val FACTORY = "src/demo/Factory.kt"
        const val DEFS = "src/demo/Defs.kt"
        const val STATE = "src/demo/RuntimeState.kt"
        const val USE = "src/demo/Use.kt"
        const val SHELF = "src/demo/Shelf.kt"

        /** The definition line of Book.title, and its reference in summary, as the reply lists them. */
        const val TITLE = "  4: [definition] fun title(): String = name"
        const val TITLE_REFERENCE = "  9: val make = ::title  — uses Book.title in Book.summary"

        /** Fixture lines that close a class or a function, and a block one level further in. */
        const val CLOSE = "    }"
        const val CLOSE_INNER = "        }"

        /** The server run as where the guest has no tree-sitter: every language answers by line pattern. */
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")

        /** What the reply says where the tree read every Kotlin file that mentions the name, and what it lists without text. */
        const val NOTE =
            "Language servers are off in AndCode's settings. Kotlin files were read from their syntax trees where the guest has them " +
                "(1 of the 1 file(s) here): only the uses that reach the definition are listed, each with the definition using it, " +
                "and the other lines that mention the name are counted at the end."

        /** The same with text: true. */
        const val NOTE_TEXT =
            "Language servers are off in AndCode's settings. Kotlin files were read from their syntax trees where the guest has them " +
                "(1 of the 1 file(s) here): every line that mentions the name is listed, each use with the definition it reaches " +
                "and the definition using it."

        /** What the reply says of the lines a tree found to be no use of the definition. */
        const val OTHERS =
            "1 other line(s) mention 'title' without reaching a listed definition (other symbols of that name, comments, " +
                "strings and KDoc links); pass text: true to list them."
    }
}
