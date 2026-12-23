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
        assumeTrue(NEEDS, starts("rg", "--version"))
        app()

        val map = tool(MAP, """{"max_files": 4}""")

        assertEquals(
            """
            10 source files under . (4 shown: where it starts, then what most others import; at most 8 definitions each)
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
              … 3 more
            app/src/main/kotlin/demo/ui/Text.kt (imported by 1)
              3: fun text() = 1
              … 1 more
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
        assumeTrue(NEEDS, starts("rg", "--version"))
        app()

        val map = tool(MAP, """{"max_chars": 700}""")

        assertTrue(map, map.length <= 700)
        assertTrue(map, map.contains("DemoApplication.kt") && map.contains("Not shown, by folder") && map.contains("  app/src/"))
        assertFalse(map, map.contains("cut at"))
        val whole = tool(MAP, "{}")
        assertTrue(whole, whole.startsWith("10 source files under .\napp/build.gradle.kts\n") && !whole.contains("Not shown"))
    }

    @Test
    fun `without ripgrep the files are shown by path, and the map says so`() {
        app()

        val map = tool(MAP, """{"max_files": 2}""", mapOf("PATH" to folder.newFolder("bare").path))

        assertTrue(map, map.contains("(2 shown: where it starts, then by path, as ripgrep is not here to count imports;"))
        assertTrue(map, map.contains("DemoApplication.kt\n  3: class DemoApplication\napp/src/main/kotlin/demo/data/Rows.kt\n"))
    }

    @Test
    fun `an import means the file whose folder it names, or else the nearest`() {
        assumeTrue(NEEDS, starts("rg", "--version"))
        write("web/utils.ts", "export function one() {}")
        write("web/app/utils.ts", "export function two() {}")
        write("web/app/page.ts", "import { two } from './utils'")
        write("web/app/list.tsx", "import {", "  two,", "} from './utils'", "import { useState } from 'react'")
        write("web/home.js", "const { one } = require('./utils')")
        write("web/parts/index.ts", "export function part() {}")
        write("web/side.ts", "import { part } from './parts'")
        write("tool/pkg/__init__.py")
        write("tool/pkg/rows.py", "def rows(): pass")
        write("tool/run.py", "from pkg.rows import rows")
        write("tool/more.py", "from .pkg import rows")
        write("srv/store/a.go", "package store", "", "func A() {}")
        write("srv/store/b.go", "package store", "", "func B() {}")
        write("srv/main.go", "package main", "", "import (", "\t\"fmt\"", "\t\"example.com/srv/store\"", ")")

        val counted =
            python(
                "from pathlib import Path",
                "root = Path.cwd()",
                "names = sorted(str(path.relative_to(root)) for path in m.list_files(root))",
                "for name, found in sorted(m._imported_by(root, names).items()):",
                "    print(name, len(found))",
            )

        assertEquals(
            """
            srv/store/a.go 1
            srv/store/b.go 1
            tool/pkg/__init__.py 2
            tool/pkg/rows.py 2
            web/app/utils.ts 2
            web/parts/index.ts 1
            web/utils.ts 1
            """.trimIndent(),
            counted,
        )
    }

    @Test
    fun `the folders with the most source code are told apart furthest`() {
        val rows =
            python(
                "names = [f'app/src/main/kotlin/{part}/{at}.kt' for part, count in (('chat', 9), ('data', 5), ('ui', 2), ('di', 1)) for at in range(count)]",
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
            "    companion object {",
            "        const val LIMIT = 1",
            "    }",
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

    private companion object {
        const val NEEDS = "needs ripgrep"
        const val MAP = "files_project_map"
        const val DEMO = "package demo"
        const val UI = "package demo.ui"
        const val STORE = "import demo.data.Store"
    }
}
