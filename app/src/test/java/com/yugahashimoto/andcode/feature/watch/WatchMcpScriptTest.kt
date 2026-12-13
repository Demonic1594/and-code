package com.yugahashimoto.andcode.feature.watch

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.Writer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Runs the guest's watch MCP server under the host's python3 against the real app-side bridge. */
class WatchMcpScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store = MemoryWatchStore()
    private lateinit var bridge: WatchBridge
    private lateinit var engine: WatchEngine
    private lateinit var process: Process
    private lateinit var input: Writer
    private lateinit var output: BufferedReader

    @Volatile
    private var running = true
    private lateinit var appSide: Thread
    private var nextId = 1

    @Before
    fun start() {
        assumeTrue("python3 is needed", pythonStarts())
        val checker = WatchChecker({ _, _ -> error("no network in this test") }, { null }, folder.root, { emptyList() })
        engine = WatchEngine(store, checker, { true })
        bridge =
            WatchBridge(
                workspaceDir = folder.root,
                store = store,
                engine = engine,
                sessions = ActiveSessionResolver({ setOf("ses_1") }, { "local" }),
                githubConnected = { false },
                processNames = { emptySet() },
                onChanged = {},
            )
        bridge.bridgeDir.mkdirs()
        // Stands in for the app: answers requests and runs due checks.
        appSide =
            thread(isDaemon = true) {
                while (running) {
                    runCatching {
                        bridge.pollOnce()
                        engine.runDue()
                    }
                    Thread.sleep(POLL_MILLIS)
                }
            }
        process =
            ProcessBuilder("python3", "-I", "-B", script.absolutePath)
                .apply {
                    environment()["ANDCODE_WATCH_BRIDGE"] = bridge.bridgeDir.absolutePath
                    environment()["ANDCODE_ANDROID_SESSION_ID"] = "ses_1"
                }.redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        input = process.outputStream.bufferedWriter()
        output = process.inputStream.bufferedReader()
        val init = rpc("initialize", JSONObject().put("protocolVersion", "2025-06-18"))
        assertEquals("and-code-watch", init.getJSONObject("result").getJSONObject("serverInfo").getString("name"))
    }

    @After
    fun stop() {
        running = false
        if (::process.isInitialized) {
            process.destroy()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun rpc(
        method: String,
        params: JSONObject,
    ): JSONObject {
        val id = nextId++
        input.write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).toString() + "\n")
        input.flush()
        while (true) {
            val line = output.readLine() ?: error("the server exited")
            val message = JSONObject(line)
            if (message.optInt("id", -1) == id) return message
        }
    }

    private fun call(
        tool: String,
        arguments: JSONObject,
    ): JSONObject {
        val result = rpc("tools/call", JSONObject().put("name", tool).put("arguments", arguments)).getJSONObject("result")
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        return if (result.optBoolean("isError")) JSONObject().put("error", text) else JSONObject(text)
    }

    @Test
    fun `lists the watch and autopilot tools`() {
        val tools = rpc("tools/list", JSONObject()).getJSONObject("result").getJSONArray("tools")
        assertEquals(
            listOf(
                "watch_create",
                "watch_wait",
                "watch_list",
                "watch_cancel",
                "autopilot_start",
                "autopilot_report",
                "autopilot_status",
            ),
            (0 until tools.length()).map {
                tools.getJSONObject(it).getString("name")
            },
        )
    }

    @Test
    fun `create, wait without an event, then wait for the event`() {
        val created =
            call(
                "watch_create",
                JSONObject().put("kind", "file").put("path", "/workspace/build/done.txt").put("intervalSeconds", 5).put("wake", true),
            ).getJSONObject("watch")
        val id = created.getString("watchId")
        assertTrue("the chat came from the environment", created.getBoolean("wakesChat"))
        assertEquals(WatchSession("ses_1", "local"), store.get(id)!!.session)

        val quiet = call("watch_wait", JSONObject().put("watchId", id).put("seconds", 1))
        assertFalse(quiet.getBoolean("ended"))
        assertTrue(quiet.getString("hint").startsWith("Still waiting"))

        File(folder.root, "build").mkdirs()
        File(folder.root, "build/done.txt").writeText("ok")
        // Make the next check due now rather than in five seconds.
        store.update { list -> list.map { it.copy(nextCheckAtMillis = 0L) } }

        val ended = call("watch_wait", JSONObject().put("watchIds", org.json.JSONArray().put(id)).put("seconds", 20))
        assertTrue(ended.toString(), ended.getBoolean("ended"))
        assertEquals("fired", ended.getJSONArray("watches").getJSONObject(0).getString("status"))
    }

    @Test
    fun `errors come back as tool errors`() {
        assertTrue(call("watch_create", JSONObject().put("kind", "nope")).getString("error").contains("kind must be one of"))
        assertTrue(call("watch_wait", JSONObject()).getString("error").contains("watchId (or watchIds) is required"))
        val cancelled = call("watch_cancel", JSONObject().put("watchId", "missing"))
        assertTrue(cancelled.toString(), cancelled.has("error"))
    }

    private companion object {
        const val POLL_MILLIS = 50L

        val script: File =
            listOf("src/main/assets/scripts/andcode-watch-mcp.py", "app/src/main/assets/scripts/andcode-watch-mcp.py")
                .map(::File)
                .first { it.isFile }

        fun pythonStarts(): Boolean =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}
