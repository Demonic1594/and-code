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
    fun `what is kept while ripgrep runs is what choosing from all it writes would give`() {
        val seen =
            python(
                "import json, random",
                "chance = random.Random(7)",
                "places = [(folder, end) for folder in ('src/', 'src/test/', 'docs/') for end in ('.kt', '.md', '.lock')]",
                "names = [f'/p/{folder}{n}{end}' for folder, end in places for n in range(9)]",
                "files = {name: chance.choice([1, 2, 3, 6, 9, 50]) for name in names}",
                "def event(kind, path, line=0):",
                "    data = {'path': {'text': path}, 'lines': {'text': 'x' * (line % 9) + '\\n'}, 'line_number': line, 'submatches': []}",
                "    return json.dumps({'type': kind, 'data': data}, separators=(',', ':')).encode()",
                // Each file's lines come together, the files in any order.
                "def written(cmd, cwd, given=None):",
                "    for path in chance.sample(sorted(files), len(files)):",
                "        yield event('begin', path)",
                "        yield from (event('match', path, line) for line in range(1, files[path] + 1))",
                "        yield event('end', path)",
                "m._rg_lines = written",
                // What a reply takes for a file's first [count] lines: its name, then each with its number before it.
                "def taken(path, count):",
                "    return len(path) - 2 + sum(len(f'  {n}: \\n') + n % 9 for n in range(1, count + 1))",
                "def chosen(wanted):",
                "    def fits(paths, share):",
                "        counts = {path: min(files[path], share) for path in paths}",
                "        return wanted(sum(counts.values()), sum(taken(*file) for file in counts.items()))",
                "    if fits(files, 99):",
                "        return [(path, files[path]) for path in sorted(files)]",
                "    share = next((share for share in range(50, 4, -1) if fits(files, share)), 5)",
                "    ranked = sorted(files, key=lambda path: (m._rank(path, '/p'), path))",
                "    count = next((n for n in range(1, len(ranked) + 1) if not fits(ranked[:n], share)), len(ranked))",
                "    return [(path, min(files[path], share)) for path in ranked[:count]]",
                // The matches of [chosen], as far as a reply has room; the last file may be kept with no more than that.
                "def shown(chosen, wanted):",
                "    rows = [(path, n) for path, count in chosen for n in range(1, count + 1)]",
                "    sizes = [taken(path, n) - (taken(path, n - 1) if n > 1 else 0) for path, n in rows]",
                "    fits = [wanted(end, sum(sizes[:end])) for end in range(1, len(rows) + 1)]",
                "    return rows[: fits.index(False) if False in fits else None]",
                "odd = []",
                "for matches in (1, 7, 100, 300, 900):",
                "    for size in (1, 50, 900, 99999):",
                "        kept = m._rg_first([], '', m._FirstRows(lambda some, long: some <= matches and long <= size, '/p'))",
                "        got = [(path, len(rows)) for path, rows in kept.shown()]",
                "        if shown(got, kept.wanted) != shown(chosen(kept.wanted), kept.wanted) or kept.counts != files:",
                "            odd.append((matches, size))",
                "print(odd)",
            )

        assertEquals("[]", seen)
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
