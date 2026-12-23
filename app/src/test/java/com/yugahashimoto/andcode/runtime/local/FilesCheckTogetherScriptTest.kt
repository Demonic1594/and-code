package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * What `files_check` starts for many files (`andcode-files-mcp.py`): one Node process for all JavaScript files, with
 * `node --check` for the ones it does not compile, and linters side by side, reported in the order they always were.
 */
class FilesCheckTogetherScriptTest : FilesMcpScriptHarness() {
    @Test
    fun `JavaScript files are compiled in one process, and only what fails there is checked on its own`() {
        assumeTrue("needs node", starts("node", "--version"))
        write("js/a.cjs", "#!/usr/bin/env node", "const fs = require('fs')", "return")
        write("js/b.mjs", "import fs from 'fs'", "export const now = await fs.promises.stat('.')")
        write("js/typed/package.json", "{\"type\": \"module\"}")
        write("js/typed/deep/c.js", "export default 1")
        write("js/typed/deep/d.js", "import x from")
        write("js/plain/package.json", "{\"type\": \"commonjs\"}")
        write("js/plain/e.js", "module.exports = { a: 1 }")
        write("js/plain/f.js", "let a", "let x = ;")
        // What a program does when it runs is never done.
        write("js/plain/g.js", "require('fs').writeFileSync('${project.canonicalPath}/ran', '1')")

        val report = tool(CHECK, """{"paths": ["js"], "lint": false}""", setup = counting())

        assertEquals(
            "Checked 9 file(s) (7 javascript, 2 json); 2 problem(s)\n" +
                "js/plain/f.js: javascript syntax: line 2: Unexpected token ';'\n" +
                "js/typed/deep/d.js: javascript syntax: line 2: Unexpected end of input",
            report,
        )
        assertEquals(listOf("d.js", "f.js", "together"), File(folder.root, "started").readLines().sorted())
        assertFalse(File(project, "ran").exists())
    }

    @Test
    fun `where the files cannot be compiled together each is checked on its own`() {
        assumeTrue("needs node", starts("node", "--version"))
        for (name in listOf("a", "b", "c")) write("js/$name.cjs", if (name == "b") "let x = ;" else "let x = 1")

        val report = tool(CHECK, """{"paths": ["js"], "lint": false}""", setup = "m.JS_COMPILE_SCRIPT = 'process.exit(3)'")

        assertEquals("Checked 3 file(s) (3 javascript); 1 problem(s)", report.lines().first())
        assertEquals("js/b.cjs", report.lines()[1].substringBefore(": "))
    }

    @Test
    fun `a link is checked as what it leads to`() {
        assumeTrue("needs node", starts("node", "--version"))
        for (name in listOf("a", "b", "c")) write("linked/$name.js", "let $name = 1")
        write("lib/package.json", "{\"type\": \"module\"}")
        write("lib/returns.js", "const b = 1", "return b")
        Files.createSymbolicLink(File(project, "linked/link.js").toPath(), File(project, "lib/returns.js").toPath())

        val report = tool(CHECK, """{"paths": ["linked"], "lint": false}""")

        assertEquals("Checked 4 file(s) (4 javascript); 1 problem(s)", report.lines().first())
        assertEquals("lib/returns.js: javascript syntax: line 2: Illegal return statement", report.lines()[1])
    }

    @Test
    fun `a package json that node cannot take is left to it, and its own lines are none of the file's`() {
        assumeTrue("needs node", starts("node", "--version"))
        for (name in listOf("a", "b", "c")) write("js/$name.js", "let $name = 1")

        for (broken in listOf("{\"type\":", "{\"type\": null}", "[]")) {
            write("js/package.json", broken)
            val checked = tool(CHECK, """{"paths": ["js/a.js", "js/b.js", "js/c.js"], "lint": false}""", setup = counting())

            assertFalse(checked, Regex("""syntax: line \d""").containsMatchIn(checked))
        }

        assertEquals(
            "abcabcabc",
            File(folder.root, "started").readLines().filter { it != "together" }.joinToString("") { it.first().toString() },
        )
    }

    @Test
    fun `the files of one linter are checked one batch after the other`() {
        val bin = folder.newFolder("bin")
        write("tools/other.py", "x = 1")
        fake(
            File(bin, "ruff"),
            "mkdir '$bin/busy' || { echo 'two at once' >&2; exit 2; }",
            "sleep 0.3; rmdir '$bin/busy'; echo ran >> '$bin/log'; printf '[]'",
        )
        val asked = """{"paths": ["tools/report.py", "tools/other.py"], "linters": ["ruff"]}"""

        assertEquals(
            "Checked 2 file(s) (2 python); 0 problem(s); linted with ruff (2)",
            tool(
                CHECK,
                asked,
                path = "${bin.absolutePath}:${System.getenv("PATH")}",
                setup = "m._available_mb = lambda: 4000; m.LINT_BATCH = 1",
            ),
        )
        assertEquals(2, File(bin, "log").readLines().size)
    }

    @Test
    fun `a server that is told to end starts no linter that waits`() {
        val bin = folder.newFolder("bin")
        for (name in listOf("one", "two", "three")) write("tools/$name.py", "x = 1")
        fake(File(bin, "ruff"), "echo ran >> '$bin/log'", "sleep 4; printf '[]'")

        val ended =
            python(
                "import json, os, signal, subprocess, sys, time",
                "code = r'''",
                "import importlib.util, sys",
                "spec = importlib.util.spec_from_file_location('srv', sys.argv[1])",
                "srv = importlib.util.module_from_spec(spec)",
                "spec.loader.exec_module(srv)",
                "srv.LINT_BATCH = 1",
                "srv.main()",
                "'''",
                "server = subprocess.Popen(",
                "    [sys.executable, '-I', '-B', '-c', code, m.__file__], cwd=r'''${project.canonicalPath}''',",
                "    stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,",
                "    env={**os.environ, 'PATH': r'''${bin.absolutePath}''' + ':' + os.environ['PATH']},",
                ")",
                "asked = {'paths': [r'''${project.canonicalPath}/tools'''], 'linters': ['ruff']}",
                "call = {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': {'name': '$CHECK', 'arguments': asked}}",
                "server.stdin.write((json.dumps(call) + '\\n').encode())",
                "server.stdin.flush()",
                "until = time.monotonic() + 20",
                "while not os.path.exists(r'''$bin/log''') and time.monotonic() < until: time.sleep(0.05)",
                "server.send_signal(signal.SIGTERM)",
                "try:",
                "    print('exit', server.wait(timeout=3))",
                "except subprocess.TimeoutExpired:",
                "    server.kill()",
                "    print('still running')",
            )

        assertEquals("exit 0", ended.lines().last())
        assertEquals(1, File(bin, "log").readLines().size)
    }

    @Test
    fun `two linters run side by side and are reported in their order`() {
        val bin = folder.newFolder("bin")
        write("run.sh", "#!/bin/sh")
        // Each waits for the other to have started; ruff, which is reported first, is the last to answer.
        fake(
            File(bin, "ruff"),
            "touch '$bin/one'",
            waitFor("$bin/done"),
            "printf '[{\"filename\": \"tools/report.py\", \"code\": \"F401\", '",
            RUFF_REST,
        )
        fake(File(bin, "shellcheck"), waitFor("$bin/one"), "echo 'run.sh:1:1: warning: odd [SC1]'", "touch '$bin/done'", "exit 1")
        val path = "${bin.absolutePath}:${System.getenv("PATH")}"
        val asked = """{"paths": ["tools/report.py", "run.sh"], "linters": ["ruff", "shellcheck"]}"""

        assertEquals(
            listOf(
                "Checked 2 file(s) (1 python, 1 shell); 2 problem(s); linted with ruff (1), shellcheck (1)",
                "run.sh:1:1: shellcheck: warning: odd [SC1]",
                "tools/report.py:1:8: ruff: F401 unused import",
            ).joinToString("\n"),
            tool(CHECK, asked, path = path, setup = "m._available_mb = lambda: 4000"),
        )
    }

    @Test
    fun `where little memory is free one linter runs at a time`() {
        val bin = folder.newFolder("bin")
        write("run.sh", "#!/bin/sh")
        fake(File(bin, "ruff"), "touch '$bin/busy'; sleep 0.3; rm '$bin/busy'", "printf '[]'")
        fake(File(bin, "shellcheck"), "[ -e '$bin/busy' ] && echo 'run.sh:1:1: warning: together [SC1]'", "exit 0")
        val asked = """{"paths": ["tools/report.py", "run.sh"], "linters": ["ruff", "shellcheck"]}"""

        assertEquals(
            "Checked 2 file(s) (1 python, 1 shell); 0 problem(s); linted with ruff (1), shellcheck (1)",
            tool(CHECK, asked, path = "${bin.absolutePath}:${System.getenv("PATH")}", setup = "m._available_mb = lambda: 1000"),
        )
    }

    /** Up to five seconds, so that a run where the two are not side by side ends without what is asserted. */
    private fun waitFor(file: String) = "for i in ${'$'}(seq 100); do [ -e '$file' ] && break; sleep 0.05; done"

    private companion object {
        const val CHECK = "files_check"
        const val RUFF_REST = "printf '\"message\": \"unused import\", \"location\": {\"row\": 1, \"column\": 8}}]'; exit 1"
    }

    /** Writes down each Node process that is started: "together", or the file it is to check. */
    private fun counting() =
        "real = m._run\n" +
            "def _counting(cmd, *args, **kwargs):\n" +
            "    if 'node' in cmd[0]:\n" +
            "        name = m.Path(cmd[-1]).name if '--check' in cmd else 'together'\n" +
            "        with open(r'''${folder.root.canonicalPath}/started''', 'a') as log:\n" +
            "            log.write(name + '\\n')\n" +
            "    return real(cmd, *args, **kwargs)\n" +
            "m._run = _counting"
}
