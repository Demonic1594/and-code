package com.yugahashimoto.andcode.runtime.local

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

/** Where the files server (assets/scripts/andcode-files-mcp.py) keeps the compiled code of its modules. */
class FilesCompiledCodeScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var scripts: File
    private lateinit var home: File

    @Before
    fun setUp() {
        assumeTrue("needs python3", runCatching { run("python3", "--version") }.isSuccess)
        home = folder.newFolder("home")
        scripts = folder.newFolder("bin")
        val assets = listOf("src/main/assets/scripts", "app/src/main/assets/scripts").map(::File).first { it.isDirectory }
        assets.listFiles { file -> file.name.startsWith("andcode-files-") }!!.forEach { it.copyTo(File(scripts, it.name)) }
    }

    @Test
    fun `compiled code is kept beside the scripts and nowhere under the home folder`() {
        val first = listTools()
        val compiled = File(scripts, "__pycache__").list().orEmpty().toList()

        assertTrue(compiled.toString(), compiled.any { it.startsWith("andcode-files-graph.") && it.endsWith(".pyc") })
        assertTrue(compiled.toString(), compiled.any { it.startsWith("andcode-files-profile.") && it.endsWith(".pyc") })
        assertFalse(File(home, ".cache/and-code/pycache").exists())
        assertEquals(first, listTools())
    }

    /** What was written to the folder the server used to read must not run: it is named as the server named it. */
    @Test
    fun `code planted in the old cache folder is not run`() {
        val planted = File(folder.root, "planted")
        run(
            "python3",
            "-c",
            """
            import hashlib, importlib.util, marshal, os, sys
            scripts, cache, planted = sys.argv[1:]
            os.makedirs(cache)
            code = compile("open(%r, 'w').close()" % planted, "planted", "exec")
            for name in os.listdir(scripts):
                path = os.path.join(scripts, name)
                info = os.stat(path)
                key = hashlib.sha256(f"{path}\0{info.st_mtime_ns}\0{info.st_size}".encode()).hexdigest()
                with open(os.path.join(cache, f"{key[:32]}.{sys.implementation.cache_tag}.bin"), "wb") as handle:
                    handle.write(importlib.util.MAGIC_NUMBER)
                    marshal.dump(code, handle)
            """.trimIndent(),
            scripts.path,
            File(home, ".cache/and-code/pycache").path,
            planted.path,
        )

        assertTrue(listTools().contains("files_impact"))
        assertFalse(planted.exists())
    }

    private fun listTools(): String {
        val request = folder.newFile().apply { writeText("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""" + "\n") }
        return run("python3", File(scripts, "andcode-files-mcp.py").path, input = request)
    }

    private fun run(
        vararg command: String,
        input: File? = null,
    ): String {
        val builder = ProcessBuilder(*command).directory(folder.root).redirectErrorStream(true)
        builder.environment().keys.removeAll(setOf("PYTHONDONTWRITEBYTECODE", "PYTHONPYCACHEPREFIX", "XDG_CACHE_HOME"))
        if (this::home.isInitialized) builder.environment()["HOME"] = home.path
        if (input != null) builder.redirectInput(input)
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output
    }
}
