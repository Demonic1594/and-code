package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * How `files_find` narrows what fd lists (`andcode-files-mcp.py`, `_fd_narrowing`): the filters it
 * hands fd, and that a search gives the same answer with fd as with the plain-Python walk.
 */
class FilesFindScriptTest : FilesScriptProject() {
    @Before
    fun addFiles() {
        write("app/Greeter.kt", "package demo")
        write("web/app.ts", "export {}")
        write("notes.md", "notes")
    }

    @Test
    fun `find hands its filters to fd so fd lists only what could match`() {
        val narrowed =
            python(
                "from pathlib import Path",
                "print(m._fd_narrowing(Path('/w/p(1)'), {'names': ['*Test.kt', 'src/[!a]?.kt'], 'extensions': ['kt'], " +
                    "'age': 3600, 'min_size': 1024, 'max_size': None}))",
                "print(m._fd_narrowing(Path('/w'), {'names': ['[^a]*'], 'extensions': ['kt', '']}))",
            ).lines()
        assertEquals(
            "['--full-path', '--case-sensitive', '--regex', " +
                "'^/w/p\\\\(1\\\\)/(?:.*Test\\\\.kt)$|/(?:[^/]*Test\\\\.kt)$|^/w/p\\\\(1\\\\)/(?:src/[^a].\\\\.kt)$', " +
                "'--extension', 'kt', '--changed-within', '3602s', '--size', '+1024b']",
            narrowed[0],
        )
        // A bracket fnmatch reads differently from fd, or an empty extension, narrows nothing.
        assertEquals("[]", narrowed[1])
    }

    @Test
    fun `globs that cross folders match the same with fd as without it`() {
        listOf("""{"name": ["app*"]}""", """{"name": ["*/*.kt", "[!x]*.md"]}""", """{"name": ["G*"], "extension": ["KT"]}""").forEach {
            val withFd = find(it, withoutPrograms = false)
            assertFalse(it, withFd.startsWith("No matching files"))
            assertEquals(it, find(it, withoutPrograms = true), withFd)
        }
    }

    private fun find(
        arguments: String,
        withoutPrograms: Boolean,
    ): String {
        val request = JSONObject().put("name", "files_find").put("arguments", JSONObject(arguments))
        val output =
            python(
                "import json",
                // Hides ripgrep and fd, as on a guest that lacks them.
                if (withoutPrograms) "m._which = lambda *names: None" else "",
                "request = json.loads(r'''$request''')",
                "result = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})['result']",
                "print(json.dumps(result['content'][0]['text']))",
            )
        return JSONObject("{\"v\": $output}").getString("v")
    }
}
