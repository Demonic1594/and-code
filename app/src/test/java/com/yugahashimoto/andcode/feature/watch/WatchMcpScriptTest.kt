package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.runtime.local.BridgeChat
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
    private var active = setOf(ENV_CHAT)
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
        startServer(ENV_CHAT)
    }

    /**
     * Starts the server as an agent's client would: with a chat of its own (Claude Code), with none
     * (OpenCode, Codex), or told only which agent it serves (Antigravity). Whatever the test
     * process inherited is dropped first, so a Claude Code chat running the tests changes nothing.
     */
    private fun startServer(
        envChat: String?,
        agent: String? = null,
    ) {
        assumeTrue("python3 is needed", pythonStarts())
        running = true
        val checker = WatchChecker({ _, _ -> error("no network in this test") }, { null }, folder.root, { emptyList() })
        engine = WatchEngine(store, checker, { true })
        bridge =
            WatchBridge(
                workspaceDir = folder.root,
                store = store,
                engine = engine,
                sessions = ActiveSessionResolver({ active }, { LOCAL }),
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
                    environment().remove(BridgeChat.SESSION_ENV)
                    environment().remove(BridgeChat.AGENT_ENV)
                    envChat?.let { environment()[BridgeChat.SESSION_ENV] = it }
                    agent?.let { environment()[BridgeChat.AGENT_ENV] = it }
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
            // Before another server's thread starts answering the same bridge.
            if (::appSide.isInitialized) appSide.join(2_000)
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
        meta: JSONObject? = null,
    ): JSONObject {
        val params = JSONObject().put("name", tool).put("arguments", arguments)
        meta?.let { params.put("_meta", it) }
        val result = rpc("tools/call", params).getJSONObject("result")
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        return if (result.optBoolean("isError")) JSONObject().put("error", text) else JSONObject(text)
    }

    /** The watch a successful create returned. */
    private fun JSONObject.createdWatch(): JSONObject = getJSONObject("watch")

    /** Whether the app took the watch to belong to the calling chat, so it will be told when the watch ends. */
    private fun JSONObject.wakesChat(): Boolean = getBoolean("wakesChat")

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
            ).createdWatch()
        val id = created.getString("watchId")
        assertTrue("the chat came from the environment", created.wakesChat())
        assertEquals(WatchSession(ENV_CHAT, LOCAL), store.get(id)!!.session)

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
    fun `the chat comes from the call when the agent names it there, as OpenCode and Codex do`() {
        // One server for all of a Codex's or an OpenCode's chats, so it is started with no chat of its
        // own, and three chats are working, so nothing could be guessed.
        stop()
        active = setOf(OPENCODE, CODEX, CLAUDE)
        startServer(null)
        val create = JSONObject().put("kind", "file").put("path", NEVER_WRITTEN).put("wake", true)

        call("watch_create", create, JSONObject().put("ai.opencode/sessionID", OPENCODE))
        assertEquals(WatchSession(OPENCODE, LOCAL), store.all().single().session)

        val codexMeta = JSONObject().put("x-codex-turn-metadata", JSONObject().put("session_id", CODEX).toString())
        call("watch_create", create, codexMeta)
        assertEquals(WatchSession(CODEX, LOCAL), store.all().last().session)

        // Neither the chat nor the agent is taken from the arguments: were either kept, the watch would
        // have an owner (the chat works) or the note would speak of several chats of the agent.
        val nameless = call("watch_create", JSONObject(create.toString()).put("claimedSessionId", CODEX).put("fromRuntime", LOCAL))
        assertFalse(nameless.createdWatch().wakesChat())
        assertTrue(nameless.getJSONArray("notes").getString(0).contains("could not tell which chat"))
    }

    @Test
    fun `an agent's own claim in the arguments is not a chat`() {
        stop()
        active = setOf(OPENCODE, CODEX)
        startServer(null)
        val create = JSONObject().put("kind", "file").put("path", NEVER_WRITTEN).put("wake", true)
        create.put("claimedSessionId", CODEX)

        call("watch_create", create, JSONObject().put("ai.opencode/sessionID", OPENCODE))

        // The chat the call names counts, and the one written into the arguments does not.
        assertEquals(WatchSession(OPENCODE, LOCAL), store.all().single().session)
    }

    @Test
    fun `a server told only which agent it serves lets the app take that agent's one working chat`() {
        // Antigravity: one process for all its chats, with the agent in the environment AndCode registered.
        stop()
        active = setOf(SECOND)
        startServer(null, agent = LOCAL)

        val created = call("watch_create", JSONObject().put("kind", "file").put("path", NEVER_WRITTEN).put("wake", true)).createdWatch()

        assertTrue("the agent came from the environment", created.wakesChat())
        assertEquals(WatchSession(SECOND, LOCAL), store.all().single().session)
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

        /** The one runtime every chat of these tests runs on. */
        const val LOCAL = "local"

        /** The chat Claude Code's own tools process would name, for the server started with a chat. */
        const val ENV_CHAT = "ses_1"
        const val OPENCODE = "ses_opencode"
        const val CODEX = "ses_codex"
        const val CLAUDE = "ses_claude"
        const val SECOND = "ses_2"

        /** A file no test writes, so a watch on it never ends by itself. */
        const val NEVER_WRITTEN = "/workspace/never-written.txt"

        val script: File =
            listOf("src/main/assets/scripts/andcode-watch-mcp.py", "app/src/main/assets/scripts/andcode-watch-mcp.py")
                .map(::File)
                .first { it.isFile }

        fun pythonStarts(): Boolean =
            runCatching { ProcessBuilder("python3", "-c", "pass").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
    }
}
