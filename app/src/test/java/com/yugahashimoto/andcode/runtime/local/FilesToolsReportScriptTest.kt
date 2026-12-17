package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * What a test run of the agent tools on 1.2.55 found: links in `files_find`, hidden source folders in
 * `files_check` outside git, a field's method taken for a call of the method itself in `files_callees`, its
 * order, and a test pick that started a language server.
 */
class FilesToolsReportScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `a link is listed at its own path, a folder link once, and a broken one is kept`() {
        Files.createSymbolicLink(File(project, "linked").toPath(), File(project, "web").toPath())
        Files.createSymbolicLink(File(project, "gone").toPath(), File(project, "nowhere").toPath())
        listOf(false, true).forEach { bare ->
            val found = tool("files_find", """{"type": "any", "max_depth": 1}""", bare).lines().drop(1).map { it.substringBefore("  ") }
            assertEquals(found.toString(), 1, found.count { it == "web/" })
            assertTrue(found.toString(), "linked/" in found)
            assertTrue(found.toString(), "gone" in found)
            val lines = tool("files_find", """{"type": "any", "max_depth": 1, "changed_within": "1h"}""", bare).lines()
            assertTrue(lines.toString(), lines.any { it.startsWith("linked/") && it.endsWith("-> ${File(project, "web").path}") })
            assertTrue(lines.toString(), lines.any { it.startsWith("gone  ") && it.endsWith("(broken)") })
        }
    }

    @Test
    fun `outside git a hidden source folder is checked and a hidden cache is not`() {
        write(".vscode/b.json", "{\"a\": 1 \"b\": 2}")
        write(".cache/x.json", "{")
        val report = tool("files_check", """{"lint": false}""")
        assertTrue(report, report.lines().any { it.startsWith(".vscode/b.json: json syntax") })
        assertFalse(report, report.contains(".cache/"))
    }

    @Test
    fun `a field's method of the same name is no call of the method itself, and the surest calls come first`() {
        write(
            "web/lifecycle.ts",
            "export class Disposable {",
            "    private readonly _store = new DisposableStore();",
            "",
            "    public dispose(): void {",
            "        render();",
            "        this._store.dispose();",
            "    }",
            "}",
            "",
            "export class DisposableStore {",
            "    public dispose(): void {",
            "        return;",
            "    }",
            "}",
            "",
            "export class Page {",
            "    public render(): void {",
            "        return;",
            "    }",
            "}",
            "",
            "export class Card {",
            "    public render(): void {",
            "        return;",
            "    }",
            "}",
        )
        listOf(false, true).forEach { bare ->
            val callees = tool("files_callees", """{"symbol": "Disposable.dispose", "min_confidence": "possible"}""", bare)
            assertFalse(callees, callees.contains("method Disposable.dispose\n") || callees.endsWith("method Disposable.dispose"))
            val rows = callees.lines().filter { it.startsWith("  ") }
            assertTrue(callees, rows.first().startsWith("  exact    line 6: web/lifecycle.ts:11 method DisposableStore.dispose"))
            assertTrue(callees, rows.drop(1).all { it.startsWith("  possible line 5:") })
        }
    }

    @Test
    fun `picking tests asks a language server only when one is running`() {
        write("svc/main.go", "package svc", "", "func Run() {}")
        val asked =
            python(
                "m.LSP.enabled = lambda: True",
                "path = r'''${File(project, "svc/main.go").canonicalPath}'''",
                "with m.LSP.running_only():",
                "    print(m.LSP.client_for(path, r'''${project.canonicalPath}''')[1])",
            )
        assertEquals("none is running for this project, and this call does not start one", asked.trim())
    }
}
