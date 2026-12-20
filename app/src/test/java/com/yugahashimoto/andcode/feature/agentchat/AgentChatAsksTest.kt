package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import com.yugahashimoto.andcode.runtime.local.CodexSideQuestionTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `session_ask`: an agent asks another chat's agent a question beside the chat, on a copy of it, and
 * gets the answer as the call's result. The chat itself is not touched, so it need not be free. See
 * `AgentChatServiceFixture`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatAsksTest {
    @Test
    fun `a question is approved like a read and answered from a copy, while the chat itself is untouched`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            // Busy or not makes no difference: nothing is sent into the chat.
            f.activity.running += "c1"

            val call = async { f.service.handle(f.ask()) }
            runCurrent()

            val card = f.raised
            assertEquals("Ask chat “Write docs” (Claude Code)", card.permission)
            assertTrue(card.patterns.toString(), card.patterns.contains(QUESTION))
            assertTrue(card.canAlwaysAllow)
            assertTrue(f.claude.asides.isEmpty())
            f.service.respond(card.id, PermissionResponse.ONCE)

            val data = call.await()
            assertEquals(ANSWERED, data.getString(STATUS))
            assertEquals("The parser is in Parser.kt", data.getJSONObject("reply").getString("text"))
            assertEquals(listOf("c1" to QUESTION), f.claude.asides)
            // Nothing went into the chat, and nothing of it changed.
            assertTrue(f.claude.prompts.isEmpty())
            assertTrue(f.activity.runningOn.isEmpty())
        }

    @Test
    fun `an answer still coming is brought by the ticket, as often as it is asked for`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ)
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            f.claude.asideGate = CompletableDeferred()

            val data = f.service.handle(f.ask())

            assertEquals(RUNNING, data.getString(STATUS))
            val ticket = data.getString(REPLYTICKET)
            val stillComing = f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put("timeoutSeconds", 1)))
            assertEquals(RUNNING, stillComing.getString(STATUS))

            f.claude.asideGate?.complete(Unit)
            runCurrent()

            val answer = f.service.handle(f.call("wait", f.waitArgs("c1", ticket)))
            assertEquals(ANSWERED, answer.getString(STATUS))
            assertEquals("The parser is in Parser.kt", answer.getJSONObject("reply").getString("text"))
            // The ticket is not spent by being used: an agent that asks again gets the same answer.
            assertEquals(answer.toString(), f.service.handle(f.call("wait", f.waitArgs("c1", ticket))).toString())
        }

    @Test
    fun `an agent that answers no questions beside a chat has the ask refused before anything is asked of it`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ)

            val reason = refusalOf { f.service.handle(f.ask()) }

            assertTrue(reason, reason.startsWith("claude-code-local does not answer questions beside a chat"))
            assertTrue(f.claude.asides.isEmpty())
            // It says so now: no listing is spent on bringing it up for a look.
            assertEquals(0, f.claude.listings)
        }

    @Test
    fun `an answer that failed says why, and one that ran out of time says the agent gave none`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ)
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)

            f.claude.asideFailure = IllegalStateException("provider down")
            val failed = f.service.handle(f.ask())
            assertEquals("failed", failed.getString(STATUS))
            assertEquals("provider down", failed.getString(ERROR))

            f.claude.asideFailure = CodexSideQuestionTimeout()
            val untimely = f.service.handle(f.ask())
            assertEquals("failed", untimely.getString(STATUS))
            assertEquals("the agent gave no answer in the time allowed", untimely.getString(ERROR))
        }

    @Test
    fun `always allow on a question lets the agent ask that chat again without a card, and read it`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            val call = async { f.service.handle(f.ask()) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ALWAYS)
            runCurrent()
            assertEquals(ANSWERED, call.await().getString(STATUS))

            // The allow is the chat's allow to read, as a read's Always allow is.
            assertTrue(f.access.grants(AGENT, "c1").allows(AgentChatGrant.READ))
            assertEquals(ANSWERED, f.service.handle(f.ask()).getString(STATUS))
            assertTrue(f.activity.raised.isEmpty())
            assertEquals(2, f.claude.asides.size)
        }

    @Test
    fun `a chat the user blocked is not asked, and no card is raised for it`() =
        runTest {
            val f = fixture()
            f.access.block(AGENT, "c1")
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)

            val reason = refusalOf { f.service.handle(f.ask()) }

            assertTrue(reason, reason.contains("the user blocked agents from reaching the chat"))
            assertTrue(f.activity.raised.isEmpty())
            assertTrue(f.claude.asides.isEmpty())
        }

    @Test
    fun `a question left waiting for the user is asked once they allow it, and its ticket is had by waiting on the approval`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            f.claude.asideGate = CompletableDeferred()
            val call = async { f.service.handle(f.ask()) }
            runCurrent()
            val id = f.raised.id

            // The call's time ran out while the user thought: nothing was asked of the chat's agent yet.
            advanceTimeBy(AgentChatLimits.CALL_BUDGET_MILLIS + 1)
            runCurrent()
            val pending = call.await()
            assertEquals("pending_approval", pending.getString(STATUS))
            assertEquals(id, pending.getString(APPROVALID))
            assertTrue(f.claude.asides.isEmpty())

            f.service.respond(id, PermissionResponse.ONCE)
            val outcome = f.service.handle(f.waitForApproval(id))
            // The answer did not come in the time the agent asked for: its ticket brings it, as every
            // answer about a chat does, on the chat's own record.
            assertEquals(RUNNING, outcome.getString(STATUS))
            assertEquals(id, outcome.getString(APPROVALID))
            assertEquals(listOf("c1" to QUESTION), f.claude.asides)

            f.claude.asideGate?.complete(Unit)
            runCurrent()
            val answer = f.service.handle(f.call("wait", f.waitArgs("c1", outcome.getString(REPLYTICKET))))
            assertEquals(ANSWERED, answer.getString(STATUS))
            assertEquals(AGENT, answer.getString("runtimeId"))
            assertEquals("c1", answer.getString("sessionId"))
        }

    @Test
    fun `a ticket for an answer nobody fetched in ten minutes is said to be unknown, and the agent is told to ask again`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            f.claude.asideGate = CompletableDeferred()
            val call = async { f.service.handle(f.ask()) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            val ticket = call.await().getString(REPLYTICKET)
            // The answer came, and nobody fetched it.
            f.claude.asideGate?.complete(Unit)
            runCurrent()

            // Ten minutes later, to a sender allowed this once and no more.
            advanceTimeBy(AgentChatLimits.RESULT_TTL_MILLIS + 1)
            runCurrent()
            val reason = refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", ticket))) }
            assertTrue(reason, reason.contains("or ask the question again with session_ask"))
        }

    @Test
    fun `a question that got no answer in ten minutes is let go, and its ticket says so`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)
            f.claude.asideGate = CompletableDeferred()
            val call = async { f.service.handle(f.ask()) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            val ticket = call.await().getString(REPLYTICKET)

            // Still said to be coming within the time an answer is kept…
            advanceTimeBy(AgentChatLimits.RESULT_TTL_MILLIS - 60_000)
            runCurrent()
            val still = f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put("timeoutSeconds", 1)))
            assertEquals(RUNNING, still.getString(STATUS))

            // …and let go after it, whatever became of the agent.
            advanceTimeBy(2 * 60_000)
            runCurrent()
            val reason = refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", ticket))) }
            assertTrue(reason, reason.contains("or ask the question again with session_ask"))
            f.claude.asideGate?.complete(Unit)
            runCurrent()
        }

    @Test
    fun `an agent that says whether it answers only once it is up is brought up before it is asked`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ, on = OPENCODE, chat = ITS_CHAT)
            // Not up yet, so saying nothing; a listing brings it up.
            f.opencode.asksAsideOnceListed = true

            val data = f.service.handle(f.askOfTheOpenCodeChat())

            assertEquals(ANSWERED, data.getString(STATUS))
            assertEquals(listOf(ITS_CHAT to QUESTION), f.opencode.asides)
        }

    @Test
    fun `an agent that cannot be reached is said to be not ready, not to answer no questions`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ, on = OPENCODE, chat = ITS_CHAT)
            f.opencode.listingFailure = IllegalStateException("no process")
            f.opencode.connectionFailure = IllegalStateException("not installed")

            val reason = refusalOf { f.service.handle(f.askOfTheOpenCodeChat()) }

            assertTrue(reason, reason.startsWith("local-android is not ready: not installed"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `an agent that can be reached but has not said it answers is said to answer none`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ, on = OPENCODE, chat = ITS_CHAT)
            f.opencode.listingFailure = IllegalStateException("no sessions today")

            val reason = refusalOf { f.service.handle(f.askOfTheOpenCodeChat()) }

            assertTrue(reason, reason.startsWith("local-android does not answer questions beside a chat"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `an agent still starting once the time a listing is given is spent is said to be so, and to be asked again`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ, on = OPENCODE, chat = ITS_CHAT)
            f.opencode.listingGate = CompletableDeferred()

            val reason = refusalOf { f.service.handle(f.askOfTheOpenCodeChat()) }

            assertTrue(reason, reason.startsWith("local-android is still starting; call session_ask again in a moment"))
            assertTrue(f.opencode.asides.isEmpty())
        }

    @Test
    fun `a question with nothing in it is refused`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ)
            f.claude.capabilities = RuntimeCapabilities(sideQuestions = true)

            assertTrue(refusalOf { f.service.handle(f.call("ask", f.askArgs("   "))) }.contains("question is required"))
            assertTrue(f.claude.asides.isEmpty())
        }

    /** `session_ask` about the OpenCode chat, whose agent says whether it answers only once it is up. */
    private fun AgentChatFixture.askOfTheOpenCodeChat(): JSONObject = ask(args = askArgs(QUESTION, on = OPENCODE, chat = ITS_CHAT))

    private companion object {
        // The JSON keys the answers are read by, named once: DeepSource reports a string literal that
        // occurs three times in one file.
        const val STATUS = "status"
        const val REPLYTICKET = "replyTicket"
        const val ERROR = "error"
        const val RUNNING = "running"
        const val ANSWERED = "answered"
        const val APPROVALID = "approvalId"
        const val QUESTION = "Where is the parser?"
        const val AGENT = "claude-code-local"
        const val OPENCODE = "local-android"
        const val ITS_CHAT = "ses_a"
    }
}
