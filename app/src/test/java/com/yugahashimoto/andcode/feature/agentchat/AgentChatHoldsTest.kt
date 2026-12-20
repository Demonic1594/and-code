package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeCapabilities
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A message an agent sends to a chat that is running a turn (`whenBusy`): held by the app until the
 * chat is free, which is the default; steered into the turn where the agent can take one; or
 * refused, as every one was before, when the agent asks for that. See `AgentChatServiceFixture`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatHoldsTest {
    private val willWait = "Claude Code is working on a turn, so the message will wait and go in when the chat is free."

    private companion object {
        // The JSON keys the answers are read by, named once: DeepSource reports a string literal that occurs
        // three times in one file.
        const val STATUS = "status"
        const val REPLYTICKET = "replyTicket"
        const val ERROR = "error"
        const val STEER = "steer"
        const val STEERED = "steered"
        const val DROPPED = "dropped"
        const val TIMEOUT_SECONDS = "timeoutSeconds"
        const val RUNNING = "running"
    }

    @Test
    fun `a message for a busy chat is held by default, and the card the user approves says it will wait`() =
        runTest {
            val f = fixture()
            f.activity.running += "c1"

            val call = async { f.service.handle(f.send()) }
            runCurrent()

            assertTrue(f.raised.patterns.toString(), f.raised.patterns.contains(willWait))
            f.service.respond(f.raised.id, PermissionResponse.ONCE)

            val data = call.await()
            assertEquals("held", data.getString(STATUS))
            assertTrue(data.getString(REPLYTICKET).isNotEmpty())
            assertTrue(data.getString("hint"), data.getString("hint").contains("session_wait"))
            assertTrue(f.claude.prompts.isEmpty())
            // Asked once, for a real message: nothing is asked again when it goes in.
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `the held message goes in when the chat is free, and its ticket then waits for the reply`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            assertTrue("it waits a moment first, for what the user may have queued", f.claude.prompts.isEmpty())
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()

            assertEquals(listOf("c1"), f.claude.prompts.map { it.first })
            assertTrue(f.claude.prompts.single().second.text.contains("Which file holds the parser?"))
            assertTrue(f.activity.isRunning("c1"))

            f.claude.messages =
                listOf(
                    said("m1", "user", "[agent-message hop=1/15] x"),
                    said("m2", "assistant", "The parser is in Parser.kt", completed = 3L),
                )
            val wait = async { f.service.handle(f.call("wait", f.waitArgs("c1", ticket))) }
            runCurrent()
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            val reply = wait.await()
            assertEquals("replied", reply.getString(STATUS))
            assertEquals("The parser is in Parser.kt", reply.getJSONObject("reply").getString("text"))
        }

    @Test
    fun `session_wait for a message still waiting says so, and the ticket stays good`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            val reply = f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put(TIMEOUT_SECONDS, 2)))

            assertEquals("held", reply.getString(STATUS))
            assertEquals(ticket, reply.getString(REPLYTICKET))
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `the user's own message, sent on the same signal, goes first and the held one waits for its turn`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            f.service.handle(f.send())
            runCurrent()

            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            // What the user had queued in that chat starts a turn of its own.
            f.activity.running += "c1"
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertTrue(f.claude.prompts.isEmpty())

            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()

            assertEquals(listOf("c1"), f.claude.prompts.map { it.first })
        }

    @Test
    fun `an agent that asks to be refused is told the chat is busy, and nothing is kept`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"

            val reason = refusalOf { f.service.handle(f.send(whenBusy = "refuse")) }

            assertTrue(reason, reason.startsWith("busy"))
            assertTrue(f.claude.prompts.isEmpty())
            assertTrue(f.activity.raised.isEmpty())
            // Said for a chat that is free, it changes nothing.
            f.activity.running -= "c1"
            assertEquals("sent", f.service.handle(f.send(whenBusy = "refuse")).getString(STATUS))
        }

    @Test
    fun `whenBusy is one of three words`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)

            assertTrue(refusalOf { f.service.handle(f.send(whenBusy = "interrupt")) }.contains("whenBusy must be hold, steer or refuse"))
            assertEquals("sent", f.service.handle(f.send(whenBusy = "HOLD")).getString(STATUS))
        }

    @Test
    fun `a steer hands the message to the running turn, and its ticket waits for that turn`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.capabilities = RuntimeCapabilities(supportsSteering = true)
            f.activity.running += "c1"

            val data = f.service.handle(f.send(whenBusy = STEER))

            assertEquals(STEERED, data.getString(STATUS))
            assertEquals("c1", f.claude.prompts.single().first)
            assertTrue(data.getString("hint"), data.getString("hint").contains("session_wait"))
            // It started nothing: no turn is watched, and nothing new counts as running.
            assertTrue(f.activity.runningOn.isEmpty())

            f.claude.messages = listOf(said("m1", "user", "x"), said("m2", "assistant", "Steered in mid-turn", completed = 3L))
            val wait = async { f.service.handle(f.call("wait", f.waitArgs("c1", data.getString(REPLYTICKET)))) }
            runCurrent()
            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            assertEquals("replied", wait.await().getString(STATUS))
        }

    @Test
    fun `a steer where the agent cannot take one is held instead, and the reply says which happened`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"

            val data = f.service.handle(f.send(whenBusy = STEER))

            assertEquals("held", data.getString(STATUS))
            assertTrue(data.getString("note"), data.getString("note").startsWith("claude-code-local could not take the message"))
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `a steer is decided when the message goes in, not when it was asked for`() =
        runTest {
            val f = fixture()
            f.claude.capabilities = RuntimeCapabilities(supportsSteering = true)

            // Asked while the chat was free; busy by the time the user approved: steered, and not
            // said to be something the agent cannot do.
            val call = async { f.service.handle(f.send(whenBusy = STEER)) }
            runCurrent()
            assertFalse(f.raised.patterns.toString(), f.raised.patterns.contains(willWait))
            f.activity.running += "c1"
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            assertEquals(STEERED, call.await().getString(STATUS))

            // And a turn that cannot take it just then, as it ends, leaves the message held instead.
            val f2 = fixture()
            f2.access.allow(AgentChatGrant.SEND)
            f2.claude.capabilities = RuntimeCapabilities(supportsSteering = true)
            f2.claude.takesSteers = false
            f2.activity.running += "c1"
            val held = f2.service.handle(f2.send(whenBusy = STEER))
            assertEquals("held", held.getString(STATUS))
            assertTrue(held.getString("note"), held.getString("note").startsWith("claude-code-local could not take the message"))
            assertTrue(f2.claude.prompts.isEmpty())
            f2.activity.running -= "c1"
            f2.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertEquals(listOf("c1"), f2.claude.prompts.map { it.first })
        }

    @Test
    fun `a turn that begins in the moment before the message goes in leaves it held, not refused`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            // Free each time the app looks, until the user sends in that chat between one look and the next.
            var looks = 0
            f.claude.onBusyRead = { if (++looks == 2) f.activity.running += "c1" }

            val held = f.service.handle(f.send())

            assertEquals("held", held.getString(STATUS))
            assertTrue(f.claude.prompts.isEmpty())
            runCurrent()
            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertEquals(listOf("c1"), f.claude.prompts.map { it.first })

            // And one that asked to steer joins the turn that began then, as it joins any running turn.
            val f2 = fixture()
            f2.access.allow(AgentChatGrant.SEND)
            f2.claude.capabilities = RuntimeCapabilities(supportsSteering = true)
            var looks2 = 0
            f2.claude.onBusyRead = { if (++looks2 == 2) f2.activity.running += "c1" }
            assertEquals(STEERED, f2.service.handle(f2.send(whenBusy = STEER)).getString(STATUS))
            assertEquals(listOf("c1"), f2.claude.prompts.map { it.first })
        }

    @Test
    fun `a fourth message is refused before the user is asked`() =
        runTest {
            val f = fixture()
            f.activity.running += "c1"
            repeat(AgentChatLimits.HELD_PER_CHAT) {
                val call = async { f.service.handle(f.send("number $it")) }
                runCurrent()
                f.service.respond(f.raised.id, PermissionResponse.ONCE)
                assertEquals("held", call.await().getString(STATUS))
            }

            val reason = refusalOf { f.service.handle(f.send("one more")) }

            assertTrue(reason, reason.contains("\"Write docs\" already has 3 messages from agents waiting for it"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `a ticket nobody knows is said so, and is not taken for no right to read the chat`() =
        runTest {
            val f = fixture()

            val reason = refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", "no-such-ticket"))) }

            assertTrue(reason, reason.startsWith("No message of yours is known here by that replyTicket"))
        }

    @Test
    fun `a fourth message waiting for one chat is refused`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            repeat(AgentChatLimits.HELD_PER_CHAT) { assertEquals("held", f.service.handle(f.send("number $it")).getString(STATUS)) }

            val reason = refusalOf { f.service.handle(f.send("one more")) }

            assertTrue(reason, reason.contains("\"Write docs\" already has 3 messages from agents waiting for it"))
        }

    @Test
    fun `a held message that never finds the chat free is dropped after half an hour, and its ticket says so once`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            // The turn never ends: the watch on it gives up on its own, and the message is past its time.
            advanceTimeBy(AgentChatLimits.SUPERVISION_MAX_MILLIS + 4 * AgentChatLimits.TRANSCRIPT_POLL_MILLIS)
            runCurrent()

            assertTrue(f.claude.prompts.isEmpty())
            val told = f.service.handle(f.call("wait", f.waitArgs("c1", ticket)))
            assertEquals(DROPPED, told.getString(STATUS))
            assertTrue(told.getString(ERROR), told.getString(ERROR).contains("waited 30 minutes"))
            // Told once: a later wait with that ticket is an ordinary one, and says nothing of it again.
            val again = f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put(TIMEOUT_SECONDS, 1)))
            assertEquals(RUNNING, again.getString(STATUS))
        }

    @Test
    fun `the limits are looked at again when a held message goes in`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            // Meanwhile the user lowered the limit, and the chat got a message from another agent.
            f.access.maxHops = 1
            f.claude.messages = listOf(said("u9", "user", agentMessage(1, 15, "A note.", "Earlier.", "ses_other", null)))
            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()

            assertTrue(f.claude.prompts.isEmpty())
            val told = f.service.handle(f.call("wait", f.waitArgs("c1", ticket)))
            assertEquals(DROPPED, told.getString(STATUS))
            assertTrue(told.getString(ERROR), told.getString(ERROR).contains("passed its limit"))
        }

    @Test
    fun `a held message whose send is cancelled is dropped, not sent twice, and its ticket says so once`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            // The chat comes free, and the send into it is cancelled from within the runtime's call.
            f.claude.cancelSends = true
            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertEquals(listOf("c1"), f.claude.prompts.map { it.first })

            // Nothing waits for the chat any more: the end of another turn sends nothing a second time.
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertEquals(1, f.claude.prompts.size)

            val told = f.service.handle(f.call("wait", f.waitArgs("c1", ticket)))
            assertEquals(DROPPED, told.getString(STATUS))
            assertTrue(told.getString(ERROR), told.getString(ERROR).contains("The message was not sent"))
            // Told once: a later wait with that ticket is an ordinary one, and says nothing of it again.
            f.activity.running += "c1"
            val again = f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put(TIMEOUT_SECONDS, 1)))
            assertEquals(RUNNING, again.getString(STATUS))
        }

    @Test
    fun `a wait for a kept message that goes in during the call ends at the call's limit, not later`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"
            val ticket = f.service.handle(f.send()).getString(REPLYTICKET)
            runCurrent()

            // Twenty seconds into the wait the chat comes free, the message goes in, and the turn it starts runs
            // on. Not on a multiple of the watch's fifteen: an end that lands on that mark is lost to it.
            val wait = async { f.service.handle(f.call("wait", f.waitArgs("c1", ticket).put(TIMEOUT_SECONDS, 60))) }
            runCurrent()
            advanceTimeBy(20_000)
            f.activity.running -= "c1"
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()
            advanceTimeBy(AgentChatLimits.HOLD_SETTLE_MILLIS)
            runCurrent()
            assertEquals(listOf("c1"), f.claude.prompts.map { it.first })

            // The call has sixty seconds of its own: it says the turn is running then, not sixty seconds later.
            advanceTimeBy(AgentChatLimits.CALL_BUDGET_MILLIS - 20_000 - AgentChatLimits.HOLD_SETTLE_MILLIS - 1_000)
            runCurrent()
            assertFalse(wait.isCompleted)
            advanceTimeBy(1_001)
            runCurrent()
            assertTrue(wait.isCompleted)
            assertEquals(RUNNING, wait.await().getString(STATUS))
        }
}
