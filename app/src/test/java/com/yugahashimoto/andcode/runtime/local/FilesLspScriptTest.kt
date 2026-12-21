package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.Json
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
import java.util.concurrent.TimeUnit

/**
 * The opt-in language-server passthrough (`andcode-files-lsp.py`) behind the files server's
 * references, go-to-definition and call graph, run under the host's python3 against a stand-in
 * server (test resource `lsp/fake-language-server.py`) installed as `pyright-langserver`. It
 * answers from a fixture: `render` in pkg/a.py is used in a.py and, through `import render as
 * draw`, in c.py; pkg/b.py defines another `render` that is not one of its references.
 */
class FilesLspScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var project: File
    private lateinit var bin: File
    private lateinit var log: File
    private lateinit var answers: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts(PYTHON, "-c", "pass"))
        project = folder.newFolder("project")
        bin = folder.newFolder("bin")
        log = File(folder.root, "lsp.log")
        answers = File(folder.root, "answers.json")
        write(PYPROJECT, "[project]", "name = \"demo\"")
        write("pkg/__init__.py")
        write(
            "pkg/a.py",
            "def render(x):",
            "    return x * 2",
            "",
            "",
            "def helper():",
            "    # render in a comment",
            "    return render(3)",
        )
        write("pkg/b.py", "def render(y):", "    return y + 1", "", "", "def other():", "    return render(5)")
        write("pkg/c.py", "from pkg.a import render as draw", "", "", "def main():", "    return draw(1)")
        answers.writeText(
            JSONObject()
                .put(REFERENCES, JSONArray("""[["pkg/a.py", 0, 4], ["pkg/a.py", 6, 11], ["pkg/c.py", 0, 18], ["pkg/c.py", 4, 11]]"""))
                .put(DEFINITION, JSONArray("""[["pkg/a.py", 0, 4]]"""))
                .toString(),
        )
        File(bin, "pyright-langserver").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
    }

    @Test
    fun `references come from the language server, without comments or the other render`() {
        val reply = tool("files_find_references", """{"name": "render", "file": "pkg/a.py"}""")
        assertTrue(reply, reply.startsWith("4 reference(s) of 'render' from pyright-langserver"))
        assertTrue(reply, reply.contains("1: [definition] def render(x):"))
        assertTrue(reply, reply.contains("pkg/c.py"))
        assertTrue(reply, reply.contains("5: return draw(1)"))
        assertFalse(reply, reply.contains("pkg/b.py"))
        assertFalse(reply, reply.contains("# render in a comment"))
        assertTrue(reply, reply.contains("other line(s) mention 'render' as text"))
        val methods = log.readLines()
        assertTrue(methods.toString(), "textDocument/didOpen" in methods)
        // workspace/configuration got an answer (one null per item), as servers wait for it.
        assertTrue(methods.toString(), "response:[null]" in methods)
        assertTrue("stopped when the files server exits: $methods", "shutdown" in methods && "exit" in methods)
    }

    @Test
    fun `text true and a switched off setting give text matches`() {
        val text = tool("files_find_references", """{"name": "render", "file": "pkg/a.py", "text": true}""")
        assertTrue(text, text.contains("# render in a comment"))
        val off = tool("files_find_references", """{"name": "render"}""", enabled = "0")
        assertTrue(off, off.contains("pkg/b.py"))
        assertTrue(
            off,
            off.contains("Language servers are off in AndCode's settings, so these are name matches, comments and strings included."),
        )
        assertFalse("no server started while off", log.exists())
    }

    @Test
    fun `the app's settings file turns it on and off`() {
        val config = File(folder.root, "language-servers.json")
        config.writeText("""{"enabled": false}""")
        val off = tool("files_find_references", """{"name": "render", "file": "pkg/a.py"}""", enabled = null, config = config)
        assertTrue(off, off.contains("# render in a comment"))
        config.writeText(LanguageServerConfig.text(true))
        val on = tool("files_find_references", """{"name": "render", "file": "pkg/a.py"}""", enabled = null, config = config)
        assertTrue(on, on.startsWith("4 reference(s)"))
    }

    @Test
    fun `the app looks for the servers the files server runs, in the home folders it searches as well`() {
        // GuestLanguageServers decides whether the Settings switch may turn on, by what is installed.
        val printed =
            python(
                listOf(
                    "import json",
                    "print(json.dumps(sorted({command[0] for server in m.LSP.SERVERS for command in server['commands']})))",
                    "print(json.dumps(sorted(m.LSP.HOME_BIN_DIRS)))",
                ),
            ).lines()

        assertEquals(GuestLanguageServers.PROGRAMS.sorted(), Json.decodeFromString<List<String>>(printed[0]))
        assertEquals(GuestLanguageServers.HOME_PROGRAM_DIRS.sorted(), Json.decodeFromString<List<String>>(printed[1]))
    }

    @Test
    fun `without an installed server it says so and falls back to text`() {
        val reply = tool("files_find_references", """{"name": "render", "file": "pkg/a.py"}""", withServer = false)
        assertTrue(reply, reply.contains("# render in a comment"))
        assertTrue(reply, reply.contains("no language server installed for python files"))
    }

    @Test
    fun `go to definition follows an aliased import`() {
        val reply = tool("files_find_symbol", """{"name": "draw", "at": "pkg/c.py:5"}""")
        assertEquals("'draw' at pkg/c.py:5 is defined at (pyright-langserver):\npkg/a.py:1: def render(x):", reply)
    }

    @Test
    fun `impact keeps confirmed callers as exact, adds the aliased one and drops the other render`() {
        val reply = tool(FILES_IMPACT, """{"symbol": "render", "file": "pkg/a.py", "depth": 1}""")
        assertTrue(reply, reply.contains("7 exact: helper"))
        assertTrue(reply, reply.contains("5 exact: main"))
        assertFalse(reply, reply.contains("other"))
        assertTrue(
            reply,
            reply.contains("Checked with pyright-langserver: its references are exact; 1 same-named use(s) it did not list left out."),
        )
    }

    @Test
    fun `a walk without the time a server needs to start matches by name and says so`() {
        val reply =
            tool(
                FILES_IMPACT,
                """{"symbol": "render", "file": "pkg/a.py", "depth": 1}""",
                // Less server time left than a start needs (MIN_START_S): the walk asks for none.
                before = listOf("m.MODULES['andcode_files_graph'].LSP_BUDGET_S = m.LSP.MIN_START_S - 1"),
            )

        assertTrue(reply, reply.contains("Language server not used: not enough time left in this call to start pyright-langserver."))
        assertTrue(reply, reply.contains("Callers matched by name."))
        assertTrue(reply, reply.contains("7 exact: helper"))
        assertFalse("no server started", log.exists())
    }

    @Test
    fun `files with uses are opened before each references call, even ones an earlier answer named`() {
        // A server names files it does not search unless they are open (pyright names files outside its
        // include in definition answers), so what an earlier answer named says nothing about the next one.
        val again = "m.handle({'jsonrpc': '2.0', 'id': 2, 'method': 'tools/call', 'params': request})"
        tool(
            "files_find_references",
            """{"name": "render", "file": "pkg/a.py"}""",
            // The first call opens no use file, so the server names pkg/c.py while it is closed.
            before = listOf("uses = m.LSP.MAX_SYNCED_USES", "m.LSP.MAX_SYNCED_USES = 0"),
            after = listOf("m.LSP.MAX_SYNCED_USES = uses", again),
        )
        val methods = log.readLines()
        val asked = methods.withIndex().filter { it.value == "textDocument/references" }.map { it.index }
        assertEquals(methods.toString(), 2, asked.size)
        assertEquals("only pkg/a.py opened first: $methods", 1, methods.subList(0, asked[0]).count { it == "textDocument/didOpen" })
        assertEquals(
            "pkg/b.py and pkg/c.py opened next: $methods",
            2,
            methods.subList(asked[0], asked[1]).count { it == "textDocument/didOpen" },
        )
    }

    @Test
    fun `files with uses are opened before a references call, as the server may search them only then`() {
        // pyright searches only the files its include setting names, and a tsconfig.json's include can
        // leave tests out: a use there is found only in an open file.
        tool("files_find_references", """{"name": "render", "file": "pkg/a.py"}""")
        assertEquals("pkg/a.py, pkg/b.py and pkg/c.py opened", 3, opensBeforeReferences())
    }

    @Test
    fun `uses in JavaScript are opened under a jsconfig too, as its include may leave them out`() {
        write("web/package.json", "{}")
        write("web/a.js", "function render(x) {", "  return x;", "}", "module.exports = { render };")
        write("web/c.js", "const { render } = require('./a');", "render(1);")
        File(bin, TYPESCRIPT_SERVER).apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        answers.writeText(
            JSONObject()
                .put(REFERENCES, JSONArray("""[["a.js", 0, 9], ["c.js", 0, 8], ["c.js", 1, 0]]"""))
                .put(DEFINITION, JSONArray("""[["a.js", 0, 9]]"""))
                .toString(),
        )
        val find = """{"name": "render", "file": "web/a.js"}"""
        tool("files_find_references", find)
        val unconfigured = opensBeforeReferences()
        log.delete()
        write("web/jsconfig.json", "{\"include\": [\"a.js\"]}")
        tool("files_find_references", find)
        assertEquals("a.js and c.js opened", 2, unconfigured)
        assertEquals("a.js and c.js opened under a jsconfig.json", 2, opensBeforeReferences())
    }

    private fun opensBeforeReferences(): Int {
        val methods = log.readLines()
        val asked = methods.indexOf("textDocument/references")
        assertTrue(methods.toString(), asked >= 0)
        return methods.subList(0, asked).count { it == "textDocument/didOpen" }
    }

    @Test
    fun `a file edited after the first question is sent to the server again before the next one`() {
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        "open('pkg/a.py', 'a').write('\\n\\ndef extra():\\n    return render(4)\\n')",
                        "again = {'name': 'files_find_references', 'arguments': {'name': 'render', 'file': 'pkg/a.py'}}",
                        "m.handle({'jsonrpc': '2.0', 'id': 2, 'method': 'tools/call', 'params': again})",
                    ),
            )
        assertTrue(reply, reply.startsWith("4 reference(s)"))
        val methods = log.readLines()
        val second = methods.lastIndexOf("textDocument/references")
        val change = methods.indexOf("textDocument/didChange")
        assertTrue("didChange sent before the second question: $methods", change in 0 until second)
    }

    @Test
    fun `a file the server read before it was edited is opened and asked again`() {
        val reply =
            tool(
                "files_find_symbol",
                """{"name": "helper"}""",
                after =
                    listOf(
                        // The server starts, then pkg/a.py changes without being open or named in an answer yet.
                        "m.LSP.client_for(os.path.abspath('pkg/c.py'), os.getcwd())",
                        "open('pkg/a.py', 'a').write('\\n# edited\\n')",
                        "at = {'name': 'files_find_symbol', 'arguments': {'name': 'draw', 'at': 'pkg/c.py:5'}}",
                        "answer = m.handle({'jsonrpc': '2.0', 'id': 2, 'method': 'tools/call', 'params': at})",
                        "print(answer['result']['content'][0]['text'])",
                    ),
            )
        assertTrue(reply, reply.contains("pkg/a.py:1: def render(x):"))
        val methods = log.readLines()
        val asked = methods.withIndex().filter { it.value == "textDocument/definition" }.map { it.index }
        assertEquals(methods.toString(), 2, asked.size)
        val reopened = methods.subList(asked[0], asked[1]).count { it == "textDocument/didOpen" }
        assertEquals("pkg/a.py opened between the two questions: $methods", 1, reopened)
    }

    @Test
    fun `an idle server is stopped`() {
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after = listOf(IMPORT_TIME, SLEEP_3, "print('RUNNING=' + json.dumps(m.LSP.running()))"),
                idleSeconds = 1,
            )
        assertTrue(reply, reply.contains("RUNNING=[]"))
    }

    /**
     * Calls run side by side: a server one call is using is not stopped to start another one past the
     * limit. With every server busy the new call is refused (it answers by name); once one is free it goes.
     */
    @Test
    fun `a server another call is using is not stopped to make room for another`() {
        val other = folder.newFolder("other")
        File(other, PYPROJECT).writeText("[project]\nname = \"other\"\n")
        File(other, X_PY).writeText("def render(z):\n    return z\n")
        val x = File(other, X_PY).canonicalPath
        val root = other.canonicalPath
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        HOLD_A_CLIENT,
                        "L.MAX_SERVERS = 1",
                        CLIENT_OF_THE_PROJECT,
                        "second, why = L.client_for(r'$x', r'$root')",
                        "print('BUSY=' + str(second is None) + ' ALIVE=' + str(first.alive()) + ' WHY=' + str(why))",
                        RELEASE_THE_CLIENT,
                        "second, why = L.client_for(r'$x', r'$root')",
                        "print('FREED=' + str(second is not None) + ' ALIVE=' + str(first.alive()))",
                        "L.release(second)",
                    ),
            )

        assertTrue(reply, reply.contains("BUSY=True ALIVE=True WHY=the 1 language servers that can run at once are busy with other calls"))
        assertTrue(reply, reply.contains("FREED=True ALIVE=False"))
    }

    /**
     * A call that would need a server for each of many folders (a call graph through every package of a
     * monorepo) would spend its time starting and stopping them: two slots, each refilled from the next
     * folder. So one call starts at most MAX_STARTS_PER_CALL, and the folders past that are matched by name.
     */
    @Test
    fun `one tool call starts at most two language servers, and stops none to make room for a third`() {
        // Canonical, as the client resolves a root: on some systems the temporary folder is behind a link.
        val others =
            (2..4).map { number ->
                folder.newFolder("project$number").also { other ->
                    File(other, PYPROJECT).writeText("[project]\nname = \"other$number\"\n")
                    File(other, X_PY).writeText("def render(z):\n    return z\n")
                }.canonicalPath
            }
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        HOLD_A_CLIENT,
                        // The call above left the fixture's server running: the first lookup reuses it.
                        "L.begin_call()",
                        CLIENT_OF_THE_PROJECT,
                        "second, _ = L.client_for(r'${others[0]}/x.py', r'${others[0]}')",
                        RELEASE_THE_CLIENT,
                        "L.release(second)",
                        "third, _ = L.client_for(r'${others[1]}/x.py', r'${others[1]}')",
                        "L.release(third)",
                        "fourth, why = L.client_for(r'${others[2]}/x.py', r'${others[2]}')",
                        "print('FOURTH=' + str(fourth is None) + ' WHY=' + str(why))",
                        "print('ALIVE=' + json.dumps(sorted(c.alive() for c in L._CLIENTS.values())))",
                        "L.begin_call()",
                        "fifth, _ = L.client_for(r'${others[2]}/x.py', r'${others[2]}')",
                        "print('FIFTH=' + str(fifth is not None))",
                        "L.release(fifth)",
                        "L.stop_all()",
                    ),
            )

        assertTrue(reply, reply.contains("FOURTH=True WHY=this call already started 2 language server(s), the most for one answer"))
        assertTrue(reply, reply.contains("so pyright-langserver is not started for ${others[2]}"))
        assertTrue(reply, reply.contains("ALIVE=[true, true]"))
        assertTrue(reply, reply.contains("FIFTH=True"))
    }

    @Test
    fun `past the count, a call that may build keeps the offline server instead of stopping it`() {
        File(bin, "rust-analyzer").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        write("Cargo.toml", "[package]", "name = \"demo\"")
        write("src/lib.rs", "pub fn render() {}")
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        HOLD_A_CLIENT,
                        "path, root = os.path.abspath('src/lib.rs'), os.getcwd()",
                        "offline, _ = L.client_for(path, root)",
                        "print('OFFLINE=' + str(offline is not None) + ' BUILDS=' + str(offline.builds))",
                        "L.release(offline)",
                        "with L.allowing_builds(True):",
                        "    L.begin_call()",
                        "    L._CALL.starts = 2",
                        "    kept, _ = L.client_for(path, root)",
                        "    print('KEPT=' + str(kept is offline) + ' BUILDS=' + str(kept.builds))",
                        "    L.release(kept)",
                        "    L._CALL.starts = 0",
                        "    afresh, _ = L.client_for(path, root)",
                        "    print('AFRESH=' + str(afresh is not offline) + ' BUILDS=' + str(afresh.builds))",
                        "    L.release(afresh)",
                        "L.stop_all()",
                    ),
            )

        assertTrue(reply, reply.contains("OFFLINE=True BUILDS=False"))
        assertTrue(reply, reply.contains("KEPT=True BUILDS=False"))
        assertTrue(reply, reply.contains("AFRESH=True BUILDS=True"))
    }

    @Test
    fun `the TypeScript server is told not to fetch type packages`() {
        File(bin, TYPESCRIPT_SERVER).apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        write("web/package.json", "{}")
        write("web/a.js", "function render(x) {", "  return x;", "}", "module.exports = { render };")
        // A use in another file too: an answer with the definition alone reads as thin, and is asked again.
        write("web/c.js", "const { render } = require('./a');", "render(1);")
        answers.writeText(
            JSONObject()
                .put(REFERENCES, JSONArray("""[["a.js", 0, 9], ["c.js", 0, 8], ["c.js", 1, 0]]"""))
                .put(DEFINITION, JSONArray("""[["a.js", 0, 9]]"""))
                .put("log_init", true)
                .toString(),
        )
        val server = File(bin, TYPESCRIPT_SERVER).canonicalPath
        val options =
            python(
                listOf(
                    "import json, os",
                    "print(json.dumps(m.LSP._initialization_options('js', [r'$server'], os.getcwd())))",
                ),
            )

        // Left to itself the server runs npm for @types packages it lacks: a download on a tool call.
        assertTrue(options, options.contains("\"disableAutomaticTypingAcquisition\": true"))
        tool("files_find_references", """{"name": "render", "file": "web/a.js"}""")
        val logged = log.readLines().first { it.startsWith("init:") }
        assertTrue(logged, logged.contains("\"options\": {\"disableAutomaticTypingAcquisition\": true}"))
    }

    @Test
    fun `a server past the memory cap is stopped, and not started again at once`() {
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        IMPORT_TIME,
                        HOLD_A_CLIENT,
                        // The server holds a few MB, so a cap of 1 MB is over the moment the watchdog looks.
                        "L.MEMORY_CAP_MB = 1",
                        "L.MEMORY_POLL_S = 0.2",
                        SLEEP_3,
                        "print('RUNNING=' + json.dumps(L.running()))",
                        "client, why = L.client_for(os.path.abspath('pkg/a.py'), os.getcwd())",
                        "print('WHY=' + str(why))",
                    ),
            )

        assertTrue(reply, reply.contains("RUNNING=[]"))
        assertTrue(reply, reply.contains("pyright-langserver was stopped over the memory cap"))
        assertTrue(reply, reply.contains("so it is not started again for"))
    }

    @Test
    fun `with the memory cap at 0 nothing is stopped for memory`() {
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        IMPORT_TIME,
                        HOLD_A_CLIENT,
                        "L.MEMORY_CAP_MB = 0",
                        "L.MEMORY_POLL_S = 0.2",
                        SLEEP_3,
                        "print('RUNNING=' + json.dumps(L.running()))",
                    ),
            )

        assertTrue(reply, reply.contains("RUNNING=[["))
    }

    @Test
    fun `a call gives its server back without waiting while another server starts`() {
        val reply =
            tool(
                "files_find_references",
                """{"name": "render", "file": "pkg/a.py"}""",
                after =
                    listOf(
                        "import threading, time",
                        HOLD_A_CLIENT,
                        CLIENT_OF_THE_PROJECT,
                        "held = threading.Event()",
                        // Holds the servers' lock for 2 s, as starting a server does.
                        "starting = threading.Thread(target=lambda: (L._LOCK.acquire(), held.set(), time.sleep(2), L._LOCK.release()))",
                        "starting.start()",
                        "held.wait()",
                        "began = time.monotonic()",
                        RELEASE_THE_CLIENT,
                        "print('WAITED=' + str(time.monotonic() - began > 1) + ' USERS=' + str(first.users))",
                        "starting.join()",
                    ),
            )

        assertTrue(reply, reply.contains("WAITED=False USERS=0"))
    }

    @Test
    fun `a name that ends its line is still found on it, so the server is asked or its absence named`() {
        write("pkg/lone.rb", "def render", "end", "", "render")
        val config = File(folder.root, "lsp.json")
        config.writeText(LanguageServerConfig.text(true))

        // "" is `in` every string: the lookup used to refuse a definition that ends its line.
        assertEquals("4", python(listOf("print(m.LSP.column_of(r'''${File(project, "pkg/lone.rb").canonicalPath}''', 1, 'render'))")))

        val reply = tool("files_find_references", """{"name": "render", "path": "pkg/lone.rb"}""", config = config)
        // No server for Ruby: said, where the reply used to fall back to text matches without a word.
        assertTrue(reply, reply.contains("Language server not used: no language server installed for ruby files (looked for solargraph"))
        assertTrue(reply, reply.contains("  4: render"))
    }

    @Test
    fun `without a definition the symbol index knows, the server is asked at a text match`() {
        File(bin, "clangd").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        write("pkg/util.c", "int target(void) {", "    return 1;", "}")
        // The fixture's paths are relative to the project folder, so clangd is rooted there.
        write("compile_flags.txt", "-std=c11")

        // C is not parsed for definitions; the stand-in clangd answers from the fixture wherever it is asked.
        val reply = tool("files_find_references", """{"name": "target", "path": "pkg/util.c"}""")

        assertTrue(reply, reply.startsWith("4 reference(s) of 'target' from clangd"))
        assertFalse("the text matches are not repeated as references", reply.contains("int target(void)"))
    }

    @Test
    fun `a file without a definition the symbol index knows is asked at its text match, or at the line given`() {
        File(bin, "clangd").apply {
            writeText(fakeServer.readText())
            setExecutable(true)
        }
        write("pkg/util.c", "int target(void) {", "    return 1;", "}")
        write("compile_flags.txt", "-std=c11")

        listOf(
            """{"name": "target", "file": "pkg/util.c"}""",
            """{"name": "target", "file": "pkg/util.c", "line": 1}""",
            """{"name": "target", "file": "${File(project, "pkg/util.c").canonicalPath}"}""",
        ).forEach { arguments ->
            val reply = tool("files_find_references", arguments)
            assertTrue("$arguments: $reply", reply.startsWith("4 reference(s) of 'target' from clangd"))
        }
    }

    @Test
    fun `text true lists text matches while servers are on, and does not call them off`() {
        val reply = tool("files_find_references", """{"name": "render", "text": true}""")

        assertTrue(reply, reply.contains("use(s) of 'render'") && reply.contains("# render in a comment"))
        assertFalse(reply, reply.contains("are off"))
    }

    @Test
    fun `with servers on and none for Kotlin, a Kotlin name is answered from the syntax tree and the servers are not called off`() {
        write("app/Ui.kt", "class Ui {", "    fun draw() {", "        Ui()", "    }", "}")
        val reply = tool("files_find_references", """{"name": "Ui"}""")
        assertTrue(reply, reply.contains("Language server not used: no language server installed for kotlin files"))
        assertFalse("the servers are on", reply.contains("are off"))
        if (starts(PYTHON, "-I", "-c", "import tree_sitter, tree_sitter_kotlin")) {
            // Read from the tree: the uses that reach the class, which are no text matches.
            assertTrue(reply, reply.contains("  3: Ui()  — creates Ui in Ui.draw"))
            assertTrue(reply, reply.contains("Kotlin files were read from their syntax trees where the guest has them"))
            assertFalse(reply, reply.contains("These are text matches."))
        } else {
            assertTrue(reply, reply.contains("These are text matches."))
        }
    }

    @Test
    fun `with min_confidence possible, a use the server did not list is a possible caller, of the same language only`() {
        write("app/Ui.kt", "class Ui {", "    fun draw() {", "        render()", "    }", "}")

        val reply = tool(FILES_IMPACT, """{"symbol": "render", "file": "pkg/a.py", "depth": 1, "min_confidence": "possible"}""")

        assertTrue(reply, reply.contains("possible: other — return render(5)"))
        assertFalse("a Kotlin call of a Python name is no caller", reply.contains("Ui"))
    }

    @Test
    fun `a qualified name the symbol index does not know is not asked of a language server`() {
        val reply = tool("files_find_references", """{"name": "Nowhere.render"}""")

        assertFalse("the same-named uses are another symbol's", reply.contains("reference(s) of"))
        assertTrue(
            reply,
            reply.contains("Language server not used: no definition of 'Nowhere.render' found here to ask about. These are text matches."),
        )
        // Said once: the note about the language server already gives the reason.
        assertFalse(reply, reply.contains("The symbol index has no definition"))
    }

    private fun write(
        path: String,
        vararg lines: String,
    ) {
        File(project, path).apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    /** A tool's reply text (and whatever [after] prints), failing the test if the tool reported an error. */
    private fun tool(
        name: String,
        arguments: String,
        enabled: String? = "1",
        config: File? = null,
        withServer: Boolean = true,
        before: List<String> = emptyList(),
        after: List<String> = emptyList(),
        idleSeconds: Int = 300,
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val path = if (withServer) "${bin.canonicalPath}:/usr/bin:/bin" else "/usr/bin:/bin"
        val output =
            python(
                listOf(
                    "import json, os",
                    "os.environ['PATH'] = r'''$path'''",
                    // Servers installed in this machine's home folders (~/.local/bin, ~/.cargo/bin) must not be found.
                    "os.environ['HOME'] = r'''${File(folder.root, "home").canonicalPath}'''",
                    "os.environ['FAKE_LSP_LOG'] = r'''${log.canonicalPath}'''",
                    "os.environ['FAKE_LSP_ANSWERS'] = r'''${answers.canonicalPath}'''",
                    "os.environ['ANDCODE_LSP_IDLE_S'] = '$idleSeconds'",
                    "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${File(folder.root, "cache").canonicalPath}'''",
                    if (enabled != null) "os.environ['ANDCODE_LSP'] = '$enabled'" else "os.environ.pop('ANDCODE_LSP', None)",
                    "os.environ['ANDCODE_LSP_CONFIG'] = r'''${(config ?: File(folder.root, "absent.json")).canonicalPath}'''",
                    "os.chdir(r'''${project.canonicalPath}''')",
                    "request = json.loads(r'''$request''')",
                ) + before +
                    listOf(
                        "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': request})",
                        "assert not reply['result'].get('isError'), reply",
                        "print(reply['result']['content'][0]['text'])",
                    ) + after,
            )
        return output
    }

    /** Loads the files server, which loads the scripts beside it, as module `m` and runs [lines]. */
    private fun python(lines: List<String>): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    (
                        listOf(
                            "import importlib.util",
                            "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                            "m = importlib.util.module_from_spec(spec)",
                            "spec.loader.exec_module(m)",
                        ) + lines
                    ).joinToString("\n", postfix = "\n"),
                )
            }
        val process = ProcessBuilder(PYTHON, "-I", "-B", driver.absolutePath).redirectErrorStream(true).start()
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
        // Lines of the Python driver, and names, that appear more than twice in this file.
        const val HOLD_A_CLIENT = "L = m.LSP"
        const val CLIENT_OF_THE_PROJECT = "first, _ = L.client_for(os.path.abspath('pkg/a.py'), os.getcwd())"
        const val RELEASE_THE_CLIENT = "L.release(first)"
        const val PYPROJECT = "pyproject.toml"
        const val X_PY = "x.py"
        const val REFERENCES = "references"
        const val DEFINITION = "definition"
        const val IMPORT_TIME = "import time"
        const val SLEEP_3 = "time.sleep(3)"
        const val TYPESCRIPT_SERVER = "typescript-language-server"
        const val PYTHON = "python3"

        val script: File =
            listOf("src/main/assets/scripts/andcode-files-mcp.py", "app/src/main/assets/scripts/andcode-files-mcp.py")
                .map(::File)
                .first { it.isFile }
        val fakeServer: File =
            listOf("src/test/resources/lsp/fake-language-server.py", "app/src/test/resources/lsp/fake-language-server.py")
                .map(::File)
                .first { it.isFile }

        // The tool that more than two tests call.
        const val FILES_IMPACT = "files_impact"
    }
}
