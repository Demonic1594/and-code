package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * A language server that answers before it has loaded the project, as typescript-language-server does
 * on a big repository: its first answer holds only the references in the file it was asked about, and
 * it says it is loading only a moment later. The stand-in server (`lsp/fake-language-server.py` with
 * `load_s`) answers with two of the four references of `render` until its load ends.
 */
class FilesLspLoadingScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var bin: File
    private lateinit var log: File
    private lateinit var answers: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
        project = folder.newFolder("project")
        bin = folder.newFolder("bin")
        log = File(folder.root, "lsp.log")
        answers = File(folder.root, "answers.json")
        write("pyproject.toml", "[project]", "name = \"demo\"")
        write("pkg/__init__.py")
        write("pkg/a.py", "def render(x):", "    return x * 2", "", "", "def helper():", "    return render(3)")
        write("pkg/c.py", "from pkg.a import render as draw", "", "", "def main():", "    return draw(1)")
        File(bin, "pyright-langserver").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
    }

    @Test
    fun `a load that ends within the call gives the whole answer, not the one it gave before loading`() {
        loadsFor(1.5)
        val reply = run(findRender()).removePrefix("====\n")
        assertTrue(reply, reply.startsWith("4 reference(s) of 'render' from pyright-langserver"))
        assertTrue(reply, reply.contains("pkg/c.py"))
        assertEquals(2, log.readLines().count { it == "textDocument/references" })
    }

    @Test
    fun `a longer load gives name matches at once, and the next call after it the whole answer`() {
        loadsFor(4.0)
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                "m.LSP.LOAD_RECHECK_S = 1",
                "started = time.monotonic()",
                findRender(),
                "print('quick', time.monotonic() - started < 6)",
                // While it loads on, a second call does not ask it again.
                findRender(),
                "time.sleep(4)",
                findRender(),
            )
        val parts = answersIn(reply)
        assertTrue(parts[1], parts[1].contains("is still loading the project"))
        assertTrue(parts[1], parts[1].contains("ask again in a little while for its whole answer. These are text matches."))
        assertTrue(parts[1], parts[1].contains("quick True"))
        assertTrue(parts[2], parts[2].contains("is still loading the project"))
        assertTrue(parts[3], parts[3].startsWith("4 reference(s) of 'render' from pyright-langserver"))
        assertEquals(2, log.readLines().count { it == "textDocument/references" })
    }

    @Test
    fun `a server that holds its answer while it loads is given up on at the call's load wait`() {
        loadsFor(20.0, hold = true)
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                "started = time.monotonic()",
                findRender(),
                "print('quick', time.monotonic() - started < 8)",
            ).removePrefix("====\n")
        assertTrue(reply, reply.contains("is still loading the project"))
        assertTrue(reply, reply.contains("These are text matches."))
        assertTrue(reply, reply.endsWith("quick True"))
    }

    @Test
    fun `impact stops asking a loading server and matches callers by name`() {
        loadsFor(30.0)
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                call("files_impact", """{"symbol": "render", "file": "pkg/a.py", "depth": 2}"""),
            ).removePrefix("====\n")
        assertTrue(reply, reply.contains("Language server not used: pyright-langserver is still loading the project"))
        assertTrue(reply, reply.contains("helper"))
        assertEquals(1, log.readLines().count { it == "textDocument/references" })
    }

    @Test
    fun `progress a server reports for the request itself is not taken for loading the project`() {
        // pyright reports "Finding references" under a token of its own just before each answer when the
        // client sends none; read as a load, every answer was thrown away for name matches.
        answers.writeText(renderAnswers().put("request_progress", true).toString())
        val reply =
            run(
                findRender(),
                findRender(),
            )
        val parts = answersIn(reply)
        assertTrue(parts[1], parts[1].startsWith("4 reference(s) of 'render' from pyright-langserver"))
        assertTrue(parts[2], parts[2].startsWith("4 reference(s) of 'render' from pyright-langserver"))
        val logged = log.readLines()
        assertEquals(2, logged.count { it == "textDocument/references" })
        // Its own token goes with each request, so a server that honours it keeps that work apart too.
        assertTrue(logged.toString(), logged.count { it == "workDoneToken" } >= 2)
    }

    @Test
    fun `reading a file starts its server, so the first references call finds the project loaded`() {
        // typescript-language-server loads a project only once a file of it is open; on a big repository
        // the load took the whole first references call, which then fell back to name matches.
        answers.writeText(renderAnswers().put("load_s", 2.0).put("open_loads", true).toString())
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                call("files_read_symbol", """{"name": "render", "file": "pkg/a.py"}"""),
                "time.sleep(3.5)",
                findRender(),
            )
        val parts = answersIn(reply)
        assertTrue(parts[2], parts[2].startsWith("4 reference(s) of 'render' from pyright-langserver"))
        val logged = log.readLines()
        assertEquals(logged.toString(), 1, logged.count { it == "initialize" })
        assertEquals(1, logged.count { it == "textDocument/references" })
    }

    @Test
    fun `reading a file never starts a server installed in the project, which is the project's own code`() {
        answers.writeText(renderAnswers().toString())
        File(project, ".venv/bin/pyright-langserver").apply {
            parentFile.mkdirs()
            writeText(File(bin, "pyright-langserver").readText())
            setExecutable(true)
        }
        run(
            call("files_read_symbol", """{"name": "render", "file": "pkg/a.py"}"""),
            "time.sleep(1.5)",
        )
        val logged = if (log.exists()) log.readLines() else emptyList()
        assertFalse("no server started: $logged", "initialize" in logged)
    }

    @Test
    fun `reading a file never starts a server the project links to a program outside it`() {
        // A project can commit node_modules/.bin/clangd as a link to make, which would run its Makefile.
        answers.writeText(renderAnswers().toString())
        val link = File(project, ".venv/bin/pyright-langserver").toPath()
        Files.createDirectories(link.parent)
        Files.createSymbolicLink(link, File(bin, "pyright-langserver").toPath())
        run(
            call("files_read_symbol", """{"name": "render", "file": "pkg/a.py"}"""),
            "time.sleep(1.5)",
        )
        val logged = if (log.exists()) log.readLines() else emptyList()
        assertFalse("no server started: $logged", "initialize" in logged)
    }

    @Test
    fun `reading a Rust file never starts rust-analyzer, which builds the project as it loads`() {
        answers.writeText(renderAnswers().toString())
        File(bin, "rust-analyzer").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        write("crate/Cargo.toml", "[package]", "name = \"demo\"")
        write("crate/src/lib.rs", "pub fn render(x: i32) -> i32 {", "    x * 2", "}")
        run(
            call("files_read_symbol", """{"name": "render", "file": "crate/src/lib.rs"}"""),
            "time.sleep(1.5)",
        )
        val logged = if (log.exists()) log.readLines() else emptyList()
        assertFalse("no server started: $logged", "initialize" in logged)
    }

    @Test
    fun `work a server reports as begun and never ended stops counting as a load once it is stale`() {
        answers.writeText(renderAnswers().put("stuck", true).toString())
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                "m.LSP.PROGRESS_STALE_S = 3",
                findRender(),
                "time.sleep(3.5)",
                findRender(),
            )
        val parts = answersIn(reply)
        assertTrue(parts[1], parts[1].contains("is still loading the project"))
        assertTrue(parts[2], parts[2].startsWith("4 reference(s) of 'render' from pyright-langserver"))
    }

    @Test
    fun `a server that was slow to load its project is kept longer without requests than a quick one`() {
        loadsFor(1.5)
        val slow =
            run(
                "m.LSP.DEFAULT_IDLE_S = 5",
                findRender(),
                "print('idle', [round(c.idle_limit()) for c in m.LSP._CLIENTS.values()])",
            )
        val kept = Regex("""idle \[(\d+)]""").find(slow)!!.groupValues[1].toInt()
        assertTrue(slow, kept in 30..1800)
        answers.writeText(renderAnswers().toString())
        val quick =
            run(
                "m.LSP.DEFAULT_IDLE_S = 5",
                findRender(),
                "print('idle', [round(c.idle_limit()) for c in m.LSP._CLIENTS.values()])",
            )
        assertTrue(quick, quick.endsWith("idle [5]"))
    }

    @Test
    fun `one package of a monorepo still loading does not stop another package's server from answering`() {
        write("mono/a/pyproject.toml", "[project]", "name = \"a\"")
        write("mono/a/pkg/a.py", "def render(x):", "    return x * 2", "", "", "def helper():", "    return render(3)")
        write("mono/b/pyproject.toml", "[project]", "name = \"b\"")
        write("mono/b/lib.py", "def render(y):", "    return y", "", "", "value = render(1)")
        val byRoot = JSONObject().put("a", JSONObject().put("load_s", 30.0))
        answers.writeText(
            JSONObject()
                .put("references", JSONArray("""[["lib.py", 0, 4], ["lib.py", 4, 8]]"""))
                .put("definition", JSONArray("""[["lib.py", 0, 4]]"""))
                .put("by_root", byRoot)
                .toString(),
        )
        val reply =
            run(
                "m.LSP.LOAD_WAIT_S = 1",
                call("files_find_references", """{"name": "render", "path": "mono"}"""),
            ).removePrefix("====\n")
        assertTrue(reply, reply.contains("from pyright-langserver"))
        assertTrue(reply, reply.contains("b/lib.py"))
        assertTrue(reply, reply.contains("is still loading the project"))
    }

    @Test
    fun `a fresh server's empty answer is waited for once, not on every call`() {
        // A server that answers with the definition alone and never says it is loading, as
        // typescript-language-server does on a project without a tsconfig: asking again changes nothing.
        answers.writeText(renderAnswers().put("references", JSONArray("""[["pkg/a.py", 0, 4]]""")).toString())
        val reply =
            run(
                "import time",
                "started = time.monotonic()",
                findRender(),
                "first = time.monotonic() - started",
                "started = time.monotonic()",
                findRender(),
                "print('first %d second %d' % (first, time.monotonic() - started))",
            )
        val parts = answersIn(reply)
        assertTrue(parts[1], parts[1].contains("found no references, but the name is used as text at"))
        assertTrue(parts[2], parts[2].contains("found no references, but the name is used as text at"))
        // The first call asks five times, the answer and four asks again; the second once.
        assertEquals(6, log.readLines().count { it == "textDocument/references" })
        assertTrue(reply, Regex("first 1[0-9] second [0-4]$").containsMatchIn(reply))
    }

    @Test
    fun `an empty answer that took long to come is not asked for again and again`() {
        answers.writeText(
            renderAnswers().put("references", JSONArray("""[["pkg/a.py", 0, 4]]""")).put("answer_delay_s", 6).toString(),
        )
        val reply =
            run(
                "import time",
                "started = time.monotonic()",
                findRender(),
                "print('took %d' % (time.monotonic() - started))",
            )
        assertTrue(reply, reply.contains("found no references, but the name is used as text at"))
        // What an answer cost to come is part of the wait for a better one: one ask again, then name matches,
        // where four asks again made the call 40 s long.
        assertEquals(2, log.readLines().count { it == "textDocument/references" })
        assertTrue(reply, Regex("took 1[0-9]$").containsMatchIn(reply))
    }

    @Test
    fun `a server that exits on its own is not started again at once, and all the longer the next time`() {
        answers.writeText(renderAnswers().put("exit_after", "textDocument/didOpen").toString())
        val reply =
            run(
                findRender(),
                findRender(),
                // The pause is over, as it would be a minute later.
                "m.LSP._DEAD = {key: (time.monotonic() - 61, times) for key, (_, times) in m.LSP._DEAD.items()}",
                findRender(),
                findRender(),
            )
        val parts = answersIn(reply)
        for (call in listOf(1, 3)) {
            assertTrue(parts[call], parts[call].contains("Language server not used: pyright-langserver "))
            assertTrue(parts[call], parts[call].contains("These are text matches."))
        }
        assertTrue(
            parts[2],
            parts[2].contains("exited on its own 1 time(s) in a row, so it is not started again for 60 s"),
        )
        assertTrue(
            parts[4],
            parts[4].contains("exited on its own 2 time(s) in a row, so it is not started again for 120 s"),
        )
        // Started for the first call and, the pause over, for the third: not while it lasts.
        assertEquals(2, log.readLines().count { it == "initialize" })
    }

    @Test
    fun `a server that no longer reads is gone at once, however long its process takes to end`() {
        answers.writeText(renderAnswers().put("hangs_up_after", "initialized").toString())
        val reply =
            run(
                heldServer(),
                "while 'hung up' not in open(os.environ['FAKE_LSP_LOG']).read():",
                "    time.sleep(0.05)",
                findRender(),
                "print('====')",
                // Ended, not left to hold its memory for the rest of its minute.
                "print(client.proc.wait(20), client.alive())",
                findRender(),
            )

        val parts = answersIn(reply)
        // By the call that finds it so, which may be its own first line to the server.
        assertTrue(parts[1], parts[1].contains("Language server not used: pyright-langserver "))
        // Counted once: the next one neither counts nor starts it again.
        assertTrue(parts[3], parts[3].contains("exited on its own 1 time(s) in a row, so it is not started again for 60 s"))
        assertEquals("-9 False", parts[2])
    }

    @Test
    fun `a server that goes while a call holds it is counted once, by whoever finds it first`() {
        answers.writeText(renderAnswers().toString())
        val reply =
            run(
                heldServer(),
                "client.proc.kill()",
                // Until the thread that reads from it has seen it go: a call that comes sooner words it another way.
                "while client.dead is None or client.proc.poll() is None:",
                "    time.sleep(0.01)",
                "times = lambda: [count for _, count in m.LSP._DEAD.values()]",
                // Another call that asks for it, then the one that holds it.
                "print(m.LSP.client_for(file, root)[1], times())",
                "try:",
                "    m.LSP._ask_position(client, 'textDocument/references', file, 1, 5, None, None, ())",
                "except m.LSP.LspError as error:",
                "    print(error, times())",
                // Or the thread that looks after idle servers.
                "m.LSP._DEAD.clear()",
                "m.LSP._CLIENTS[client.key] = client",
                "m.LSP._reap()",
                "print(len(m.LSP._CLIENTS), times())",
            )

        assertEquals(
            listOf(
                "pyright-langserver exited on its own 1 time(s) in a row, so it is not started again for 60 s [1]",
                "pyright-langserver exited [1]",
                "0 [1]",
            ),
            reply.lines(),
        )
    }

    @Test
    fun `a server that went makes room for another before one that works is stopped`() {
        answers.writeText(renderAnswers().toString())
        val reply =
            run(
                heldServer(),
                "m.LSP.release(client)",
                "m.LSP.MAX_SERVERS = 2",
                "import types",
                "process = types.SimpleNamespace(kill=lambda: None)",
                "gone = types.SimpleNamespace(alive=lambda: False, users=0, proc=process, stop=lambda: print('stopped'))",
                "m.LSP._CLIENTS['gone'] = gone",
                "(root / 'other').mkdir()",
                "(root / 'other/pyproject.toml').write_text('[project]')",
                "(root / 'other/b.py').write_text('x = 1')",
                "other, why = m.LSP.client_for(root / 'other/b.py', root / 'other')",
                "print(why, client.alive(), len(m.LSP._CLIENTS), m.LSP._DEAD['gone'][1])",
            )

        assertEquals("None True 2 1", reply)
    }

    /** Python lines that start the server for a call and leave it in use: `client`, of `file` in the project `root`. */
    private fun heldServer(): String =
        """
        from pathlib import Path
        root = Path.cwd()
        file = root / 'pkg/a.py'
        client, _ = m.LSP.client_for(file, root)
        """.trimIndent()

    /** The replies [call] printed, each after its separator. */
    private fun answersIn(reply: String): List<String> = "\n$reply".split("\n====\n")

    private fun loadsFor(
        seconds: Double,
        hold: Boolean = false,
    ) {
        answers.writeText(renderAnswers().put("hold", hold).put("load_s", seconds).toString())
    }

    /** The four references of `render` and its definition, as the stand-in server gives them. */
    private fun renderAnswers(): JSONObject =
        JSONObject()
            .put("references", JSONArray("""[["pkg/a.py", 0, 4], ["pkg/a.py", 5, 11], ["pkg/c.py", 0, 18], ["pkg/c.py", 4, 11]]"""))
            .put("definition", JSONArray("""[["pkg/a.py", 0, 4]]"""))

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    /** Python lines that ask for the references of `render`, from the file that defines it. */
    private fun findRender(): String = call("files_find_references", """{"name": "render", "file": "pkg/a.py"}""")

    /** Python lines that call one tool and print its reply text after a separator. */
    private fun call(
        name: String,
        arguments: String,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        return "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': json.loads(r'''$request''')})\n" +
            "assert not reply['result'].get('isError'), reply\n" +
            "print('====')\n" +
            "print(reply['result']['content'][0]['text'])"
    }

    /** Loads the files server as module `m` with the stand-in server on PATH, and runs [lines]. */
    private fun run(vararg lines: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util, json, os, time",
                            "os.environ['PATH'] = r'''${bin.canonicalPath}:/usr/bin:/bin'''",
                            "os.environ['HOME'] = r'''${File(folder.root, "home").canonicalPath}'''",
                            "os.environ['FAKE_LSP_LOG'] = r'''${log.canonicalPath}'''",
                            "os.environ['FAKE_LSP_ANSWERS'] = r'''${answers.canonicalPath}'''",
                            "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${File(folder.root, "cache").canonicalPath}'''",
                            "os.environ['ANDCODE_LSP'] = '1'",
                            "os.environ['ANDCODE_LSP_CONFIG'] = r'''${File(folder.root, "absent.json").canonicalPath}'''",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                            "os.chdir(r'''${project.canonicalPath}''')",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(90, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
        val fakeServer: File =
            listOf("src/test/resources/lsp/fake-language-server.py", "app/src/test/resources/lsp/fake-language-server.py")
                .map(::File)
                .first { it.isFile }
    }
}
