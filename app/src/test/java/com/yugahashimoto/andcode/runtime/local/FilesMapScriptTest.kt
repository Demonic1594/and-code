package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * files_project_map of a project whose files have no room in one reply: which of them it shows, what of each, and
 * what it says of the rest. Skipped where python3 or ripgrep is missing.
 */
class FilesMapScriptTest : FilesScriptProject() {
    @Test
    fun `where a Kotlin project starts comes first, then what most files import, then the folders of the rest`() {
        needsRipgrep()
        app()

        val map = tool(MAP, FOUR)

        assertEquals(
            """
            10 source files under . (4 shown: where it starts, then what most others import; of each its first definitions)
            app/src/main/kotlin/demo/DemoApplication.kt
              3: class DemoApplication
            app/src/main/kotlin/demo/data/Store.kt (imported by 3)
              3: class Store {
                4: fun first() = 1
                5: fun second() = 2
                6: fun third() = 3
                7: fun fourth() = 4
                8: fun fifth() = 5
                9: fun sixth() = 6
                10: fun seventh() = 7
                11: fun eighth() = 8
                12: private fun ninth() = 9
            app/src/main/kotlin/demo/ui/Text.kt (imported by 1)
              3: fun text() = 1
              4: private fun inner() = 2
            app/src/main/kotlin/demo/data/Rows.kt
              3: private fun rows() = 1
            Not shown, by folder (pass one as path for its map):
              app/ (1)
              app/src/main/kotlin/demo/ui/ (3)
              app/src/test/kotlin/demo/ (2)
            """.trimIndent(),
            map,
        )
    }

    @Test
    fun `the map keeps to its budget and says what it left out`() {
        needsRipgrep()
        app()

        val map = tool(MAP, """{"max_chars": 700}""")

        assertTrue(map, map.length <= 700)
        assertTrue(map, map.contains("DemoApplication.kt") && map.contains("Not shown, by folder") && map.contains("  app/src/"))
        assertFalse(map, map.contains("cut at"))
        val whole = tool(MAP, NOTHING)
        assertTrue(whole, whole.startsWith("10 source files under .\napp/build.gradle.kts\n") && !whole.contains("Not shown"))
    }

    @Test
    fun `without ripgrep the map is the same, or by path where counting takes too long`() {
        app()
        val bare = mapOf("PATH" to folder.newFolder("bare").path)

        assertEquals(tool(MAP, FOUR), tool(MAP, FOUR, bare))
        val map =
            python(
                "import os",
                "os.chdir(r'''${project.canonicalPath}''')",
                "m._rg, m.IMPORTS_BUDGET_S = lambda: None, -1",
                "print(m.tool_project_map({'max_files': 2}))",
            )
        assertTrue(map, map.contains("(2 shown: where it starts, then by path, as counting imports takes too long without ripgrep;"))
        assertTrue(map, map.contains("DemoApplication.kt\n  3: class DemoApplication\napp/src/main/kotlin/demo/data/Rows.kt\n"))
    }

    @Test
    fun `what has no room at first gets what is left of it, the files that come first before the others`() {
        File(project, "src").deleteRecursively()
        for (name in listOf("a", "b", "c")) {
            write("$name.py", (0 until 40).joinToString("\n") { "def ${name}_$it(): pass" })
        }
        val whole = tool(MAP, NOTHING)
        val shown = { limit: Int ->
            val map = tool(MAP, """{"max_chars": $limit}""")
            assertTrue(map, map.length <= limit)
            listOf("a", "b", "c").map { name -> Regex("def ${name}_").findAll(map).count() }
        }

        assertEquals(listOf(40, 40, 40), shown(whole.length))
        assertEquals(listOf(40, 40, 32), shown(whole.length - 1))
        assertEquals(listOf(32, 16, 16), shown(whole.length * 3 / 5))
    }

    @Test
    fun `a file with nothing in it takes no other's place, but one where the program starts is named`() {
        needsRipgrep()
        File(project, "src").deleteRecursively()
        for (folder in listOf("a", "b")) {
            write("src/$folder/index.ts", "export * from './one'")
            write("src/$folder/one.ts", "import { x } from '../a'", "import { y } from '../b'", "export function one() {}")
        }
        write("src/main.ts", "createApp(App).mount('#app')")
        write("src/Sizes.kt", "package src", "", "val Small = 1")
        write("src/Use.kt", "package use", "", "import src.Small", "", "fun use() = Small")

        val map = tool(MAP, FOUR)

        assertEquals(
            """
            7 source files under . (4 shown: where it starts, then what most others import; of each its first definitions)
            src/main.ts (no symbols found)
            src/Sizes.kt (imported by 1)
              3: val Small = 1
            src/a/one.ts (imported by 1)
              3: export function one() {}
            src/b/one.ts (imported by 1)
              3: export function one() {}
            Not shown, by folder (pass one as path for its map):
              src/ (1)
              src/a/ (1)
              src/b/ (1)
            """.trimIndent(),
            // Without a tree a Kotlin value is no definition, and the file is named alone.
            map.replace("Sizes.kt (no symbols found) (imported by 1)\n", "Sizes.kt (imported by 1)\n  3: val Small = 1\n"),
        )
    }

    @Test
    fun `the folders with the most source code are told apart furthest`() {
        val rows =
            python(
                "parts = (('chat', 9), ('data', 5), ('ui', 2), ('di', 1))",
                "names = [f'app/src/main/kotlin/{part}/{at}.kt' for part, count in parts for at in range(count)]",
                "names += [f'app/src/test/kotlin/{part}/{at}Test.kt' for part in ('chat', 'data', 'ui') for at in range(9)] + ['run.py']",
                "for most in (1, 3, 5, 40):",
                "    rows = m._by_folder(names, most)",
                "    print(sum(count for _, count in rows), *(f'{folder}={count}' for folder, count in rows))",
            )

        assertEquals(
            """
            45 .=45
            45 .=1 app/src/main/kotlin/=17 app/src/test/kotlin/=27
            45 .=1 app/src/main/kotlin/=8 app/src/main/kotlin/chat/=9 app/src/test/kotlin/=18 app/src/test/kotlin/ui/=9
            """.trimIndent(),
            rows.lines().take(3).joinToString("\n"),
        )
        assertEquals(8, rows.lines().last().split(" ").count { "=" in it })
    }

    private fun app() {
        File(project, "src").deleteRecursively()
        write("app/build.gradle.kts", "fun version() = 1")
        write("app/src/main/kotlin/demo/DemoApplication.kt", DEMO, "", "class DemoApplication")
        write(
            "app/src/main/kotlin/demo/data/Store.kt",
            "package demo.data",
            "",
            "class Store {",
            "    fun first() = 1",
            "    fun second() = 2",
            "    fun third() = 3",
            "    fun fourth() = 4",
            "    fun fifth() = 5",
            "    fun sixth() = 6",
            "    fun seventh() = 7",
            "    fun eighth() = 8",
            "    private fun ninth() = 9",
            "}",
        )
        write("app/src/main/kotlin/demo/data/Rows.kt", "package demo.data", "", "private fun rows() = 1")
        write("app/src/main/kotlin/demo/ui/Text.kt", UI, "", "fun text() = 1", "private fun inner() = 2")
        // The library's Text, not the project's.
        write("app/src/main/kotlin/demo/ui/Page.kt", UI, "", "import androidx.compose.material3.Text", STORE, "fun page() = 1")
        write("app/src/main/kotlin/demo/ui/List.kt", UI, "", STORE, "fun list() = 1")
        write("app/src/main/kotlin/demo/ui/Side.kt", UI, "", "fun side() = 1")
        write("app/src/test/kotlin/demo/StoreTest.kt", DEMO, "", STORE, "import demo.ui.Text", "class StoreTest")
        write("app/src/test/kotlin/demo/AppTest.kt", DEMO, "", "class AppTest")
    }

    private fun needsRipgrep() = assumeTrue("needs ripgrep", starts("rg", "--version"))

    private companion object {
        const val MAP = "files_project_map"
        const val NOTHING = "{}"
        const val FOUR = """{"max_files": 4}"""
        const val DEMO = "package demo"
        const val UI = "package demo.ui"
        const val STORE = "import demo.data.Store"
    }
}
