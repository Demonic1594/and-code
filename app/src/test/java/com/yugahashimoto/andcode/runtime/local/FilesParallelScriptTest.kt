package com.yugahashimoto.andcode.runtime.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The files server answers tool calls on a few worker threads. A device test sent 12 read-only calls in
 * one turn and saw them answered one after another, the last after 17 s where it took 98 ms alone. Here
 * stand-in tools that sleep and log when they ran show that reads overlap, that each reply is one whole
 * line with its request's id, that a tool not marked read-only runs alone and in order, and that a
 * cancelled call is dropped.
 */
class FilesParallelScriptTest : FilesScriptProject() {
    @Test
    fun `read-only calls sent together run side by side`() {
        val (replies, log) = serve(List(3) { call(it + 1, READ, "r$it") })

        assertEquals(setOf("1", "2", "3"), replies.map { it.get("id").toString() }.toSet())
        val reads = log.filter { it.kind == "read" }
        assertEquals(3, reads.size)
        // All three were running at one moment: the last to start began before the first to end finished.
        assertTrue(log.toString(), reads.maxOf { it.start } < reads.minOf { it.end })
    }

    @Test
    fun `a batch sent after a first call still runs side by side`() {
        // The thread that answered the first call is idle but may not have woken when the batch arrives;
        // the batch still gets threads of its own.
        val requests = listOf(call(1, READ, "first", sleep = 0.05), pause(0.3)) + List(3) { call(it + 2, READ, "r$it") }

        val (replies, log) = serve(requests)

        assertEquals(4, replies.size)
        val batch = log.filter { it.tag != "first" }
        assertEquals(3, batch.size)
        assertTrue(log.toString(), batch.maxOf { it.start } < batch.minOf { it.end })
    }

    @Test
    fun `replies stay whole lines with their own ids`() {
        // Big replies written by three threads at once, and ids of every JSON kind a client may use.
        val ids = listOf<Any>(7, "seven", JSONObject().put("weird", 1), 8, "id-9", 10)
        val requests = ids.mapIndexed { i, id -> call(id, READ, "t$i", sleep = 0.05, size = 200_000) }

        val (replies, _) = serve(requests)

        assertEquals(ids.size, replies.size)
        val byId = replies.associateBy { it.get("id").toString() }
        ids.forEachIndexed { i, id ->
            val text = byId.getValue(id.toString()).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            assertEquals("t$i:" + "x".repeat(200_000), text)
        }
    }

    @Test
    fun `a call that is not read-only runs alone, in the order it was sent`() {
        val requests =
            listOf(
                call(1, READ, "before", sleep = 0.3),
                call(2, WRITE, "w1"),
                call(3, WRITE, "w2"),
                call(4, READ, "after1"),
                call(5, READ, "after2"),
            )

        val (replies, log) = serve(requests)

        assertEquals(5, replies.size)
        val at = log.associateBy { it.tag }
        assertTrue(log.toString(), at.getValue("w1").start >= at.getValue("before").end)
        assertTrue(log.toString(), at.getValue("w2").start >= at.getValue("w1").end)
        assertTrue(log.toString(), at.getValue("after1").start >= at.getValue("w2").end)
        assertTrue(log.toString(), at.getValue("after2").start >= at.getValue("w2").end)
    }

    @Test
    fun `a cancelled call waiting its turn is dropped and a running one goes unanswered`() {
        val cancel = { id: Int -> """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$id}}""" }
        val requests =
            listOf(call(1, READ, "running", sleep = 0.4), call(2, READ, "waiting"), pause(0.1), cancel(2), cancel(1), call(3, READ, "next"))

        // One worker, so call 1 is running and call 2 still waiting when the cancels arrive.
        val (replies, log) = serve(requests, workers = 1)

        assertEquals(listOf("3"), replies.map { it.get("id").toString() })
        assertEquals(listOf("running", "next"), log.map { it.tag })
    }

    @Test
    fun `a call that reuses a running call's id is answered too before the server ends`() {
        // Only a client breaking JSON-RPC sends one, but the slower call's reply must not be lost when input ends.
        val (replies, _) = serve(listOf(call(1, READ, "slow"), call(1, READ, "quick", sleep = 0.05)))

        assertEquals(listOf("quick:", "slow:"), replies.map { text(it) })
    }

    @Test
    fun `a tool name that is not a string is an unknown tool and the server keeps serving`() {
        val odd = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":["$READ"],"arguments":{}}}"""

        val (replies, _) = serve(listOf(odd, call(2, READ, "after", sleep = 0.0)))

        val byId = replies.associateBy { it.get("id").toString() }
        assertTrue(replies.toString(), text(byId.getValue("1")).startsWith("unknown tool"))
        assertEquals("after:", text(byId.getValue("2")))
    }

    @Test
    fun `SIGTERM stops the server while a client has stopped reading its replies`() {
        // More replies than a pipe holds leave a worker blocked writing one: exiting must not wait for it.
        val ended =
            python(
                "import json, signal, subprocess, sys, time",
                "code = r'''",
                "import importlib.util, sys",
                "spec = importlib.util.spec_from_file_location('srv', sys.argv[1])",
                "srv = importlib.util.module_from_spec(spec)",
                "spec.loader.exec_module(srv)",
                "srv.TOOLS.append({'name': '$READ', 'annotations': {'readOnlyHint': True}})",
                "srv.HANDLERS['$READ'] = lambda args: 'x' * 20000",
                "srv.main()",
                "'''",
                "server = subprocess.Popen(",
                "    [sys.executable, '-I', '-B', '-c', code, m.__file__],",
                "    stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,",
                ")",
                "for i in range(20):",
                "    call = {'jsonrpc': '2.0', 'id': i, 'method': 'tools/call', 'params': {'name': '$READ', 'arguments': {}}}",
                "    server.stdin.write((json.dumps(call) + '\\n').encode())",
                "server.stdin.flush()",
                "time.sleep(2)",
                "server.send_signal(signal.SIGTERM)",
                "try:",
                "    print('exit', server.wait(timeout=10))",
                "except subprocess.TimeoutExpired:",
                "    server.kill()",
                "    print('still running')",
            )

        assertEquals("exit 0", ended.lines().last())
    }

    @Test
    fun `reads run together and anything that changes files runs alone`() {
        val shared = python("print(' '.join(sorted(m._shared_tools())))").split(" ").toSet()

        val reads =
            listOf("files_search", "files_find_symbol", "files_read_symbol", "files_git_blame", "files_outline", "files_change_impact")
        reads.forEach { assertTrue(it, it in shared) }
        val changes =
            listOf(
                "files_edit",
                "files_apply_patch",
                "files_structural_replace",
                "files_rename_symbol",
                "files_run_tests",
                "files_lint",
                "files_repo_note",
            )
        changes.forEach { assertFalse(it, it in shared) }
    }

    @Test
    fun `the call graph's disk cache works from any worker thread`() {
        // SQLite refuses a connection made on another thread unless asked not to; the cache then fell
        // silent and every call parsed the files again.
        val found =
            python(
                "import threading",
                "g = m.MODULES['andcode_files_graph']",
                "g._disk()",
                "seen = []",
                "def other():",
                "    g._disk().put({'a.kt': (1, 2, {'v': 1})})",
                "    seen.append(sorted(g._disk().get(['a.kt'])))",
                "thread = threading.Thread(target=other)",
                "thread.start()",
                "thread.join()",
                "print(seen)",
            )

        assertEquals("[['a.kt']]", found)
    }

    private data class Ran(
        val tag: String,
        val kind: String,
        val start: Double,
        val end: Double,
    )

    private fun call(
        id: Any,
        name: String,
        tag: String,
        sleep: Double = 0.4,
        size: Int = 0,
    ): String {
        val arguments = JSONObject().put("tag", tag).put("sleep", sleep).put("size", size)
        val params = JSONObject().put("name", name).put("arguments", arguments)
        return JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call").put("params", params).toString()
    }

    private fun text(reply: JSONObject) = reply.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")

    /** A line [serve] does not send: it waits [seconds] before sending the next one. */
    private fun pause(seconds: Double) = "pause $seconds"

    /** Runs the server's stdio loop over [requests] with two stand-in tools; its replies and when each tool ran. */
    private fun serve(
        requests: List<String>,
        workers: Int? = null,
    ): Pair<List<JSONObject>, List<Ran>> {
        val output =
            python(
                "import io, json, os, sys, threading, time",
                if (workers != null) "os.environ['ANDCODE_FILES_WORKERS'] = '$workers'" else "",
                "log, lock = [], threading.Lock()",
                "def stand_in(kind):",
                "    def run(args):",
                "        start = time.monotonic()",
                "        time.sleep(args['sleep'])",
                "        with lock:",
                "            log.append([args['tag'], kind, start, time.monotonic()])",
                "        return args['tag'] + ':' + 'x' * args['size']",
                "    return run",
                "m.TOOLS.append({'name': '$READ', 'annotations': {'readOnlyHint': True}})",
                "m.TOOLS.append({'name': '$WRITE', 'annotations': {'readOnlyHint': False}})",
                "m.HANDLERS['$READ'] = stand_in('read')",
                "m.HANDLERS['$WRITE'] = stand_in('write')",
                "def feed(lines):",
                "    for line in lines:",
                "        if line.startswith('pause '):",
                "            time.sleep(float(line[6:]))",
                "        else:",
                "            yield line + '\\n'",
                "sys.stdin = feed(json.loads(r'''${JSONArray(requests)}'''))",
                "out, sys.stdout = sys.stdout, io.StringIO()",
                "m.main()",
                "replies, sys.stdout = sys.stdout.getvalue(), out",
                "print(json.dumps({'replies': replies.splitlines(), 'log': sorted(log, key=lambda row: row[2])}))",
            )
        val result = JSONObject(output.lines().last())
        val lines = result.getJSONArray("replies")
        val replies = (0 until lines.length()).map { JSONObject(lines.getString(it)) }
        val rows = result.getJSONArray("log")
        val log =
            (0 until rows.length()).map {
                val row = rows.getJSONArray(it)
                Ran(row.getString(0), row.getString(1), row.getDouble(2), row.getDouble(3))
            }
        return replies to log
    }

    private companion object {
        const val READ = "files_test_read"
        const val WRITE = "files_test_write"
    }
}
