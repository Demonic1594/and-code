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
 * The guest's `and-code-sessions` MCP server (`andcode-sessions-mcp.py`), run under the host's
 * python3. Over stdio it checks its own arguments; a call goes on through a file bridge at a path
 * fixed for the runtime, so for that the script is loaded as a module with its folders pointed at a
 * temporary one and a stand-in for the app answering in the same process. Skipped where python3 is
 * missing.
 */
class SessionsMcpScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        // Only whether python3 starts: a broken script must fail the tests, not skip them.
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
    }

    @Test
    fun `it offers the six tools, and marks only those that change nothing as read-only`() {
        val replies = serve(INITIALIZE, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")

        val server = replies[0].getJSONObject("result").getJSONObject("serverInfo")
        assertEquals(LocalRuntimeInstaller.SESSIONS_MCP_NAME, server.getString("name"))
        val tools = replies[1].getJSONObject("result").getJSONArray("tools")
        assertEquals(AgentChatTools.ALL, (0 until tools.length()).map { tools.getJSONObject(it).getString("name") })
        // Codex asks before any MCP call that is not marked read-only; reading, and a question asked beside
        // a chat, start nothing in one.
        listOf(AgentChatTools.LIST, AgentChatTools.READ, AgentChatTools.WAIT, AgentChatTools.ASK).forEach { name ->
            assertTrue(name, tool(tools, name).getJSONObject("annotations").getBoolean("readOnlyHint"))
        }
        listOf(AgentChatTools.SEND, AgentChatTools.CREATE).forEach { name ->
            assertFalse(name, tool(tools, name).getJSONObject("annotations").getBoolean("readOnlyHint"))
        }
        val required = tool(tools, AgentChatTools.SEND).getJSONObject("inputSchema").getJSONArray("required")
        assertEquals(listOf("runtimeId", "sessionId", "message"), (0 until required.length()).map(required::getString))
        // What a send does with a busy chat is named on the tool, so an agent can choose before it calls.
        val whenBusy = tool(tools, AgentChatTools.SEND).getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("whenBusy")
        assertEquals(
            listOf("hold", "steer", "refuse"),
            (0 until whenBusy.getJSONArray("enum").length()).map(whenBusy.getJSONArray("enum")::getString),
        )
    }

    @Test
    fun `what to do with a busy chat is checked here and passed on as the agent said it`() {
        val steer =
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"session_send",""" +
                """"arguments":{"runtimeId":"local-android","sessionId":"ses_1","message":"hi","whenBusy":" Steer "}}}"""
        val requests = JSONArray(drive(false, listOf(INITIALIZE, SEND_WITH_CODEX_CHAT, steer)).requests.readText())

        // Said by nobody, it is the default; said, it goes on in its lowercase form.
        assertEquals(
            listOf("hold", "steer"),
            (0 until requests.length()).map { requests.getJSONObject(it).getJSONObject("args").getString("whenBusy") },
        )
    }

    @Test
    fun `a call with bad arguments is refused before anything reaches the app`() {
        val calls =
            mapOf(
                AgentChatTools.SEND to
                    listOf(
                        """{"runtimeId":"a","sessionId":"b","message":"   "}""",
                        """{"runtimeId":"a","sessionId":"b","message":"hi","timeoutSeconds":999}""",
                        """{"runtimeId":"a","sessionId":"b","message":"hi","waitForReply":"yes"}""",
                        """{"runtimeId":"a","sessionId":"b","message":"hi","whenBusy":"interrupt"}""",
                        """{"sessionId":"b","message":"hi"}""",
                    ),
                AgentChatTools.READ to listOf("""{"runtimeId":"a"}""", """{"sessionId":"b"}"""),
                AgentChatTools.WAIT to listOf("""{}"""),
                AgentChatTools.CREATE to listOf("""{"message":"go"}""", """{"runtimeId":"a","title":"${"t".repeat(81)}"}"""),
                AgentChatTools.ASK to
                    listOf(
                        """{"runtimeId":"a","sessionId":"b","question":"   "}""",
                        """{"sessionId":"b","question":"why?"}""",
                    ),
            )

        calls.forEach { (name, arguments) ->
            arguments.forEach { args ->
                val reply = call(name, args)
                assertTrue("$name $args", reply.optBoolean("isError"))
                assertTrue(args, text(reply).startsWith("ValueError:"))
            }
        }
    }

    @Test
    fun `notifications get no reply, an unknown tool an error and an unknown method a JSON-RPC error`() {
        val replies =
            serve(
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"session_delete","arguments":{}}}""",
                """{"jsonrpc":"2.0","id":4,"method":"resources/list"}""",
            )

        assertEquals(2, replies.size)
        assertTrue(replies[0].getJSONObject("result").optBoolean("isError"))
        assertEquals(-32601, replies[1].getJSONObject("error").getInt("code"))
    }

    @Test
    fun `a call goes through the bridge naming the chat its agent named, and the reply comes back`() {
        val calls = listOf(INITIALIZE, LIST_WITH_OPENCODE_CHAT, SEND_WITH_CODEX_CHAT, WAIT_WITH_TICKET)
        val requests = JSONArray(drive(false, calls).requests.readText())

        assertEquals(3, requests.length())
        val list = requests.getJSONObject(0)
        assertEquals("list", list.getString("op"))
        assertEquals("ses_abc", list.getString("chat"))
        assertEquals(5, list.getJSONObject("args").getInt("limit"))
        assertTrue(list.getLong("createdAtMs") > 0L)
        val send = requests.getJSONObject(1)
        assertEquals("send", send.getString("op"))
        assertEquals("th_9", send.getString("chat"))
        // One word per server process, the same on all its calls.
        assertEquals(list.getString("caller"), send.getString("caller"))
        assertTrue(send.getString("caller").isNotEmpty())
        assertEquals("local-android", send.getJSONObject("args").getString("runtimeId"))
        assertFalse(send.getJSONObject("args").getBoolean("waitForReply"))
        // The ticket a send returned is what lets its sender fetch the reply.
        val wait = requests.getJSONObject(2)
        assertEquals("wait", wait.getString("op"))
        assertEquals("tk_1", wait.getJSONObject("args").getString("ticket"))
        assertEquals(list.getString("caller"), wait.getString("caller"))
    }

    @Test
    fun `a question goes through the bridge with its chat and the wait the agent asked for`() {
        val ask =
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"session_ask",""" +
                """"arguments":{"runtimeId":"local-android","sessionId":"ses_1","question":"Why ?"},""" +
                """"_meta":{"ai.opencode/sessionID":"ses_abc"}}}"""
        val requests = JSONArray(drive(false, listOf(INITIALIZE, ask)).requests.readText())

        val request = requests.getJSONObject(0)
        assertEquals("ask", request.getString("op"))
        assertEquals("ses_abc", request.getString("chat"))
        assertEquals("Why ?", request.getJSONObject("args").getString("question"))
        assertEquals(DEFAULT_TIMEOUT, request.getJSONObject("args").getInt("timeoutSeconds"))
    }

    @Test
    fun `a call from Claude Code's server names the chat its own process was started for`() {
        val requests =
            JSONArray(
                drive(
                    false,
                    listOf(INITIALIZE, LIST_WITH_OPENCODE_CHAT),
                    env = mapOf("ANDCODE_ANDROID_SESSION_ID" to "claude-sess-7"),
                ).requests.readText(),
            )

        assertEquals("claude-sess-7", requests.getJSONObject(0).getString("chat"))
    }

    @Test
    fun `the stand-in app's data comes back as the call's text and its refusal as the call's error`() {
        val output = drive(false, listOf(INITIALIZE, LIST_WITH_OPENCODE_CHAT, SEND_WITH_CODEX_CHAT)).output
        val replies = output.lines().filter(String::isNotBlank).map(::JSONObject)

        val list = replies[1].getJSONObject("result")
        assertFalse(list.toString(), list.optBoolean("isError"))
        assertEquals(0, JSONObject(text(list)).getInt("total"))
        val send = replies[2].getJSONObject("result")
        assertTrue(send.toString(), send.optBoolean("isError"))
        assertEquals("BridgeError: busy", text(send))
    }

    @Test
    fun `a call nobody answers is given up on with the wait spelled out`() {
        val output = drive(true, listOf(INITIALIZE, LIST_WITH_OPENCODE_CHAT)).output
        val reply = output.lines().filter(String::isNotBlank).map(::JSONObject)[1].getJSONObject("result")

        assertTrue(reply.toString(), reply.optBoolean("isError"))
        assertEquals("BridgeError: no reply from the AndCode app within 1 s", text(reply))
    }

    private fun text(result: JSONObject): String = result.getJSONArray("content").getJSONObject(0).getString("text")

    private fun tool(
        tools: JSONArray,
        name: String,
    ): JSONObject = tools.getJSONObject(AgentChatTools.ALL.indexOf(name))

    /** A stdio conversation: exactly [requests], each reply one line. */
    private fun serve(vararg requests: String): List<JSONObject> =
        drive(silent = true, requests = requests.toList()).output.lines().filter(String::isNotBlank).map(::JSONObject)

    private fun call(
        name: String,
        arguments: String,
    ): JSONObject =
        serve(INITIALIZE, """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"$name","arguments":$arguments}}""")[1]
            .getJSONObject("result")

    /** One run of the script: what it printed, and where the stand-in app logged the requests it took. */
    private class Run(
        val output: String,
        val requests: File,
    )

    /**
     * Runs the script on [requests] through the driver, in fresh temporary folders each time. With
     * [silent] nothing answers the bridge, so the calls end at the script's own (shortened) wait:
     * the stdio-only tests use that too, since their calls never get as far as the bridge.
     */
    private fun drive(
        silent: Boolean,
        requests: List<String>,
        env: Map<String, String> = emptyMap(),
    ): Run {
        val driver = folder.newFile().apply { writeText(DRIVER) }
        val input = folder.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val bridge = folder.newFolder()
        val log = folder.newFile()
        val builder =
            ProcessBuilder(
                "python3",
                // -I: the isolated mode the runtime starts the built-in servers in.
                "-I",
                // -B: running the script must not leave a __pycache__ beside it in the assets.
                "-B",
                driver.absolutePath,
                script.absolutePath,
                bridge.absolutePath,
                log.absolutePath,
                if (silent) "silent" else "answering",
            ).redirectInput(input).redirectErrorStream(true)
        builder.environment().putAll(env)
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return Run(output, log)
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        const val INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""
        const val LIST_WITH_OPENCODE_CHAT =
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"sessions_list",""" +
                """"arguments":{"limit":5},"_meta":{"ai.opencode/sessionID":"ses_abc"}}}"""
        const val SEND_WITH_CODEX_CHAT =
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"session_send",""" +
                """"arguments":{"runtimeId":"local-android","sessionId":"ses_1","message":"hi"},""" +
                """"_meta":{"x-codex-turn-metadata":"{\"session_id\":\"th_9\"}"}}}"""
        const val DEFAULT_TIMEOUT = 60
        const val WAIT_WITH_TICKET =
            """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"session_wait",""" +
                """"arguments":{"runtimeId":"local-android","sessionId":"ses_1","replyTicket":"tk_1"}}}"""

        /**
         * Loads the script as a module, points its bridge at the temporary folder and shortens its
         * wait, then runs its stdio loop while a thread stands in for the app: it takes each request
         * off the bridge, logs it and answers (a refusal for a send, empty data for anything else).
         */
        val DRIVER =
            """
            import importlib.util, json, pathlib, sys, threading, time

            script = sys.argv[1]
            root, log, mode = pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3]), sys.argv[4]
            spec = importlib.util.spec_from_file_location("sessions_mcp", script)
            m = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(m)
            m.BRIDGE_ROOT = root
            m.PENDING_DIR = root / "pending"
            m.RESPONSES_DIR = root / "responses"
            m.RESPONSE_TIMEOUT_S = 1 if mode == "silent" else 20

            def app():
                seen = []
                deadline = time.monotonic() + 30
                while time.monotonic() < deadline:
                    files = sorted(m.PENDING_DIR.glob("*.json")) if m.PENDING_DIR.is_dir() else []
                    for file in files:
                        try:
                            request = json.loads(file.read_text(encoding="utf-8"))
                            file.unlink()
                        except OSError:
                            continue
                        seen.append(request)
                        # Before the reply: the script exits once it has read that, daemon thread or not.
                        log.write_text(json.dumps(seen), encoding="utf-8")
                        data = {"sessions": [], "total": 0}
                        reply = {"ok": True, "data": data} if request["op"] == "list" else {"ok": False, "error": "busy"}
                        m._write_atomic(m.RESPONSES_DIR / file.name, dict(reply, at=1))
                    time.sleep(0.02)

            if mode != "silent":
                threading.Thread(target=app, daemon=True).start()
            m.main()
            """.trimIndent()

        val script: File =
            listOf("src/main/assets/scripts/andcode-sessions-mcp.py", "app/src/main/assets/scripts/andcode-sessions-mcp.py")
                .map(::File)
                .first { it.isFile }
    }
}
