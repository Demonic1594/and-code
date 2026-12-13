package com.yugahashimoto.andcode.feature.agentchat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The file bridge alone, with a stand-in for the service: what the guest's server gets for what it writes. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatBridgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val now = 1_000_000L

    // The handler is last so a test can pass it as a trailing lambda.
    private fun TestScope.bridge(
        clock: () -> Long = { now },
        handler: suspend (JSONObject) -> JSONObject,
    ) = AgentChatBridge(folder.root, handler, this, clock = clock)

    @Test
    fun `a request is answered with what the handler returns, and taken away first`() =
        runTest {
            val bridge = bridge { request -> JSONObject().put("echo", request.getString("op")) }
            write(bridge, "r1", """{"op":"list","args":{},"createdAtMs":$now}""")

            bridge.pollOnce()
            advanceUntilIdle()

            val response = response(bridge, "r1")
            assertTrue(response.getBoolean("ok"))
            assertEquals("list", response.getJSONObject("data").getString("echo"))
            assertEquals(now, response.getLong("at"))
            assertFalse(File(bridge.bridgeDir, "pending/r1.json").exists())
            assertFalse(File(bridge.bridgeDir, "responses/r1.json.tmp").exists())
        }

    @Test
    fun `a refusal is the reply's error`() =
        runTest {
            val bridge = bridge { throw AgentChatRefused("busy: the chat is running a turn") }
            write(bridge, "r1", """{"op":"send","args":{},"createdAtMs":$now}""")

            bridge.pollOnce()
            advanceUntilIdle()

            val response = response(bridge, "r1")
            assertFalse(response.getBoolean("ok"))
            assertEquals("busy: the chat is running a turn", response.getString("error"))
        }

    @Test
    fun `a request the guest has given up on never runs`() =
        runTest {
            var handled = 0
            val bridge =
                bridge {
                    handled++
                    JSONObject()
                }
            write(bridge, "r1", """{"op":"send","args":{},"createdAtMs":${now - AgentChatBridge.REQUEST_EXPIRES_AFTER_MILLIS - 1}}""")

            bridge.pollOnce()
            advanceUntilIdle()

            assertEquals(0, handled)
            assertTrue(response(bridge, "r1").getString("error").contains("expired"))
        }

    @Test
    fun `a request with no timestamp is not mistaken for an ancient one`() =
        runTest {
            var handled = 0
            val bridge =
                bridge {
                    handled++
                    JSONObject()
                }
            write(bridge, "r1", """{"op":"list","args":{}}""")

            bridge.pollOnce()
            advanceUntilIdle()

            assertEquals(1, handled)
            assertTrue(response(bridge, "r1").getBoolean("ok"))
        }

    @Test
    fun `a request that is not JSON is refused rather than run`() =
        runTest {
            var handled = 0
            val bridge =
                bridge {
                    handled++
                    JSONObject()
                }
            write(bridge, "r1", "not json at all")
            write(bridge, "r2", "")

            bridge.pollOnce()
            advanceUntilIdle()

            assertEquals(0, handled)
            assertEquals("Malformed request", response(bridge, "r1").getString("error"))
            assertEquals("Malformed request", response(bridge, "r2").getString("error"))
        }

    @Test
    fun `a request is taken once, however often it is polled before it is answered`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var handled = 0
            val bridge =
                bridge {
                    gate.await()
                    handled++
                    JSONObject()
                }
            write(bridge, "r1", """{"op":"list","args":{},"createdAtMs":$now}""")

            bridge.pollOnce()
            bridge.pollOnce()
            assertFalse(File(bridge.bridgeDir, "pending/r1.json").exists())
            assertEquals(0, handled)

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(1, handled)
            assertTrue(response(bridge, "r1").getBoolean("ok"))
        }

    @Test
    fun `nothing is read while the guest has never written`() =
        runTest {
            var handled = 0
            val bridge =
                bridge {
                    handled++
                    JSONObject()
                }

            bridge.pollOnce()

            assertEquals(0, handled)
            assertFalse(bridge.bridgeDir.exists())
        }

    @Test
    fun `old replies and a crash's leftovers are pruned, fresh replies stay`() =
        runTest {
            val bridge = bridge { JSONObject() }
            val responses = File(bridge.bridgeDir, "responses").apply { mkdirs() }
            val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
            val old = File(responses, "old.json").apply { writeText("{}") }
            val leftover = File(pending, "crash.tmp").apply { writeText("") }
            val fresh = File(responses, "fresh.json").apply { writeText("{}") }
            assertTrue(old.setLastModified(now - AgentChatBridge.STALE_AFTER_MILLIS - 1))
            assertTrue(leftover.setLastModified(now - AgentChatBridge.STALE_AFTER_MILLIS - 1))

            bridge.pollOnce()

            assertFalse(old.exists())
            assertFalse(leftover.exists())
            assertTrue(fresh.exists())
        }

    @Test
    fun `the bridge sits where the guest script writes and answers within its wait`() {
        assertEquals(".and-code/sessions-bridge", AgentChatBridge.BRIDGE_RELATIVE_PATH)
        val script =
            listOf(File("src/main/assets/scripts/andcode-sessions-mcp.py"), File("app/src/main/assets/scripts/andcode-sessions-mcp.py"))
                .first { it.isFile }
        val text = script.readText()
        assertTrue(text, text.contains("BRIDGE_ROOT = Path(\"/workspace/${AgentChatBridge.BRIDGE_RELATIVE_PATH}\")"))
        // The script gives up at 75 s: a request is dropped just past that, and answered well within it.
        assertTrue(text, text.contains("RESPONSE_TIMEOUT_S = 75"))
        assertEquals(80_000L, AgentChatBridge.REQUEST_EXPIRES_AFTER_MILLIS)
        assertTrue(AgentChatLimits.CALL_BUDGET_MILLIS < 75_000L)
    }

    private fun write(
        bridge: AgentChatBridge,
        requestId: String,
        body: String,
    ) {
        val file = File(bridge.bridgeDir, "pending/$requestId.json")
        file.parentFile?.mkdirs()
        file.writeText(body)
    }

    private fun response(
        bridge: AgentChatBridge,
        requestId: String,
    ): JSONObject = JSONObject(File(bridge.bridgeDir, "responses/$requestId.json").readText())
}
