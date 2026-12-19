package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpInitializeResult
import com.yugahashimoto.andcode.core.acp.AcpSessionUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OpenCodeSideQuestionTest {
    private companion object {
        // The chat and the forks made of it, named once: DeepSource reports a string literal that occurs three
        // times in one file.
        const val SESSION = "ses-1"
        const val FORK = "fork-1"
        const val OTHER_FORK = "fork-2"
        const val CHILD = "child-1"
        const val OTHER_CHILD = "child-2"
        const val GRANDCHILD = "child-3"
    }

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the fork is told what it is for, then asked, and runs in the agent's read-only mode`() {
        assertEquals("plan", OPENCODE_SIDE_QUESTION_MODE)

        val prompt = openCodeSideQuestionPrompt("Why does it return null?")

        assertTrue(prompt, prompt.startsWith(OPENCODE_SIDE_QUESTION_INSTRUCTIONS))
        assertTrue(prompt, prompt.endsWith("\n\nWhy does it return null?"))
    }

    @Test
    fun `the answer is the text the fork said`() {
        val answer = OpenCodeSideAnswer()

        answer.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "It "))
        answer.onUpdate(AcpSessionUpdate.AgentThoughtChunk(FORK, "Let me think about this"))
        answer.onUpdate(AcpSessionUpdate.Unknown(FORK, "something-new"))
        answer.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "depends. "))

        assertEquals("It depends.", answer.text())
    }

    @Test
    fun `a question runs on a fork of the chat, the fork's updates answer it, and the fork is deleted`() =
        runTest {
            val agent = FakeAgent()
            val side = OpenCodeSideQuestions()
            val asked = askIn(side, agent)
            runCurrent()

            // The fork, then the read-only mode, then the question; the fork comes with no MCP server.
            assertEquals(listOf("fork" to SESSION, "mode" to FORK, "prompt" to FORK), agent.calls)
            assertTrue(side.isSideSession(FORK))
            // The chat's own updates are not the question's.
            assertFalse(side.onUpdate(AcpSessionUpdate.AgentMessageChunk(SESSION, "Not for the sheet")))

            assertTrue(side.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "Because.")))
            agent.endTurn()
            runCurrent()

            assertEquals("Because.", asked.await().getOrNull())
            assertEquals(listOf(FORK), agent.discards)
            assertFalse(side.isSideSession(FORK))
        }

    @Test
    fun `what a subagent the fork starts reports is taken too, and is not the answer`() =
        runTest {
            val agent = FakeAgent()
            val side = OpenCodeSideQuestions()
            val asked = askIn(side, agent)
            runCurrent()

            // A subagent of the chat is not the question's.
            assertFalse(side.onUpdate(AcpSessionUpdate.ChildSession(sessionId = OTHER_CHILD, parentSessionId = SESSION)))
            // A subagent the fork starts: its session comes first, naming the fork as its parent, and what
            // it reports after that comes under its own id.
            assertTrue(side.onUpdate(AcpSessionUpdate.ChildSession(sessionId = CHILD, parentSessionId = FORK, status = "running")))
            assertTrue(side.isSideSession(CHILD))
            assertTrue(side.onUpdate(AcpSessionUpdate.AgentMessageChunk(CHILD, "Looking into it.")))
            // And one that subagent starts is known by its parent too.
            assertTrue(side.onUpdate(AcpSessionUpdate.ChildSession(sessionId = GRANDCHILD, parentSessionId = CHILD)))
            assertTrue(side.onUpdate(AcpSessionUpdate.AgentMessageChunk(GRANDCHILD, "Deeper still.")))
            assertTrue(side.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "On the parser.")))

            // Only what the fork itself said is the answer.
            agent.endTurn()
            runCurrent()

            assertEquals("On the parser.", asked.await().getOrNull())
            // Forgotten with the fork.
            assertFalse(side.isSideSession(CHILD))
            assertFalse(side.isSideSession(GRANDCHILD))
        }

    @Test
    fun `a question cut short still deletes its fork`() =
        runTest {
            val agent = FakeAgent()
            val side = OpenCodeSideQuestions()
            val asked = askIn(side, agent)
            runCurrent()

            asked.cancel()
            runCurrent()

            assertEquals(listOf(FORK), agent.discards)
            assertFalse(side.isSideSession(FORK))
        }

    @Test
    fun `no answer in time fails with no message, so the sheet says the agent gave none`() =
        runTest {
            val agent = FakeAgent()
            val side = OpenCodeSideQuestions(timeoutMillis = 1_000)
            val asked = askIn(side, agent)
            runCurrent()

            advanceTimeBy(1_001)
            runCurrent()

            val failure = asked.await().exceptionOrNull()
            assertTrue("$failure", failure is OpenCodeSideQuestionTimeout)
            assertNull(failure?.message)
            assertEquals(listOf(FORK), agent.discards)
        }

    @Test
    fun `a request that runs out its own time limit fails the question instead of leaving it waiting`() =
        runTest {
            val agent = FakeAgent().apply { modeTimesOut = true }
            val side = OpenCodeSideQuestions()

            val failure = askIn(side, agent).await().exceptionOrNull()

            assertTrue("$failure", failure is OpenCodeSideQuestionTimeout)
            assertEquals(listOf("fork" to SESSION, "mode" to FORK), agent.calls)
            assertEquals(listOf(FORK), agent.discards)
        }

    @Test
    fun `a question dropped while its fork is being made still deletes the fork`() =
        runTest {
            val agent = FakeAgent().apply { forkGate = CompletableDeferred() }
            val side = OpenCodeSideQuestions()
            val asked = askIn(side, agent)
            runCurrent()

            asked.cancel()
            agent.forkGate?.complete(Unit)
            runCurrent()

            assertEquals(listOf("fork" to SESSION), agent.calls)
            assertEquals(listOf(FORK), agent.discards)
            assertFalse(side.isSideSession(FORK))
        }

    @Test
    fun `the fork's updates while it is deleted stay out of the chat`() =
        runTest {
            val agent = FakeAgent()
            val side = OpenCodeSideQuestions()
            val routed = mutableListOf<Boolean>()
            // Deleting a fork may end a turn it still had, with updates of its own.
            agent.onDiscard = { routed += side.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "cut off")) }
            val asked = askIn(side, agent)
            runCurrent()

            asked.cancel()
            runCurrent()

            assertEquals(listOf(true), routed)
            assertFalse(side.isSideSession(FORK))
        }

    @Test
    fun `an agent with no read-only mode fails the question before anything is asked of it`() =
        runTest {
            val agent = FakeAgent().apply { modeRefused = true }
            val side = OpenCodeSideQuestions()

            val failure = askIn(side, agent).await().exceptionOrNull()

            assertEquals("session/set_mode: mode not found", failure?.message)
            assertEquals(listOf("fork" to SESSION, "mode" to FORK), agent.calls)
            assertEquals(listOf(FORK), agent.discards)
        }

    @Test
    fun `a fork that cannot be deleted costs nothing that was answered`() =
        runTest {
            val agent = FakeAgent().apply { discardFails = true }
            val side = OpenCodeSideQuestions()
            val asked = askIn(side, agent)
            runCurrent()

            side.onUpdate(AcpSessionUpdate.AgentMessageChunk(FORK, "Still answered."))
            agent.endTurn()
            runCurrent()

            assertEquals("Still answered.", asked.await().getOrNull())
            assertEquals(listOf(FORK), agent.discards)
        }

    @Test
    fun `a permission request from a fork is answered with its own no`() {
        val side = OpenCodeSideQuestions()
        val options =
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("optionId", "allow")
                        put("name", "Allow")
                        put("kind", "allow_once")
                    },
                    buildJsonObject {
                        put("optionId", "deny")
                        put("name", "Deny")
                        put("kind", "reject_once")
                    },
                ),
            )

        assertEquals("deny", side.rejectionOptionId(buildJsonObject { put("options", options) }))
        // No way to say no in the agent's words: the request is cancelled.
        assertNull(side.rejectionOptionId(buildJsonObject { put("options", JsonArray(listOf(options[0]))) }))
        assertNull(side.rejectionOptionId(null))
    }

    @Test
    fun `the agent says whether it can fork, which is what a side question needs`() {
        val json = Json { ignoreUnknownKeys = true }

        assertTrue(json.decodeFromString<AcpInitializeResult>(sessionCaps(""""fork":{},"delete":{}""")).supportsSessionFork == true)
        assertTrue(json.decodeFromString<AcpInitializeResult>(sessionCaps(""""fork":true""")).supportsSessionFork == true)
        assertTrue(json.decodeFromString<AcpInitializeResult>(sessionCaps(""""delete":{}""")).supportsSessionFork == false)
        assertNull(json.decodeFromString<AcpInitializeResult>("""{"protocolVersion":1}""").supportsSessionFork)
    }

    @Test
    fun `the forks left behind are written down until the next start deleted them`() {
        val file = folder.newFile("side-forks.json")

        SideForkStore(file).add(FORK)
        SideForkStore(file).add(OTHER_FORK)

        assertEquals(setOf(FORK, OTHER_FORK), SideForkStore(file).all())
        assertEquals(emptySet<String>(), SideForkStore(File(folder.root, "never-written.json")).all())

        SideForkStore(file).remove(FORK)

        assertEquals(setOf(OTHER_FORK), SideForkStore(file).all())
        SideForkStore(file).remove(OTHER_FORK)
        assertEquals(emptySet<String>(), SideForkStore(file).all())
    }

    private fun sessionCaps(forkAndOthers: String): String = """{"agentCapabilities":{"sessionCapabilities":{$forkAndOthers}}}"""

    /**
     * An agent that forks `ses-1` as `fork-1`, records each step, and holds the question's turn
     * until [endTurn], as one whose answer is still streaming would.
     */
    private class FakeAgent {
        val calls = mutableListOf<Pair<String, String>>()
        val discards = mutableListOf<String>()

        /** When set, the fork is answered only once it completes. */
        var forkGate: CompletableDeferred<Unit>? = null

        /** When true, switching the mode runs out its own request time limit, as an unanswered request does. */
        var modeTimesOut = false

        /** When true, the agent has no read-only mode to switch to. */
        var modeRefused = false

        /** When true, the fork cannot be deleted. */
        var discardFails = false

        /** Runs as the fork is deleted, as the agent's own updates would arrive then. */
        var onDiscard: () -> Unit = {}

        private val turn = CompletableDeferred<Unit>()

        suspend fun fork(): String {
            forkGate?.await()
            calls += "fork" to SESSION
            return FORK
        }

        suspend fun planOnly(sessionId: String) {
            calls += "mode" to sessionId
            if (modeTimesOut) withTimeout(1) { awaitCancellation() }
            if (modeRefused) error("session/set_mode: mode not found")
        }

        suspend fun prompt(sessionId: String) {
            calls += "prompt" to sessionId
            turn.await()
        }

        fun endTurn() {
            turn.complete(Unit)
        }

        suspend fun discard(sessionId: String) {
            discards += sessionId
            onDiscard()
            if (discardFails) error("session/delete failed")
        }
    }

    /** Asks in the background; the result holds the answer or the failure, so a failure does not fail the test scope. */
    private fun TestScope.askIn(
        side: OpenCodeSideQuestions,
        agent: FakeAgent,
    ) = async { runCatching { side.ask(agent::fork, agent::planOnly, agent::prompt, agent::discard) } }
}
