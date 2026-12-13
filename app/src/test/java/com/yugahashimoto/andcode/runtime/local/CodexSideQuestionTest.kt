package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodexSideQuestionTest {
    @Test
    fun `the fork is in memory only, read-only, never asks, and leaves the history out of the reply`() {
        val params = codexSideForkParams("thread-1")

        assertEquals(JsonPrimitive("thread-1"), params["threadId"])
        assertEquals(JsonPrimitive(true), params["ephemeral"])
        assertEquals(JsonPrimitive("read-only"), params["sandbox"])
        assertEquals(JsonPrimitive("never"), params["approvalPolicy"])
        assertEquals(JsonPrimitive(CODEX_SIDE_QUESTION_INSTRUCTIONS), params["developerInstructions"])
        assertEquals(JsonPrimitive(true), params["excludeTurns"])
        // MCP tools run outside the sandbox: the fork gets only the files server's read-only tools.
        val tools = params["config"]!!.jsonObject["mcp_servers.and-code-files.enabled_tools"]!!.jsonArray
        assertEquals(CodexMcp.SIDE_QUESTION_FILES_TOOLS, tools.map { it.jsonPrimitive.content })
        assertFalse(tools.contains(JsonPrimitive("files_lint")))
        // Its events never reach the chat, so a message to the user from it would be lost.
        assertEquals(JsonPrimitive(false), params["config"]!!.jsonObject["mcp_servers.and-code-chat.enabled"])
        // Language servers can run project code, which the fork must not do.
        assertEquals(JsonPrimitive("0"), params["config"]!!.jsonObject["mcp_servers.and-code-files.env.ANDCODE_LSP"])
        // The run server starts, stops and runs commands, none of which a side question should do.
        assertEquals(JsonPrimitive(false), params["config"]!!.jsonObject["mcp_servers.and-code-run.enabled"])
        // Nor one to another chat: the fork must not message anything on the chat's behalf.
        assertEquals(JsonPrimitive(false), params["config"]!!.jsonObject["mcp_servers.and-code-sessions.enabled"])
        assertEquals(JsonPrimitive(false), params["config"]!!.jsonObject["mcp_servers.and-code-watch.enabled"])
    }

    @Test
    fun `the answer is the last agent message once the turn completes`() =
        runTest {
            val answer = CodexSideAnswer()
            answer.onNotification("item/agentMessage/delta", body("""{"turnId":"t","itemId":"i","delta":"Half"}"""))
            answer.onNotification("item/completed", body("""{"turnId":"t","item":{"type":"agentMessage","id":"i","text":"First"}}"""))
            answer.onNotification("item/completed", body("""{"turnId":"t","item":{"type":"reasoning","id":"r","text":"thinking"}}"""))
            answer.onNotification(
                "item/completed",
                body("""{"turnId":"t","item":{"type":"agentMessage","id":"j","text":" It returns null. "}}"""),
            )
            assertFalse(answer.isSettled)

            answer.onNotification("turn/completed", body("""{"turn":{"id":"t","status":"completed"}}"""))

            assertTrue(answer.isSettled)
            assertEquals("It returns null.", answer.await())
        }

    @Test
    fun `with no completed message the streamed text is the answer`() =
        runTest {
            val answer = CodexSideAnswer()
            answer.onNotification("item/agentMessage/delta", body("""{"turnId":"t","itemId":"i","delta":"It "}"""))
            answer.onNotification("item/agentMessage/delta", body("""{"turnId":"t","itemId":"i","delta":"depends."}"""))
            answer.onNotification("turn/completed", body("""{"turn":{"id":"t","status":"interrupted"}}"""))

            assertEquals("It depends.", answer.await())
        }

    @Test
    fun `a failed turn fails the question with its error`() =
        runTest {
            val answer = CodexSideAnswer()
            answer.onNotification(
                "turn/completed",
                body("""{"turn":{"id":"t","status":"failed","error":{"message":"usage limit reached"}}}"""),
            )

            assertEquals("usage limit reached", failureOf(answer))
        }

    @Test
    fun `a retrying error waits, a final one fails`() =
        runTest {
            val answer = CodexSideAnswer()
            answer.onNotification("error", body("""{"turnId":"t","willRetry":true,"error":{"message":"Reconnecting... 2/5"}}"""))
            assertFalse(answer.isSettled)

            answer.onNotification("error", body("""{"turnId":"t","willRetry":false,"error":{"message":"stream disconnected"}}"""))

            assertEquals("stream disconnected", failureOf(answer))
        }

    @Test
    fun `a settled answer is not failed afterwards`() =
        runTest {
            val answer = CodexSideAnswer()
            answer.onNotification("item/completed", body("""{"turnId":"t","item":{"type":"agentMessage","id":"i","text":"Yes."}}"""))
            answer.onNotification("turn/completed", body("""{"turn":{"id":"t","status":"completed"}}"""))

            answer.fail("Codex was stopped")

            assertEquals("Yes.", answer.await())
        }

    @Test
    fun `a question runs on a fork of the chat, the fork's notifications answer it, and the fork is closed`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            val asked = askIn(side, server)
            runCurrent()

            assertEquals(listOf("thread/fork", "turn/start"), server.calls.map { it.first })
            assertEquals(JsonPrimitive("thread-1"), server.calls[0].second["threadId"])
            assertEquals(JsonPrimitive("fork-1"), server.calls[1].second["threadId"])
            assertTrue(side.isSideThread("fork-1"))
            // The chat's own notifications are not the question's.
            assertFalse(side.onNotification("thread-1", "turn/completed", body("""{"turn":{"id":"t0","status":"completed"}}""")))

            assertTrue(
                side.onNotification(
                    "fork-1",
                    "item/completed",
                    body("""{"turnId":"turn-9","item":{"type":"agentMessage","id":"i","text":"Because."}}"""),
                ),
            )
            assertTrue(side.onNotification("fork-1", "turn/completed", body("""{"turn":{"id":"turn-9","status":"completed"}}""")))
            runCurrent()

            assertEquals("Because.", asked.await().getOrNull())
            // Settled, so there is no turn to interrupt: the fork is only unsubscribed.
            assertEquals(listOf("thread/unsubscribe" to "fork-1"), server.closes)
            assertFalse(side.isSideThread("fork-1"))
        }

    @Test
    fun `a question cut short interrupts the fork's turn, then closes the fork`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            val asked = askIn(side, server)
            runCurrent()

            asked.cancel()
            runCurrent()

            assertEquals(listOf("turn/interrupt" to "fork-1", "thread/unsubscribe" to "fork-1"), server.closes)
            assertEquals(JsonPrimitive("turn-9"), server.closeParams.first()["turnId"])
            assertFalse(side.isSideThread("fork-1"))
        }

    @Test
    fun `a stopped app-server fails the question with its reason`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            val asked = askIn(side, server)
            runCurrent()

            side.failAll("Codex was stopped before finishing the turn")
            runCurrent()

            assertEquals("Codex was stopped before finishing the turn", asked.await().exceptionOrNull()?.message)
        }

    @Test
    fun `no answer in time fails with no message, so the sheet says the agent gave none`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions(timeoutMillis = 1_000)
            val asked = askIn(side, server)
            runCurrent()

            advanceTimeBy(1_001)
            runCurrent()

            val failure = asked.await().exceptionOrNull()
            assertTrue(failure is CodexSideQuestionTimeout)
            assertNull(failure?.message)
            assertEquals(listOf("turn/interrupt" to "fork-1", "thread/unsubscribe" to "fork-1"), server.closes)
        }

    @Test
    fun `the fork's own notifications while it closes stay out of the chat`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            val routed = mutableListOf<Boolean>()
            // The interrupt ends the fork's turn with a notification of its own.
            server.onClose = { method ->
                if (method == "turn/interrupt") {
                    routed += side.onNotification("fork-1", "turn/completed", body("""{"turn":{"id":"turn-9","status":"interrupted"}}"""))
                }
            }
            val asked = askIn(side, server)
            runCurrent()

            asked.cancel()
            runCurrent()

            assertEquals(listOf(true), routed)
            assertFalse(side.isSideThread("fork-1"))
        }

    @Test
    fun `a request that times out fails the question instead of leaving it waiting`() =
        runTest {
            val server = FakeServer().apply { turnStartTimesOut = true }
            val side = CodexSideQuestions()

            val failure = askIn(side, server).await().exceptionOrNull()

            assertTrue(failure is CodexSideQuestionTimeout)
            assertEquals(listOf("thread/unsubscribe" to "fork-1"), server.closes)
        }

    @Test
    fun `a question dropped while the fork is being made still closes the fork`() =
        runTest {
            val server = FakeServer().apply { forkGate = CompletableDeferred() }
            val side = CodexSideQuestions()
            val asked = askIn(side, server)
            runCurrent()

            asked.cancel()
            server.forkGate?.complete(Unit)
            runCurrent()

            assertEquals(listOf("thread/fork"), server.calls.map { it.first })
            assertEquals(listOf("thread/unsubscribe" to "fork-1"), server.closes)
            assertFalse(side.isSideThread("fork-1"))
        }

    @Test
    fun `the fork's turn goes out with what the chat's last turn was sent with`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            side.rememberTurn("thread-1", "gpt-5.5", "high", "priority")
            askIn(side, server)
            runCurrent()

            val turn = server.calls.single { it.first == "turn/start" }.second
            assertEquals(JsonPrimitive("gpt-5.5"), turn["model"])
            assertEquals(JsonPrimitive("high"), turn["effort"])
            assertEquals(JsonPrimitive("priority"), turn["serviceTier"])
        }

    @Test
    fun `a deleted chat's turn settings are forgotten`() =
        runTest {
            val server = FakeServer()
            val side = CodexSideQuestions()
            side.rememberTurn("thread-1", "gpt-5.5", "high", "priority")
            side.forget("thread-1")
            askIn(side, server)
            runCurrent()

            val turn = server.calls.single { it.first == "turn/start" }.second
            assertFalse(turn.containsKey("model"))
            assertFalse(turn.containsKey("effort"))
            assertFalse(turn.containsKey("serviceTier"))
        }

    /** An app-server that forks `thread-1` as `fork-1` and starts turn `turn-9` on it, recording every request. */
    private class FakeServer {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val closes = mutableListOf<Pair<String, String?>>()
        val closeParams = mutableListOf<JsonObject>()

        /** When set, the fork is answered only once it completes. */
        var forkGate: CompletableDeferred<Unit>? = null

        /** When true, `turn/start` runs out its own request time limit, as an unanswered request does. */
        var turnStartTimesOut = false

        /** Runs as each closing request arrives, as the app-server's own notifications would. */
        var onClose: (String) -> Unit = {}

        suspend fun call(
            method: String,
            params: JsonObject,
        ): JsonObject {
            calls += method to params
            return when (method) {
                "thread/fork" -> {
                    forkGate?.await()
                    parse("""{"thread":{"id":"fork-1"}}""")
                }
                "turn/start" -> {
                    if (turnStartTimesOut) withTimeout(1) { awaitCancellation() }
                    parse("""{"turn":{"id":"turn-9"}}""")
                }
                else -> error("unexpected $method")
            }
        }

        suspend fun close(
            method: String,
            params: JsonObject,
        ) {
            closes += method to (params["threadId"] as? JsonPrimitive)?.content
            closeParams += params
            onClose(method)
        }

        private fun parse(json: String): JsonObject = defaultCodexJson.parseToJsonElement(json).jsonObject
    }

    /** Asks in the background; the result holds the answer or the failure, so a failure does not fail the test scope. */
    private fun TestScope.askIn(
        side: CodexSideQuestions,
        server: FakeServer,
    ) = async { runCatching { side.ask("thread-1", "why?", server::call, server::close) } }

    private suspend fun failureOf(answer: CodexSideAnswer): String? {
        try {
            answer.await()
        } catch (expected: IllegalStateException) {
            return expected.message
        }
        fail("expected the side question to fail")
        return null
    }

    private fun body(json: String): JsonObject = defaultCodexJson.parseToJsonElement(json).jsonObject
}
