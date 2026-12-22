package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * How a test run started by `files_run_tests` lives beside the files server's other calls, and after the
 * server that started it: real servers over stdio, with a stand-in `gradlew` that takes `SLEEP` seconds.
 * A device test had one call wait for 85 s hold up every read sent after it, and lost a run's result when
 * the app restarted the server.
 */
class FilesTestJobsScriptTest : FilesScriptProject() {
    @Before
    fun writeGradleProject() {
        write("settings.gradle.kts", "include(\":app\")")
        write("app/build.gradle.kts", "plugins { kotlin(\"jvm\") }")
        write("app/src/test/kotlin/demo/SumsTest.kt", "package demo", "", "class SumsTest")
        write(
            "gradlew",
            "#!/bin/sh",
            "sleep \"\$SLEEP\"",
            "mkdir -p app/build/test-results/test",
            "echo '<testsuite tests=\"1\"><testcase name=\"a\" classname=\"demo.SumsTest\"/></testsuite>' \\",
            "    > app/build/test-results/test/TEST-demo.SumsTest.xml",
        )
        File(project, "gradlew").setExecutable(true)
    }

    @Test
    fun `other calls are answered while a run is waited for, and an edit after it waits its turn`() {
        // One worker: a call that only waits takes no thread from the others.
        val order =
            serve(
                "s = Server(SLEEP='2', ANDCODE_FILES_WORKERS='1')",
                RUN,
                "s.call(2, 'files_search', pattern='SumsTest')",
                "s.call(3, 'files_test_results')",
                "s.call(4, 'files_edit', edits=[dict(path=TEST[0], old_text='SumsTest', new_text='MoreTest')])",
                "s.call(5, 'files_search', pattern='MoreTest')",
                "show(s.reply(5), [reply[0] for reply in s.replies], s.reply(3), s.reply(1))",
            )

        assertTrue(order[0], order[0].startsWith("1 match(es)"))
        assertEquals("[2,3,1,4,5]", order[1])
        assertEquals("- t1 (.): running", order[2])
        assertTrue(order[3], order[3].startsWith("PASSED: 0 failed, 1 passed"))
    }

    @Test
    fun `cancelling a call that waits for a run ends the run, unless the client only stopped waiting for the reply`() {
        val (stopped, going, stoppedLater) =
            serve(
                "s = Server(SLEEP='3')",
                // Answered once the calls before it have begun, and a run among them has started.
                "def begun(id):",
                "    s.call(id, 'files_test_results')",
                "    s.reply(id)",
                RUN,
                "begun(2)",
                "s.cancel(1, 'AbortError: This operation was aborted')",
                "s.call(3, 'files_run_tests', files=TEST)",
                "begun(4)",
                "s.cancel(3, 'McpError: MCP error -32001: Request timed out')",
                "s.call(5, 'files_test_results', job='t1')",
                "s.call(6, 'files_test_results', job='t2')",
                "s.reply(6)",
                "s.call(7, 'files_run_tests', files=TEST, wait=0)",
                "s.call(8, 'files_test_results', job='t3')",
                "begun(9)",
                "s.cancel(8, '')",
                "s.call(10, 'files_test_results', job='t3')",
                "s.reply(10)",
                "answered = {id for id, _ in s.replies}",
                "show(s.reply(5), s.reply(6) + str({1, 3, 8} & answered), s.reply(10))",
            )

        assertTrue(stopped, stopped.startsWith("CANCELLED"))
        assertTrue(going, going.startsWith("PASSED") && going.endsWith("set()"))
        assertTrue(stoppedLater, stoppedLater.startsWith("CANCELLED"))
    }

    @Test
    fun `a run's result is kept for a later server, whose runs get new ids`() {
        val (first, kept, later) =
            serve(
                "s = Server(SLEEP='0')",
                RUN,
                "first = s.reply(1)",
                "s.close()",
                "s = Server(SLEEP='9')",
                "s.call(1, 'files_test_results', job='t1')",
                "s.call(2, 'files_test_results')",
                "s.call(3, 'files_run_tests', files=TEST, wait=0)",
                "show(first, s.reply(1), s.reply(2) + '; ' + s.reply(3))",
            )

        assertTrue(kept, kept.startsWith(first))
        assertTrue(kept, kept.endsWith("This run ended just now, in another session or before a restart."))
        assertTrue(later, later.startsWith("- t1 (.): PASSED: 0 failed, 1 passed"))
        assertTrue(later, later.contains("(job t2, "))
    }

    @Test
    fun `a run whose server was closed or killed is reported as interrupted`() {
        val (closed, killed) =
            serve(
                "for end in ('close', 'kill'):",
                "    s = Server(SLEEP='30')",
                "    s.call(1, 'files_run_tests', files=TEST, wait=1)",
                "    s.reply(1)",
                "    getattr(s, end)()",
                "s = Server()",
                "s.call(1, 'files_test_results', job='t1')",
                "s.call(2, 'files_test_results', job='t2')",
                "show(s.reply(1), s.reply(2))",
            )

        assertTrue(closed, closed.startsWith("INTERRUPTED, as the files server stopped: 0 failed, 0 passed"))
        assertTrue(killed, killed.startsWith("INTERRUPTED: the files server stopped while the tests were running"))
    }

    @Test
    fun `another session's run can be waited for but not cancelled`() {
        val (listed, refused, waited) =
            serve(
                "mine, other = Server(SLEEP='3'), Server()",
                "mine.call(1, 'files_run_tests', files=TEST, wait=0)",
                "mine.reply(1)",
                "other.call(1, 'files_test_results')",
                "other.call(2, 'files_test_results', job='t1', cancel=True)",
                "other.call(3, 'files_test_results', job='t1')",
                "other.call(4, 'files_test_results', job='../t1')",
                "show(other.reply(1), other.reply(2) + '; ' + other.reply(4), other.reply(3))",
            )

        assertEquals("- t1 (.): running, started by another session", listed)
        assertTrue(refused, refused.startsWith("test run t1 was started by another session, which alone can cancel it; no test run ../t1"))
        assertTrue(waited, waited.startsWith("PASSED: 0 failed, 1 passed"))
    }

    @Test
    fun `only finished runs are removed once there are more than are kept`() {
        val left =
            python(
                "import json, pathlib",
                "tests = m.MODULES['andcode_files_tests']",
                "base = tests._cache_dir()",
                // As versions before this one named them: oldest, whatever their number.
                "names = ['20261222-101500-t9'] + [f't{n}' for n in range(1, 13)]",
                "for name in names:",
                "    (base / name).mkdir()",
                "pid = os.getpid()",
                "job = dict(root='/', scope='', runs=[], started=0, timeout=9, pid=pid)",
                "job.update(server=tests._started_at(pid), ended=None, text=None)",
                "(base / 't1' / 'job.json').write_text(json.dumps(job))",
                "tests._prune(base)",
                "print(*sorted((p.name for p in base.iterdir()), key=lambda name: int(name[1:])), tests._reserve(base)[0])",
                environment = mapOf(CACHE to cache()),
            )

        assertEquals("t1 t3 t4 t5 t6 t7 t8 t9 t10 t11 t12 t13", left)
        assertFalse(File(cache(), "t2").exists())
    }

    @Test
    fun `what is no run's record is passed over, and another project's result says whose it is`() {
        val seen =
            python(
                "import json, shutil",
                "tests = m.MODULES['andcode_files_tests']",
                "base = tests._cache_dir()",
                "good = dict(root='/elsewhere', scope='', runs=['x'], started=1, timeout=9, pid=1, server='', ended=2, text='PASSED: 1')",
                "bad = [dict(pid='7'), dict(pid=1.5), dict(text=''), dict(text=5), dict(ended=None), dict(runs=[1]), dict(root=None)]",
                "def store(name, job):",
                "    (base / name).mkdir()",
                "    (base / name / 'job.json').write_text(json.dumps(job))",
                "for number, odd in enumerate(bad, 2):",
                "    store(f't{number}', {**good, 'root': os.getcwd(), **odd})",
                "store('t1', good)",
                "store('t1.bak', {**good, 'root': os.getcwd()})",
                "print(tests.tool_test_results({}), '|', tests.tool_test_results({'job': 't1'}).split(' ended ')[0].replace(chr(10), ' '))",
                environment = mapOf(CACHE to cache()),
            )

        assertEquals("No test runs here yet. | PASSED: 1 This run of /elsewhere, another project,", seen)
    }

    private fun cache() = "${folder.root.canonicalPath}/runs"

    /** Runs [lines], which start servers and `show` their results, and returns what was shown. */
    private fun serve(vararg lines: String): List<String> {
        val shown = JSONArray(python(server.lines() + lines, mapOf(CACHE to cache())).lines().last())
        return List(shown.length()) { shown.get(it).toString() }
    }

    private companion object {
        const val CACHE = "ANDCODE_TEST_CACHE"
        const val RUN = "s.call(1, 'files_run_tests', files=TEST)"

        /** A files server in a process of its own. A reply that never comes ends the script (the alarm), which ends the servers. */
        val server =
            """
            import json, signal, subprocess, sys, time
            signal.alarm(60)
            TEST = ['app/src/test/kotlin/demo/SumsTest.kt']
            def show(*values):
                print(json.dumps(values))
            class Server:
                def __init__(self, **env):
                    command = [sys.executable, '-I', '-B', m.__file__]
                    pipe = subprocess.PIPE
                    self.process = subprocess.Popen(command, stdin=pipe, stdout=pipe, text=True, env={**os.environ, **env})
                    self.replies = []
                def send(self, **message):
                    print(json.dumps({'jsonrpc': '2.0', **message}), file=self.process.stdin, flush=True)
                def call(self, id, name, **arguments):
                    self.send(id=id, method='tools/call', params={'name': name, 'arguments': arguments})
                def cancel(self, id, reason):
                    self.send(method='notifications/cancelled', params={'requestId': id, 'reason': reason})
                def reply(self, id):
                    while id not in dict(self.replies):
                        reply = json.loads(self.process.stdout.readline())
                        self.replies.append((reply['id'], reply['result']['content'][0]['text']))
                    return dict(self.replies)[id]
                def close(self):
                    self.process.stdin.close()
                    self.process.wait()
                def kill(self):
                    self.process.kill()
                    self.process.wait()
            """.trimIndent()
    }
}
