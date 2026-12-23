package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Kotlin definitions read from the file's syntax tree (`andcode-files-syntax.py`): what a parse sees and
 * the line patterns cannot, what stays as the patterns read it where the grammar misreads a file or the
 * guest has no tree-sitter, the call graph built from the same definitions, and the packages AndCode
 * installs for a guest being read where Python has none of its own. Skipped where the host's python3
 * lacks tree-sitter or its Kotlin grammar.
 */
class FilesSyntaxTreeScriptTest : FilesScriptProject() {
    @Before
    fun needsTrees() {
        assumeTrue("needs tree-sitter and its Kotlin grammar", starts("python3", "-I", "-c", "import tree_sitter, tree_sitter_kotlin"))
    }

    @Test
    fun `an outline lists what the line patterns cannot see, each where the source declares it`() {
        writeShapes()
        assertEquals(
            listOf(
                "src/demo/Shape.kt (14 symbols)",
                "variable LIMIT  [3-3]  const val LIMIT = 3",
                "interface Shape  [5-8]  interface Shape {",
                "  property area  [6-6]  val area: Double",
                "  method scale  [7-7]  fun scale(factor: Double): Shape",
                "class Square  [10-27]  data class Square(",
                "  property side  [11-11]  val side: Double,",
                "  property area  [13-14]  override val area: Double",
                "  property scaled  [16-17]  var scaled = false",
                "  method scale  [19-20]  override fun scale(factor: Double): Shape =",
                "  method a test name  [22-22]  fun `a test name`() = area",
                "  object Companion  [24-26]  companion object {",
                "    method unit  [25-25]  fun unit() = Square(1.0)",
                "object Shapes  [29-31]  object Shapes {",
                "  method all  [30-30]  fun all() = listOf(Square(2.0))",
            ),
            outline(SHAPES),
        )
    }

    @Test
    fun `a property, a value and a companion's member are found, by the names Kotlin reaches them by`() {
        writeShapes()
        val unit = "src/demo/Shape.kt:25: method unit in Square.Companion  fun unit() = Square(1.0)"
        val found =
            mapOf(
                "area" to
                    listOf(
                        "2 definition(s) of 'area'",
                        "src/demo/Shape.kt:6: property area in Shape  val area: Double",
                        "src/demo/Shape.kt:13: property area in Square  override val area: Double",
                    ),
                LIMIT to listOf("1 definition(s) of '$LIMIT'", "src/demo/Shape.kt:3: variable $LIMIT  const val LIMIT = 3"),
                // An unnamed companion object's members are reached through the class, and through Companion.
                "Square.unit" to listOf("1 definition(s) of 'Square.unit'", unit),
                "Square.Companion.unit" to listOf("1 definition(s) of 'Square.Companion.unit'", unit),
                "Companion.unit" to listOf("1 definition(s) of 'Companion.unit'", unit),
                // A name written in backticks is found as the source spells it and as the outline lists it.
                "Square.`a test name`" to
                    listOf(
                        "1 definition(s) of 'Square.`a test name`'",
                        "src/demo/Shape.kt:22: method a test name in Square  fun `a test name`() = area",
                    ),
                "a test name" to
                    listOf(
                        "1 definition(s) of 'a test name'",
                        "src/demo/Shape.kt:22: method a test name in Square  fun `a test name`() = area",
                    ),
                "Shapes.all" to
                    listOf(
                        "1 definition(s) of 'Shapes.all'",
                        "src/demo/Shape.kt:30: method all in Shapes  fun all() = listOf(Square(2.0))",
                    ),
            )
        for ((name, expected) in found) {
            assertEquals(name, expected, find(name).lines())
        }
        assertEquals(
            listOf(
                "2 definition(s) of 'scale'",
                "src/demo/Shape.kt:7: method scale in Shape  fun scale(factor: Double): Shape",
                "src/demo/Shape.kt:19: method scale in Square  override fun scale(factor: Double): Shape =",
            ),
            tool(FIND, """{"name": "scale", "kind": "method"}""").lines(),
        )
        assertEquals("No definition of 'area' found under ${project.canonicalPath}.", tool(FIND, """{"name": "area", "kind": "method"}"""))
    }

    @Test
    fun `a definition is read to the line the parse ends it at`() {
        writeShapes()
        val heads =
            listOf(
                "Square.scale" to "== src/demo/Shape.kt:19-20 method Square.scale (2 lines)",
                "Square.scaled" to "== src/demo/Shape.kt:16-17 property Square.scaled (2 lines)",
                "Square.unit" to "== src/demo/Shape.kt:25-25 method Square.Companion.unit (1 lines)",
                LIMIT to "== src/demo/Shape.kt:3-3 variable LIMIT (1 lines)",
                "`a test name`" to "== src/demo/Shape.kt:22-22 method Square.a test name (1 lines)",
            )
        for ((name, head) in heads) {
            assertEquals(name, head, tool(READ, """{"name": "$name"}""").lines()[0])
        }
    }

    @Test
    fun `the call graph places a call in the function the line patterns cannot name`() {
        kotlin("src/demo/Maths.kt", "class Maths {", "    fun double(x: Int) = x * 2", "", "    fun `doubles a number`() = double(21)", "}")
        val impact = tool(IMPACT, """{"symbol": "Maths.double"}""").lines()
        assertTrue(impact.toString(), impact.any { it.startsWith("1 caller(s) in 1 file(s), 0 in tests (") })
        assertEquals("    6 exact: Maths.doubles a number — fun `doubles a number`() = double(21)", impact.last())
        // Without a tree the caller was the class around the call.
        val pattern = tool(IMPACT, """{"symbol": "Maths.double"}""", WITHOUT_TREES)
        assertTrue(pattern, pattern.contains("6 exact: Maths — fun `doubles a number`() = double(21)"))
    }

    @Test
    fun `without a tree the line patterns answer as before`() {
        writeShapes()
        assertEquals(
            listOf(
                "src/demo/Shape.kt (7 symbols)",
                "interface Shape  [5-8]  interface Shape {",
                "  method scale  [7-7]  fun scale(factor: Double): Shape",
                "class Square  [10-27]  data class Square(",
                "  method scale  [19-26]  override fun scale(factor: Double): Shape =",
                "  method unit  [25-25]  fun unit() = Square(1.0)",
                "object Shapes  [29-31]  object Shapes {",
                "  method all  [30-30]  fun all() = listOf(Square(2.0))",
            ),
            outline(SHAPES, WITHOUT_TREES),
        )
        assertEquals(
            listOf("1 definition(s) of 'unit'", "src/demo/Shape.kt:25: method unit in Square  fun unit() = Square(1.0)"),
            find("unit", WITHOUT_TREES).lines(),
        )
        for (name in listOf("area", LIMIT)) {
            assertEquals("No definition of '$name' found under ${project.canonicalPath}.", find(name, WITHOUT_TREES))
        }
        // A form feed ends no line, for the patterns as for the parse.
        write(ODD, "package demo", "", "class Odd {\n\u000C    fun f() = 1", "}")
        assertEquals("  method f  [4-4]  fun f() = 1", outline(ODD).last())
        assertEquals(outline(ODD, WITHOUT_TREES), outline(ODD))
    }

    @Test
    fun `where the grammar misreads a declaration the line patterns add it, and the rest is read by tree`() {
        // Two annotations of their own before a modified function, and a declaration after it: the grammar
        // takes the function for an annotated expression. The rest of the file is read by tree as usual.
        kotlin(
            PREVIEWS,
            "const val PREVIEW_COUNT = 2",
            "",
            "@Preview",
            "@Composable",
            "private fun CardPreview() {",
            "    Card()",
            "}",
            "",
            "private fun helper() = 1",
        )
        assertEquals(
            listOf(
                "src/demo/Previews.kt (3 symbols)",
                "variable PREVIEW_COUNT  [3-3]  const val PREVIEW_COUNT = 2",
                "function CardPreview  [7-9]  private fun CardPreview() {",
                "function helper  [11-11]  private fun helper() = 1",
            ),
            outline(PREVIEWS),
        )
        // Members on one line with the closing brace are an error node: the file answers as the patterns read it.
        kotlin(BROKEN, "class D : I { companion object { const val A = 1 } }", "", "fun other() = D.A")
        assertEquals(outline(BROKEN, WITHOUT_TREES), outline(BROKEN))
    }

    @Test
    fun `a member of a companion object is called through its class, in lookups and in the call graph`() {
        // However the object is named, Kotlin reaches its members as Outer.member; the tree scopes them under the object.
        writeHolder()
        kotlin(USE, "class Use {", "    fun one() = Holder.make()", "}")
        assertEquals(
            listOf("src/demo/Holder.kt:5: method make in Holder.Factory  fun make() = Holder()"),
            find("Holder.make").lines().drop(1),
        )
        for (name in listOf("Factory.make", "Holder.Factory.make")) {
            assertEquals(name, find("Holder.make"), find(name).replace("'$name'", "'Holder.make'"))
        }
        val impact = tool(IMPACT, """{"symbol": "Holder.make", "min_confidence": "exact"}""").lines()
        assertTrue(impact.toString(), impact.any { it.startsWith("1 caller(s) in 1 file(s), 0 in tests (") })
        assertEquals("    4 exact: Use.one — fun one() = Holder.make()", impact.last())
        // The rename follows the call the graph ties to the definition.
        val rename = tool(RENAME, """{"symbol": "Holder.make", "new_name": "create"}""").lines()
        assertTrue(
            rename.toString(),
            rename.contains(
                "Rename method Holder.Factory.make (src/demo/Holder.kt:5) to create: 2 occurrence(s) in 2 file(s) (2 exact, 0 likely).",
            ),
        )
        assertTrue(rename.toString(), rename.contains("+    fun one() = Holder.create()"))
    }

    @Test
    fun `a rename follows the import that names a companion's member by its class`() {
        // `import demo.Holder.make` brings in what the tree scopes as Holder.Factory.make: the line is renamed with it.
        writeHolder()
        kotlin(IMPORTED, "import demo.Holder.make", "", "fun two() = make()")
        val rename = tool(RENAME, """{"symbol": "Holder.make", "new_name": "create"}""").lines()
        assertTrue(
            rename.toString(),
            rename.contains(
                "Rename method Holder.Factory.make (src/demo/Holder.kt:5) to create: 3 occurrence(s) in 2 file(s) (3 exact, 0 likely).",
            ),
        )
        assertTrue(rename.toString(), rename.contains("+import demo.Holder.create"))
        assertTrue(rename.toString(), rename.contains("+fun two() = create()"))
    }

    @Test
    fun `a change is compared alike on both sides, whatever the call's tree budget`() {
        writeShapes()
        kotlin(OTHER, "class Other {", COMPANION, "        fun of() = Other()", COMPANION_END, "}")
        commitAll()
        writeShapes(unit = "Square(2.0)")
        kotlin(OTHER, "class Other {", COMPANION, "        fun of(text: String) = Other()", COMPANION_END, "}")
        // With no budget, the second file the call reaches is answered by line pattern, and so is its old version.
        val changes =
            python(
                "import json",
                "m.MODULES['andcode_files_graph'].TREE_BUDGET_S = 0.0",
                "request = {'name': 'files_impact', 'arguments': {}}",
                "print(m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']['content'][0]['text'])",
            )
        assertTrue(changes, changes.startsWith("Changes against HEAD: 2 changed and 0 removed definition(s) in 2 file(s)."))
    }

    @Test
    fun `a deleted file is read by tree while the call's budget lasts`() {
        kotlin(GONE, "class Gone {", COMPANION, "        fun of() = Gone()", COMPANION_END, "}")
        commitAll()
        File(project, GONE).delete()
        assertEquals(
            listOf(
                "Changes against HEAD: 0 changed and 3 removed definition(s) in 1 file(s).",
                "  src/demo/Gone.kt: removed Gone, Gone.Companion, Gone.Companion.of",
            ),
            tool(IMPACT, "{}").lines().take(2),
        )
    }

    /** A class whose companion object is named, with one member. */
    private fun writeHolder() {
        kotlin(HOLDER, "class Holder {", "    companion object Factory {", "        fun make() = Holder()", COMPANION_END, "}")
    }

    @Test
    fun `the map of a folder leaves a class's properties to the file's own outline`() {
        writeShapes()
        val map = tool(MAP, """{"path": "src/demo"}""")
        assertTrue(map, map.contains("  3: const val LIMIT = 3"))
        assertTrue(map, map.contains("    7: fun scale(factor: Double): Shape"))
        assertFalse(map, map.contains("val area: Double") || map.contains("val side: Double"))
    }

    @Test
    fun `a change in a member of a companion object is one change, read the same way before and after`() {
        writeShapes()
        kotlin(USE, "class Use {", "    fun one() = Square.unit()", "}")
        commitAll()
        // Before and after are both read by tree: the definition keeps its key, so it is changed, not removed and added.
        writeShapes(unit = "Square(2.0)")
        val changes = tool(IMPACT, "{}").lines()
        assertEquals("Changes against HEAD: 1 changed and 0 removed definition(s) in 1 file(s).", changes[0])
        assertEquals("  src/demo/Shape.kt: changed Square.Companion.unit", changes[1])
        assertEquals("    4 exact: Use.one — fun one() = Square.unit()", changes.last())
    }

    @Test
    fun `the packages AndCode installs for the guest are read where Python has none of its own`() {
        writeShapes()
        val bundle = folder.newFolder("syntax")
        // Laid out as the archive AndCode unpacks: the binding under the tag of the CPython it was built for.
        val located =
            python(
                "import os, sys, tree_sitter, tree_sitter_kotlin",
                "print(os.path.dirname(tree_sitter.__file__), os.path.dirname(tree_sitter_kotlin.__file__),",
                "      'cp%d%d' % sys.version_info[:2])",
            )
        val (binding, grammar, tag) = located.split(" ")
        File(binding).copyRecursively(File(bundle, "$tag/tree_sitter"), overwrite = true)
        File(grammar).copyRecursively(File(bundle, "tree_sitter_kotlin"), overwrite = true)
        val fromBundle = mapOf("ANDCODE_SYNTAX_HOME" to bundle.path)
        val noSitePackages =
            listOf("import sys", "sys.path[:] = [p for p in sys.path if 'site-packages' not in p and 'dist-packages' not in p]")
        val count =
            listOf(
                "import os, pathlib",
                "shapes = pathlib.Path('src/demo/Shape.kt')",
                "print(m.SYNTAX.languages(), len(m.symbols_for([shapes])[os.path.abspath(shapes)]))",
            )

        // Without the folder on the path, the patterns answer; with it, the tree does.
        assertEquals("() 7", python(count, before = noSitePackages))
        assertEquals("('kotlin',) 14", python(count, environment = fromBundle, before = noSitePackages))
        // Built for another CPython, it is nobody's.
        File(bundle, tag).renameTo(File(bundle, "cp01"))
        assertEquals("()", python("print(m.SYNTAX.languages())", environment = fromBundle, before = noSitePackages))
    }

    @Test
    fun `a symbol cache built without trees is not served with them`() {
        writeShapes()
        commitAll()
        tool(PROFILE, "{}", WITHOUT_TREES)
        find("scale", WITHOUT_TREES)
        assertTrue(find("area").startsWith("2 definition(s) of 'area'"))
        // The cache a server that left while its warmer saved may leave a temporary file beside; it is no cache.
        val caches =
            folder.root.walk()
                .filter { it.isFile && it.parentFile.name == "symbols" && it.extension == "json" && it.name != "work-trees.json" }
                .toList()
        assertEquals(caches.toString(), 1, caches.size)
        val cache = caches.single()
        val text = cache.readText()
        val trees = JSONObject(text).getJSONObject("built_with").getJSONArray("trees")
        val grammars = mapOf("java" to "java", "javascript" to "javascript", "kotlin" to "kotlin", "typescript" to "typescript")
        val read = grammars.filterValues { starts("python3", "-I", "-c", "import tree_sitter_$it") }.keys.toList()
        assertEquals(read, (0 until trees.length()).map { trees.getString(it) })
        assertFalse(text.contains("\"trees\": []"))
    }

    private fun outline(
        path: String,
        environment: Map<String, String> = emptyMap(),
    ): List<String> = tool(OUTLINE, """{"path": "$path"}""", environment).lines()

    private fun find(
        name: String,
        environment: Map<String, String> = emptyMap(),
    ): String = tool(FIND, """{"name": "$name"}""", environment)

    /** A Kotlin file of the fixture's package, without the lines of the package header. */
    private fun kotlin(
        path: String,
        vararg lines: String,
    ) = write(path, "package demo", "", *lines)

    /** A git repository of the project with everything committed, as the tools that diff against HEAD need. */
    private fun commitAll() {
        python(
            "import subprocess",
            "for args in (['init', '-q'], ['add', '-A'], ['-c', 'user.email=t@e', '-c', 'user.name=T', 'commit', '-q', '-m', 'init']):",
            "    subprocess.run(['git', *args], check=True)",
        )
    }

    private fun writeShapes(unit: String = "Square(1.0)") {
        kotlin(
            SHAPES,
            "const val LIMIT = 3",
            "",
            "interface Shape {",
            "    val area: Double",
            "    fun scale(factor: Double): Shape",
            "}",
            "",
            "data class Square(",
            "    val side: Double,",
            ") : Shape {",
            "    override val area: Double",
            "        get() = side * side",
            "",
            "    var scaled = false",
            "        private set",
            "",
            "    override fun scale(factor: Double): Shape =",
            "        copy(side = side * factor)",
            "",
            "    fun `a test name`() = area",
            "",
            COMPANION,
            "        fun unit() = $unit",
            COMPANION_END,
            "}",
            "",
            "object Shapes {",
            "    fun all() = listOf(Square(2.0))",
            "}",
        )
    }

    private companion object {
        const val OUTLINE = "files_outline"
        const val FIND = "files_find_symbol"
        const val READ = "files_read_symbol"
        const val IMPACT = "files_impact"
        const val PROFILE = "files_repo_profile"
        const val RENAME = "files_rename_symbol"
        const val HOLDER = "src/demo/Holder.kt"
        const val USE = "src/demo/Use.kt"
        const val ODD = "src/demo/Odd.kt"
        const val PREVIEWS = "src/demo/Previews.kt"
        const val IMPORTED = "src/demo/Imported.kt"
        const val OTHER = "src/demo/Other.kt"
        const val GONE = "src/demo/Gone.kt"
        const val MAP = "files_project_map"

        /** The lines a fixture's companion object opens and closes with. */
        const val COMPANION = "    companion object {"
        const val COMPANION_END = "    }"
        const val SHAPES = "src/demo/Shape.kt"
        const val LIMIT = "LIMIT"
        const val BROKEN = "src/demo/Broken.kt"

        /** The server run as where the guest has no tree-sitter: every language answers by line pattern. */
        val WITHOUT_TREES = mapOf("ANDCODE_SYNTAX" to "off")
    }
}
