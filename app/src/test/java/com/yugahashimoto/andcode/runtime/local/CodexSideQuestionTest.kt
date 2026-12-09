package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

    /** An app-server that forks `thread-1` as `fork-1` and starts turn `turn-9` on it, recording every request. */
    private class FakeServer {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val closes = mutableListOf<Pair<String, String?>>()
        val closeParams = mutableListOf<JsonObject>()

        suspend fun call(
            method: String,
            params: JsonObject,
        ): JsonObject {
            calls += method to params
            return when (method) {
                "thread/fork" -> parse("""{"thread":{"id":"fork-1"}}""")
                "turn/start" -> parse("""{"turn":{"id":"turn-9"}}""")
                else -> error("unexpected $method")
            }
        }

        suspend fun close(
            method: String,
            params: JsonObject,
        ) {
            closes += method to (params["threadId"] as? JsonPrimitive)?.content
            closeParams += params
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
