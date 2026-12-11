package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `andcode-run wait` and `andcode-run logs --grep` (`andcode-run.py`), run under the host's python3
 * against a fake app bridge and a real listening socket. Skipped without python3.
 */
class AndcodeRunScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun needsPython() {
        // Only whether python3 starts: a broken script must fail the tests, not skip them.
        val starts =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
        assumeTrue("needs python3", starts)
    }

    @Test
    fun `a server counts as up once its port answers, and not before`() {
        val answers =
            run(
                """
                state["procs"] = [proc(port=port, url="http://localhost:PORT")]
                ready, message = m.wait_ready("web", clock=tick, sleep=sleep)
                print(ready, message.splitlines()[0])
                state["procs"] = [proc(port=closed_port)]
                ready, message = m.wait_ready("web", timeout=5, clock=tick, sleep=sleep)
                print(ready, message.splitlines()[0], clock[0])
                # A port given to wait wins over the one it was started with.
                ready, _ = m.wait_ready("web", port=port, clock=tick, sleep=sleep)
                print(ready)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "True Ready: web: running, http://localhost:PORT, up 1 s",
                "False timed out after 5 s waiting for port CLOSED 5.0",
                "True",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a process that died is reported at once with its last output`() {
        val answers =
            run(
                """
                state["procs"] = [proc(status="crashed", exitCode=1)]
                state["log"] = "boot\nError: Cannot find module 'vite'\n"
                print(m.wait_ready("web", clock=tick, sleep=sleep), clock[0])
                state["procs"] = []
                print(m.wait_ready("web", clock=tick, sleep=sleep))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "(False, \"web: crashed, exit code 1\\n  $ npm run dev  (in /workspace/app)\\nlast output:\\n" +
                    "boot\\nError: Cannot find module 'vite'\") 0.0",
                "(False, 'no process named web; see `andcode-run list`')",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a line in the output, or staying up a few seconds, can mark it ready too`() {
        val answers =
            run(
                """
                state["procs"] = [proc()]
                state["log"] = "starting\n"
                ready, message = m.wait_ready("web", log_text="ready in", timeout=3, clock=tick, sleep=sleep)
                print(ready, message.splitlines()[0])
                state["log"] = "starting\n  VITE ready in 300 ms\n"
                print(m.wait_ready("web", log_text="ready in", clock=tick, sleep=sleep)[0])
                uptimes = iter([0, 1, 4])
                def listing(op, args):
                    if op == "list":
                        return {"processes": [proc(uptimeSeconds=next(uptimes))]}
                    return fake_call(op, args)
                m.call = listing
                clock[0] = 0
                print(m.wait_ready("web", clock=tick, sleep=sleep)[0], clock[0])
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "False timed out after 3 s waiting for \"ready in\" in its output",
                "True",
                "True 2.0",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `logs keep only the lines a pattern finds, and a bad pattern is refused`() {
        val answers =
            run(
                """
                state["log"] = "GET / 200\nGET /api 500 boom\nwarn: slow\nGET /x 500\n"
                print(cli("logs", "web", "--grep", " 500"))
                print(cli("logs", "web", "--grep", "nothing"))
                print(cli("logs", "web", "--grep", "("))
                print(cli("logs", "web", "--chars", "11"))
                print(asked[-1])
                cli("logs", "web", "--grep", "x")
                print(asked[-1])
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "(0, 'GET /api 500 boom\\nGET /x 500', '')",
                "(0, \"no lines match 'nothing'\", '')",
                "(2, '', 'andcode-run: error: --grep is not a valid regular expression: " +
                    "missing ), unterminated subpattern at position 0')",
                "(0, 'GET /x 500', '')",
                "{'name': 'web', 'characters': 11}",
                "{'name': 'web', 'characters': 100000}",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `wait answers with its exit code, as JSON on request, and checks its options`() {
        val answers =
            run(
                """
                state["procs"] = [proc(port=port)]
                print(cli("wait", "web"))
                print(cli("--json", "wait", "web"))
                state["procs"] = [proc(status="exited", exitCode=0)]
                code, out, err = cli("wait", "web")
                print(code, out, err)
                print(cli("wait", "web", "--timeout", "0"))
                print(cli("wait", "web", "--port", "70000"))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "(0, 'Ready: web: running, up 1 s\\n  $ npm run dev  (in /workspace/app)', '')",
                "(0, '{\"ready\": true, \"message\": \"Ready: web: running, up 1 s\\\\n  $ npm run dev  (in /workspace/app)\"}', '')",
                "1  (no output)",
                "(2, '', 'andcode-run: error: --timeout must be more than 0 and at most 600 seconds')",
                "(2, '', 'andcode-run: error: --port must be between 1 and 65535')",
            ),
            answers.lines(),
        )
    }

    /** Loads the script as module `m`, with a fake app bridge, clock and servers, and runs [code]. */
    private fun run(code: String): String {
        val driver =
            folder.newFile().apply {
                writeText(
                    "import importlib.util\n" +
                        "spec = importlib.util.spec_from_file_location('m', r'''${script.absolutePath}''')\n" +
                        "m = importlib.util.module_from_spec(spec)\n" +
                        "spec.loader.exec_module(m)\n" +
                        FAKE_BRIDGE + "\n" +
                        code + "\n",
                )
            }
        val out = folder.newFile()
        // -B: loading the script must not leave a __pycache__ beside it in the assets.
        val process = ProcessBuilder("python3", "-I", "-B", driver.absolutePath).redirectErrorStream(true).redirectOutput(out).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("python3 timed out")
        }
        val output = out.readText()
        check(process.exitValue() == 0) { output }
        return output.trim()
    }

    private companion object {
        val script: File =
            listOf("src/main/assets/scripts/andcode-run.py", "app/src/main/assets/scripts/andcode-run.py")
                .map(::File)
                .first { it.isFile }

        // A server listening on `port`, a port nothing listens on, the app's process list and logs in
        // `state`, and a clock that moves only when the script sleeps. Ports print as PORT and CLOSED.
        val FAKE_BRIDGE =
            """
            import contextlib, io, socket
            server = socket.socket()
            server.bind(("127.0.0.1", 0))
            server.listen()
            port = server.getsockname()[1]
            probe = socket.socket()
            probe.bind(("127.0.0.1", 0))
            closed_port = probe.getsockname()[1]
            probe.close()
            state = {"procs": [], "log": ""}
            asked = []
            def fake_call(op, args):
                if op == "list":
                    return {"processes": [dict(p) for p in state["procs"]]}
                if op == "logs":
                    asked.append(args)
                    return {"name": args["name"], "log": state["log"][-args["characters"]:]}
                raise AssertionError(op)
            m.call = fake_call
            m.time.sleep = lambda seconds: None
            clock = [0.0]
            def tick():
                return clock[0]
            def sleep(seconds):
                clock[0] += seconds
            def proc(**fields):
                base = {"name": "web", "status": "running", "command": "npm run dev", "directory": "/workspace/app", "uptimeSeconds": 1}
                return dict(base, **fields)
            def hide_ports(text):
                return text.replace(str(port), "PORT").replace(str(closed_port), "CLOSED")
            def cli(*argv):
                out, err = io.StringIO(), io.StringIO()
                with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                    try:
                        code = m.main(list(argv))
                    except SystemExit as exit:
                        code = exit.code
                last_error = (err.getvalue().strip().splitlines() or [""])[-1]
                return code, hide_ports(out.getvalue().strip()), last_error
            _print = print
            def print(*values):
                _print(*(hide_ports(str(v)) for v in values))
            """.trimIndent()
    }
}
