package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What an agent gets from the other chats on this device (see `AgentChatServiceFixture`): the
 * switch, the list, what goes out and what comes back, and what is refused outright. Approvals
 * have a file of their own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatServiceTest {
    @Test
    fun `nothing works until the user turns the feature on`() =
        runTest {
            val f = fixture()
            f.access.enabled = false

            assertTrue(refusalOf { f.service.handle(f.call("list")) }.contains("off"))
        }

    @Test
    fun `the list names every chat on this device except subagents' and blocked ones`() =
        runTest {
            val f = fixture()
            f.access.block("claude-code-local", "c3")

            val data = f.service.handle(f.call("list"))

            val sessions = data.getJSONArray("sessions")
            assertEquals(listOf("ses_a", "c1"), (0 until sessions.length()).map { sessions.getJSONObject(it).getString("sessionId") })
            assertEquals(2, data.getInt("total"))
            val claudeChat = sessions.getJSONObject(1)
            assertEquals("claude-code-local", claudeChat.getString("runtimeId"))
            assertEquals("Claude Code", claudeChat.getString("agent"))
            assertEquals("Write docs", claudeChat.getString("title"))
            assertEquals("/workspace/app", claudeChat.getString("directory"))
            assertEquals("ask", claudeChat.getString("access"))
            assertFalse(claudeChat.getBoolean("running"))
        }

    @Test
    fun `a message goes out as if the user typed it, naming who sent it and with the chat's last settings`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages =
                listOf(
                    said("m1", "user", "old request", agent = "plan", model = OpenCodeModelReference("anthropic", "claude-sonnet")),
                    said("m2", "assistant", "old reply"),
                )

            val data = f.service.handle(f.send("  Which file holds the parser?  "))

            assertEquals("sent", data.getString("status"))
            assertEquals("c1", data.getString("sessionId"))
            val (sessionId, prompt) = f.claude.prompts.single()
            assertEquals("c1", sessionId)
            assertTrue(prompt.text, prompt.text.startsWith("[agent-message hop=1/15 from=ses_a]\n"))
            assertTrue(prompt.text, prompt.text.contains("From: OpenCode chat “Fix login”."))
            assertTrue(prompt.text, prompt.text.endsWith("\n\nWhich file holds the parser?"))
            // Carried from the chat's last request, as a reply from the notification shade does.
            assertEquals("plan", prompt.agent)
            assertEquals("claude-sonnet", prompt.modelId)
            assertTrue(f.activity.isRunning("c1"))
            // Recorded against the chat's own agent, not the one selected (OpenCode here).
            assertEquals(listOf("c1" to f.claude.id), f.activity.runningOn)

            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            assertFalse(f.activity.isRunning("c1"))
            assertEquals(listOf("c1" to true), f.activity.finished)
            assertEquals(listOf("c1" to true), f.notifier.finishes)
        }

    @Test
    fun `a reply the caller waits for comes back when the turn ends`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)

            val call = async { f.service.handle(f.send(waitForReply = true)) }
            runCurrent()
            assertEquals(1, f.claude.prompts.size)

            f.claude.messages =
                listOf(
                    said("m1", "user", "[agent-message hop=1/15] x"),
                    said("m2", "assistant", "The parser is in Parser.kt", completed = 3L),
                )
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            val data = call.await()
            assertEquals("replied", data.getString("status"))
            assertEquals("The parser is in Parser.kt", data.getJSONObject("reply").getString("text"))
        }

    @Test
    fun `a reply that does not come in time is reported as running, and session_wait brings it`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)

            val call = async { f.service.handle(f.send("Summarize this", waitForReply = true, timeoutSeconds = 5)) }
            runCurrent()
            advanceTimeBy(5_001L)
            runCurrent()

            assertEquals("running", call.await().getString("status"))

            f.claude.messages =
                listOf(
                    said("m1", "user", "[agent-message hop=1/15] x"),
                    said("m2", "assistant", "Here is the summary", completed = 3L),
                )
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            val reply = f.service.handle(f.waitFor("c1"))
            assertEquals("idle", reply.getString("status"))
            assertEquals("Here is the summary", reply.getJSONObject("reply").getString("text"))
        }

    @Test
    fun `a chat that is running a turn is not messaged when the agent asks to be refused, and it is told to wait`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"

            val reason = refusalOf { f.service.handle(f.send(whenBusy = "refuse")) }

            assertTrue(reason, reason.startsWith("busy"))
            assertTrue(reason, reason.contains("session_wait"))
            assertTrue(f.claude.prompts.isEmpty())
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `a chat the runtime itself reports as running is busy too`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.busy = setOf("c1")

            assertTrue(refusalOf { f.service.handle(f.send(whenBusy = "refuse")) }.startsWith("busy"))
        }

    @Test
    fun `a chat cannot message itself`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND, on = "local-android", chat = "ses_a")
            val toItself = JSONObject().put("runtimeId", "local-android").put("sessionId", "ses_a").put("message", "hi")

            assertTrue(refusalOf { f.service.handle(f.call("send", toItself)) }.contains("itself"))
        }

    @Test
    fun `a send reports the ticket with which its answer is fetched later`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)

            val data = f.service.handle(f.send("Summarize this"))

            assertEquals("sent", data.getString("status"))
            val ticket = data.getString("replyTicket")
            assertTrue(ticket, ticket.isNotEmpty())
            f.activity.running -= "c1"
            // Without an allow to read, the ticket alone opens the reply.
            f.access.stored.clear()
            f.claude.messages = listOf(said("m1", "user", "[agent-message hop=1/15 from=ses_a] x"), said("m2", "assistant", "Here it is"))
            assertEquals("idle", f.service.handle(f.call("wait", f.waitArgs("c1", ticket))).getString("status"))
            // Once it fetched that reply the ticket is spent.
            refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", ticket))) }
        }

    @Test
    fun `what is not there is refused`() =
        runTest {
            val f = fixture()

            assertTrue(refusalOf { f.service.handle(JSONObject().put("op", "nope")) }.contains("unknown operation"))
            listOf(
                f.read(runtimeId = "gpt-local"),
                f.read(runtimeId = "remote-1"),
                f.read(sessionId = "c2"),
                f.waitForApproval("agentchat-none"),
            ).forEach {
                    request ->
                refusalOf { f.service.handle(request) }
            }
            assertTrue(refusalOf { f.service.handle(f.read(sessionId = "nope")) }.contains("chat not found"))
            assertTrue(refusalOf { f.service.handle(f.read(sessionId = "c2")) }.contains("subagent"))
            // A chat that may only be newer than the list makes the list reload, once per miss.
            assertEquals(1, f.refreshes)
        }

    @Test
    fun `a permission or question from a runtime that is not on screen reaches the user as a notification`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.service.handle(f.send())

            f.claude.events.emit(OpenCodeEvent.PermissionAsked(PermissionRequest("p9", "c1", "bash")))
            f.claude.events.emit(OpenCodeEvent.QuestionAsked(QuestionRequest(id = "q1", sessionId = "c1", questions = emptyList())))
            runCurrent()

            assertEquals(listOf("p9"), f.notifier.permissions)
            assertEquals(listOf("q1"), f.notifier.questions)
        }

    @Test
    fun `a run on the runtime that is on screen is left to the app's own stream`() =
        runTest {
            val f = fixture()
            f.registry.select("claude-code-local")
            f.access.allow(AgentChatGrant.SEND)
            f.service.handle(f.send())

            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            assertTrue(f.notifier.finishes.isEmpty())
            assertTrue(f.activity.finished.isEmpty())
        }

    @Test
    fun `a turn that fails is reported, but not when the user stopped it`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.service.handle(f.send())
            f.claude.events.emit(OpenCodeEvent.SessionError("c1", "Provider down"))
            runCurrent()
            assertEquals(listOf("c1" to false), f.notifier.finishes)

            f.service.handle(f.send("try again"))
            f.claude.events.emit(OpenCodeEvent.SessionError("c1", "stopped", name = "AbortError"))
            runCurrent()

            assertEquals(listOf("c1" to false), f.notifier.finishes)
            assertFalse(f.activity.isRunning("c1"))
        }

    @Test
    fun `a send the runtime refuses says so and does not leave the chat running`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.failSends = true

            val reason = refusalOf { f.service.handle(f.send()) }

            assertTrue(reason, reason.contains("could not be sent"))
            assertFalse(f.activity.isRunning("c1"))
            assertEquals(listOf("c1" to false), f.activity.finished)
        }
}
