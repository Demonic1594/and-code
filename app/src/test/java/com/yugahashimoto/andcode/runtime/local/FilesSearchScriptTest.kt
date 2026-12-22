package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** What files_search reads of ripgrep's output, for patterns that match a few lines and for ones that match most. */
class FilesSearchScriptTest : FilesScriptProject() {
    @Test
    fun `a long line is shown around its match, the same without ripgrep`() {
        write("long.txt", "é".repeat(1000) + " needle " + "y".repeat(1000), "a needle " + "z".repeat(1000))

        for (path in listOf(System.getenv("PATH"), folder.newFolder("none").path)) {
            val lines = tool(SEARCH, """{"pattern": "needle"}""", mapOf("PATH" to path)).lines()

            assertEquals("2 match(es) in 1 file(s)", lines[0])
            assertTrue(lines[2], lines[2].startsWith("  1: …ééé") && " needle yyy" in lines[2])
            assertTrue(lines[3], lines[3].startsWith("  2: a needle zzz"))
            assertTrue(lines.drop(2).all { it.length <= "  1: ".length + 300 })
        }
    }

    @Test
    fun `what is kept while ripgrep runs makes the reply that everything it writes would`() {
        val seen =
            python(
                "import json, random",
                "chance = random.Random(7)",
                "files = {f'{name}/{n}.txt': chance.randint(1, 30) for name in 'abc' for n in range(40)}",
                "def event(kind, path, line=0):",
                "    data = {'path': {'text': path}, 'lines': {'text': 'x' * (line % 9) + '\\n'}, 'line_number': line, 'submatches': []}",
                "    return json.dumps({'type': kind, 'data': data}, separators=(',', ':')).encode()",
                // Each file's lines come together, the files in any order; some are of context.
                "def written(cmd, cwd):",
                "    for path in chance.sample(sorted(files), len(files)):",
                "        yield event('begin', path)",
                "        for line in range(1, files[path] + 1):",
                "            yield event('context' if line % 4 == 0 else 'match', path, line)",
                "        yield event('end', path)",
                "m._rg_lines = written",
                "whole = sorted(m._rg_matches([], ''), key=lambda row: row[0])",
                "counts = {path: sum(row[0] == path and not row[3] for row in whole) for path in sorted(files)}",
                "odd, most = [], 0",
                "for matches in (0, 1, 7, 100, 5000):",
                "    for size in (0, 50, 900, 99999):",
                "        def wanted(some, long):",
                "            return some <= matches and long <= size and matches > 0",
                "        got, rows = m._rg_first([], '', wanted)",
                "        first = whole if matches else []",
                "        for at in range(len(first)):",
                "            if not wanted(sum(not row[3] for row in first[:at + 1]), sum(len(row[2]) for row in first[:at + 1])):",
                "                first = first[:at + 1]",
                "                break",
                "        if got != counts or list(got) != sorted(got) or rows[:len(first)] != first:",
                "            odd.append((matches, size))",
                "        most = max(most, len(rows) if matches == 7 else 0)",
                "print(odd, most <= 40)",
            )

        assertEquals("[] True", seen)
    }

    @Test
    fun `a cut reply is never longer than asked for`() {
        write("many.txt", List(120) { "row" }.joinToString("\n"))

        val replies = (250..270).associateWith { tool(SEARCH, """{"pattern": "row", "max_chars": $it}""") }

        assertEquals(emptyMap<Int, String>(), replies.filter { (budget, reply) -> reply.length > budget || ", first " !in reply })
    }

    @Test
    fun `ripgrep runs once, and is stopped with what it started when it takes too long`() {
        val path = ripgrep("#!/bin/sh", "echo run >> runs.txt", "sleep 20")

        val seen =
            python(
                "import time",
                "m.COMMAND_TIMEOUT_S = 1",
                "began = time.monotonic()",
                "params = {'name': 'files_search', 'arguments': {'pattern': 'class', 'path': 'src'}}",
                "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params})",
                "print(reply['result']['content'][0]['text'], time.monotonic() - began < 10)",
                environment = mapOf("PATH" to path),
            )

        assertEquals("rg took longer than 1 s; narrow the path or pattern True", seen)
        assertEquals("run\n", File(project, "src/runs.txt").readText())
    }

    @Test
    fun `a ripgrep that cannot be started leaves the search to the server`() {
        val path = ripgrep("#!/no/such/program")

        val reply = tool(SEARCH, """{"pattern": "class \\w+", "output": "count"}""", mapOf("PATH" to path))

        assertEquals("2 match(es) in 2 file(s)\nsrc/demo/Main.kt: 1\nsrc/demo/Report.kt: 1", reply)
    }

    @Test
    fun `a file with a NUL byte after its matches, an odd name or text that is not UTF-8 is searched as ripgrep does`() {
        assumeTrue("needs ripgrep", starts("rg", "--version"))
        val seen =
            python(
                "import json, os, pathlib, subprocess",
                "text = {'Icon\\r': b'hit\\n', '\\ufffd.txt': b'hit\\n' * 2}",
                "text['late.log'] = b'hit\\n' * 100000 + b'\\0\\0\\n' + b'hit after\\n' * 3",
                "text['latin.txt'] = 'un caf\u00e9, hit\\n'.encode('latin-1')",
                "text['long.txt'] = ('\u65e5\u672c' * 400 + ' hit').encode('shift_jis')",
                "os.mkdir('odd')",
                "for name, data in text.items():",
                "    pathlib.Path('odd', name).write_bytes(data)",
                "said = subprocess.run(['rg', '--json', 'hit', 'odd'], capture_output=True, text=True).stdout.split('\\n')",
                "matches = sum(line.startswith('{\"type\":\"match\"') for line in said)",
                "def search(**more):",
                "    params = {'name': 'files_search', 'arguments': dict(pattern='hit', path='odd', **more)}",
                "    request = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': params}",
                "    return m.handle(request)['result']['content'][0]['text']",
                "count = search(output='count').split('\\n')",
                "print(count[0] == f'{matches} match(es) in 5 file(s)', 'odd/\\ufffd.txt: 2' in count)",
                "print(count[1:4:2] == ['odd/Icon\\r: 1', 'odd/latin.txt: 1'])",
                "shown = search(glob=['!late.log'])",
                "print('un caf\\ufffd, hit' in shown, [line[-4:] for line in shown.split('\\n') if '\u2026' in line])",
            )

        assertEquals("True True\nTrue\nTrue [' hit']", seen)
    }

    /** A PATH on which `rg` is a program of [lines], before what the host has. */
    private fun ripgrep(vararg lines: String): String {
        val bin = folder.newFolder("bin")
        File(bin, "rg").apply {
            writeText(lines.joinToString("\n", postfix = "\n"))
            setExecutable(true)
        }
        return "${bin.absolutePath}:${System.getenv("PATH")}"
    }

    private companion object {
        const val SEARCH = "files_search"
    }
}
