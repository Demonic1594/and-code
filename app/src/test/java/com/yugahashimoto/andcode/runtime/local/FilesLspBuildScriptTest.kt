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
import java.util.concurrent.TimeUnit

/**
 * A language-server lookup must not download or compile without the user's go-ahead, and an empty answer
 * must not read as "no references". On a big Rust workspace the first lookup had rust-analyzer fetch over
 * a gigabyte of crates and run `cargo check --workspace`, then answer 0 references for a name used 30
 * times. The stand-in server (`lsp/fake-language-server.py`) is installed as `rust-analyzer` and `zls`.
 */
class FilesLspBuildScriptTest {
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
        write("Cargo.toml", "[package]", "name = \"demo\"", "version = \"0.1.0\"")
        write("src/lib.rs", "pub fn hello() -> u32 { 1 }", "pub fn a() -> u32 { hello() }", "pub fn b() -> u32 { hello() + hello() }")
        for (name in listOf("rust-analyzer", "zls")) {
            File(bin, name).apply {
                writeText(fakeServer.readText())
                setExecutable(true)
            }
        }
    }

    @Test
    fun `rust-analyzer reads the project offline, and builds only when the call allows it`() {
        answer("""[["src/lib.rs", 0, 7], ["src/lib.rs", 1, 20], ["src/lib.rs", 2, 20], ["src/lib.rs", 2, 30]]""")
        val offline = tool("""{"name": "hello", "file": "src/lib.rs"}""")
        assertTrue(offline, offline.startsWith("4 reference(s) of 'hello' from rust-analyzer"))
        val first = JSONObject(log.readLines().first { it.startsWith("init:") }.removePrefix("init:"))
        assertEquals("true", first.getString("offline"))
        val options = first.getJSONObject("options")
        assertFalse(options.toString(), options.getJSONObject("cargo").getJSONObject("buildScripts").getBoolean("enable"))
        assertFalse(options.toString(), options.getJSONObject("procMacro").getBoolean("enable"))
        assertFalse(options.toString(), options.getBoolean("checkOnSave"))

        log.delete()
        val built = tool("""{"name": "hello", "file": "src/lib.rs", "allow_build": true}""")
        assertTrue(built, built.startsWith("4 reference(s) of 'hello' from rust-analyzer"))
        val second = JSONObject(log.readLines().first { it.startsWith("init:") }.removePrefix("init:"))
        assertTrue(second.toString(), second.isNull("offline"))
        assertTrue(second.toString(), second.isNull("options"))
    }

    @Test
    fun `an answer with only the definition gives text matches that say so, not no references`() {
        answer("""[["src/lib.rs", 0, 7]]""")
        val reply = tool("""{"name": "hello", "file": "src/lib.rs"}""")
        val lines = reply.lines()
        assertTrue(reply, lines[0].startsWith("3 use(s) of 'hello' in 1 file(s)"))
        val fallback = "rust-analyzer found no references, but the name is used as text at src/lib.rs:2 and 1 more line(s)"
        assertTrue(reply, lines[1].contains(fallback))
        assertTrue(reply, lines[1].endsWith("These are text matches."))
        assertFalse(reply, reply.contains("reference(s) of 'hello' from rust-analyzer"))

        val impact = tool("""{"symbol": "hello", "file": "src/lib.rs", "depth": 1}""", "files_impact")
        assertFalse(impact, impact.contains("No callers found"))
        assertTrue(impact, impact.lines()[1].startsWith("Language server not used: rust-analyzer found no references"))
        assertTrue(impact, impact.contains("exact: a"))
    }

    @Test
    fun `a server that runs the project's build as it loads is not started without allow_build`() {
        File(project, "Cargo.toml").delete()
        File(project, "src").deleteRecursively()
        write("build.zig", "// zig build")
        write("main.zig", "fn hello() void {}", "fn a() void { hello(); }")
        answer("""[["main.zig", 0, 3], ["main.zig", 1, 14]]""")
        val reply = tool("""{"name": "hello", "file": "main.zig"}""")
        assertTrue(reply, reply.contains("zls was not started: it runs the project's build.zig"))
        assertTrue(reply, reply.contains("allow_build: true"))
        assertFalse("nothing started: ${if (log.exists()) log.readText() else ""}", log.exists())
        val allowed = tool("""{"name": "hello", "file": "main.zig", "allow_build": true}""")
        assertTrue(allowed, allowed.startsWith("2 reference(s) of 'hello' from zls"))
    }

    private fun answer(references: String) {
        answers.writeText(
            JSONObject()
                .put("references", JSONArray(references))
                .put("definition", JSONArray())
                .put("log_init", true)
                .toString(),
        )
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

    /** One call's reply in a fresh files server, so each call starts its own language server. */
    private fun tool(
        arguments: String,
        name: String = "files_find_references",
    ): String {
        val request = JSONObject().put("name", name).put("arguments", JSONObject(arguments))
        val driver =
            folder.newFile().apply {
                writeText(
                    listOf(
                        "import importlib.util, json, os",
                        "os.environ['PATH'] = r'''${bin.canonicalPath}:/usr/bin:/bin'''",
                        "os.environ['HOME'] = r'''${File(folder.root, "home").canonicalPath}'''",
                        "os.environ['FAKE_LSP_LOG'] = r'''${log.canonicalPath}'''",
                        "os.environ['FAKE_LSP_ANSWERS'] = r'''${answers.canonicalPath}'''",
                        "os.environ['ANDCODE_GRAPH_CACHE'] = r'''${File(folder.root, "cache").canonicalPath}'''",
                        "os.environ['ANDCODE_LSP'] = '1'",
                        "os.environ.pop('ANDCODE_LSP_BUILD', None)",
                        "os.environ['ANDCODE_LSP_CONFIG'] = r'''${File(folder.root, "absent.json").canonicalPath}'''",
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')",
                        "m = importlib.util.module_from_spec(spec)",
                        "spec.loader.exec_module(m)",
                        "os.chdir(r'''${project.canonicalPath}''')",
                        "reply = m.handle({'jsonrpc': '2.0', 'id': 1, 'method': 'tools/call', 'params': json.loads(r'''$request''')})",
                        "assert not reply['result'].get('isError'), reply",
                        "print(reply['result']['content'][0]['text'])",
                        "m.LSP.stop_all()",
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
