package com.yugahashimoto.andcode.runtime.local

import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs the guest's `and-code-run` MCP server under the host's python3, for the run tool tests. */
internal object RunMcpScriptDriver {
    /** A shell whose logs go to a temporary folder, and a bridge that must not be called. */
    const val SHELL_SETUP = "import tempfile\nm.SHELL = m.Shell(tempfile.mkdtemp())\ndef bridge(op, args): raise AssertionError(op)"

    /** One run_shell call, as a client writes it. */
    const val SHELL_CALL =
        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"run_shell","arguments":{"command":"export A=1"}}}"""

    val script: File =
        listOf("src/main/assets/scripts/andcode-run-mcp.py", "app/src/main/assets/scripts/andcode-run-mcp.py")
            .map(::File)
            .first { it.isFile }

    fun pythonStarts(): Boolean =
        runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)

    /** Loads the script as module `m` with fast polling, plus a fake bridge `bridge(op, args)` set by [setup], and runs [code]. */
    fun run(
        temp: TemporaryFolder,
        setup: String,
        code: String,
    ): String {
        val driver =
            temp.newFile("driver.py").apply {
                writeText(
                    "import importlib.util, json, socket, threading, http.server, time\n" +
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                        "m = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(m)\n" +
                        "m.CHECK_INTERVAL_S = 0.01\n" +
                        "m.SETTLE_S = 0.05\n" +
                        setup.trimIndent() + "\n" +
                        "m._call = bridge\n" +
                        code.trimIndent() + "\n",
                )
            }
        val out = temp.newFile("out.txt")
        val process =
            ProcessBuilder("python3", "-I", "-B", driver.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(out)
                .start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("python3 timed out")
        }
        val output = out.readText()
        check(process.exitValue() == 0) { output }
        driver.delete()
        out.delete()
        return output.trim()
    }
}
