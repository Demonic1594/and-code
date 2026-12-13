package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.feature.chat.ToolRisk
import com.yugahashimoto.andcode.feature.chat.ToolRisks
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.SessionApproval
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The approvals an agent's request waits for (see `AgentChatServiceFixture`): what the user is
 * shown, what each answer does, how long one stays open, and the bounds on agents talking to each
 * other.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatApprovalsServiceTest {
    @Test
    fun `reading a chat that asks waits for the user, then returns what was said`() =
        runTest {
            val f = fixture()
            f.claude.messages = listOf(said("m1", "user", "Please write the docs"), said("m2", "assistant", "Done", completed = 5L))

            val call = async { f.service.handle(f.read()) }
            runCurrent()

            // On the chat the agent waits in, naming itself and the chat it is about.
            val raised = f.raised
            assertTrue(AppApprovals.isAppRaised(raised.id))
            assertEquals("ses_a", raised.sessionId)
            assertEquals("Read chat “Write docs” (Claude Code)", raised.permission)
            assertEquals(listOf("From: OpenCode · “Fix login”", "To: Claude Code · “Write docs”"), raised.patterns)
            assertEquals("Fix login" to "local-android", f.activity.raisedWith.single())
            assertEquals(ToolRisk.READ_ONLY, ToolRisks.of(raised))
            assertTrue(raised.canAlwaysAllow)

            assertTrue(f.service.respond(raised.id, PermissionResponse.ONCE))
            runCurrent()

            val messages = call.await().getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("Please write the docs", messages.getJSONObject(0).getString("text"))
            // Answered once: the card goes, and nothing is remembered.
            assertTrue(f.activity.raised.isEmpty())
            assertTrue(f.access.stored.isEmpty())
        }

    @Test
    fun `always allow on a read lets later reads through, and nothing else`() =
        runTest {
            val f = fixture()
            val first = async { f.service.handle(f.read()) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ALWAYS)
            runCurrent()
            first.await()

            val grants = f.access.grants("claude-code-local", "c1")
            assertTrue(grants.allows(AgentChatGrant.READ))
            assertFalse(grants.allows(AgentChatGrant.SEND))

            val second = f.service.handle(f.read())
            assertEquals(1, f.activity.raisedWith.size)
            assertEquals(0, second.getJSONArray("messages").length())

            val send = async { f.service.handle(f.send()) }
            runCurrent()
            assertEquals(2, f.activity.raisedWith.size)
            send.cancel()
        }

    @Test
    fun `a refusal is told to the agent, and the user is not asked the same thing again at once`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.read()) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.REJECT)
            runCurrent()

            assertEquals("rejected", call.await().getString("status"))
            assertTrue(refusalOf { f.service.handle(f.read()) }.contains("refused your last request"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `without an answer in time the call says what is pending, and the approval stays open`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.read()) }
            runCurrent()
            val id = f.raised.id

            advanceTimeBy(AgentChatLimits.CALL_BUDGET_MILLIS + 1)
            runCurrent()

            val data = call.await()
            assertEquals("pending_approval", data.getString("status"))
            assertEquals(id, data.getString("approvalId"))
            assertEquals(1, f.activity.raised.size)

            // The same request again only waits on that approval: there is no second card.
            val again = async { f.service.handle(f.read()) }
            runCurrent()
            assertEquals(1, f.activity.raised.size)
            again.cancel()

            f.service.respond(id, PermissionResponse.ALWAYS)
            runCurrent()

            val outcome = f.service.handle(f.waitForApproval(id))
            assertEquals("done", outcome.getString("status"))
            assertEquals(id, outcome.getString("approvalId"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `switching the feature off while an approval waits means a late allow does nothing`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.send("Still worth sending?")) }
            runCurrent()
            f.access.enabled = false

            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            runCurrent()

            val data = call.await()
            assertEquals("failed", data.getString("status"))
            assertTrue(data.getString("error"), data.getString("error").contains("switched Agent-to-agent messaging off"))
            assertTrue(f.claude.prompts.isEmpty())
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `an approval nobody answers expires and takes its card with it`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.read()) }
            runCurrent()
            val id = f.raised.id
            advanceTimeBy(AgentChatLimits.CALL_BUDGET_MILLIS + 1)
            runCurrent()
            call.await()

            advanceTimeBy(AgentChatLimits.APPROVAL_TTL_MILLIS + 1)
            runCurrent()

            assertTrue(f.activity.raised.isEmpty())
            assertEquals("expired", f.service.handle(f.waitForApproval(id)).getString("status"))
            assertFalse(f.service.respond(id, PermissionResponse.ONCE))
        }

    @Test
    fun `a blocked chat is neither listed nor reached`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.READ, AgentChatGrant.SEND)
            f.access.block("claude-code-local", "c1")
            f.access.block("claude-code-local", "c3")
            f.access.block("local-android", "ses_a")

            assertEquals(0, f.service.handle(f.call("list")).getInt("total"))
            listOf(f.read(), f.send(), f.waitFor("c1")).forEach { request ->
                val reason = refusalOf { f.service.handle(request) }
                assertTrue(reason, reason.contains("blocked"))
            }
            assertTrue(f.claude.prompts.isEmpty())
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `an approval to message shows the message and both chats on the sender's chat`() =
        runTest {
            val f = fixture()

            val call = async { f.service.handle(f.send("Please add tests")) }
            runCurrent()

            val raised = f.raised
            assertEquals("ses_a", raised.sessionId)
            assertEquals("Message chat “Write docs” (Claude Code)", raised.permission)
            assertEquals(
                listOf(
                    "From: OpenCode · “Fix login”",
                    "To: Claude Code · “Write docs”",
                    "Folder: /workspace/app",
                    "First message:",
                    "Please add tests",
                ),
                raised.patterns,
            )
            assertEquals(ToolRisk.EXECUTING, ToolRisks.of(raised))
            assertEquals("EXECUTING", (raised.metadata[ToolRisks.APP_RAISED_RISK] as JsonPrimitive).content)

            f.service.respond(raised.id, PermissionResponse.ONCE)
            runCurrent()

            assertEquals("sent", call.await().getString("status"))
            assertTrue(f.claude.prompts.single().second.text.endsWith("Please add tests"))
            assertFalse(f.access.grants("claude-code-local", "c1").allows(AgentChatGrant.SEND))
        }

    @Test
    fun `the approval warns when nothing will ask before running what the chat is sent`() =
        runTest {
            val f = fixture()
            f.claude.sessionApproval = SessionApproval.NEVER_ASKS

            val call = async { f.service.handle(f.send()) }
            runCurrent()

            assertTrue(f.raised.patterns.any { it.contains("may run what it is sent without asking for approval") })

            call.cancel()
        }

    @Test
    fun `a message approved after the call gave up still goes out, once`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.send("First result is in")) }
            runCurrent()
            advanceTimeBy(AgentChatLimits.CALL_BUDGET_MILLIS + 1)
            runCurrent()
            val id = call.await().getString("approvalId")
            assertTrue(f.claude.prompts.isEmpty())

            f.service.respond(id, PermissionResponse.ALWAYS)
            runCurrent()

            assertEquals(1, f.claude.prompts.size)
            assertTrue(f.access.grants("claude-code-local", "c1").allows(AgentChatGrant.SEND))
            assertEquals("sent", f.service.handle(f.waitForApproval(id)).getString("status"))
        }

    @Test
    fun `hops are counted, and an exchange between agents stops at the limit`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.opencode.messages = listOf(said("m0", "user", agentMessage(1, 15, "A message from another agent.", "start")))

            f.service.handle(f.send("answer two"))

            assertTrue(f.claude.prompts.single().second.text.startsWith("[agent-message hop=2/15 from=ses_a]"))
            f.activity.running -= "c1"
            f.opencode.messages = listOf(said("m0", "user", agentMessage(f.access.maxHops, 15, "A message from another agent.", "start")))

            assertTrue(refusalOf { f.service.handle(f.send("answer four")) }.contains("passed its limit of ${f.access.maxHops} messages"))
            assertEquals(1, f.claude.prompts.size)
        }

    @Test
    fun `the hop is counted on the chat that answers too, so an agent that cannot be named is stopped as well`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages = listOf(said("m0", "user", agentMessage(f.access.maxHops, 15, "A message from another agent.", "earlier")))

            val reason = refusalOf { f.service.handle(f.call("send", f.sendArgs(), chat = null)) }

            assertTrue(reason, reason.contains("passed its limit of ${f.access.maxHops} messages"))
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `the same chat asking again is a new question, not the next hop`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages =
                listOf(
                    said("m0", "user", agentMessage(f.access.maxHops, 15, "A message from another agent.", "earlier", from = "ses_a")),
                )

            f.service.handle(f.send("and one more"))

            assertTrue(f.claude.prompts.single().second.text.startsWith("[agent-message hop=1/15 from=ses_a]"))
        }

    @Test
    fun `the same agent asking again is a new question too, where its chat is not known`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages =
                listOf(
                    said("m0", "user", agentMessage(f.access.maxHops, 15, "A message from another agent.", "earlier", by = "9f3a")),
                )

            f.service.handle(f.call("send", f.sendArgs(), chat = null, caller = "9f3a"))

            assertTrue(f.claude.prompts.single().second.text.startsWith("[agent-message hop=1/15 by=9f3a]"))
        }

    @Test
    fun `the limit on an exchange is the user's setting`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.access.maxHops = 2
            f.opencode.messages = listOf(said("m0", "user", agentMessage(2, 2, "A message from another agent.", "earlier")))

            val reason = refusalOf { f.service.handle(f.send("and back again")) }

            assertTrue(reason, reason.contains("passed its limit of 2 messages"))
            assertEquals(2, f.access.maxHops)
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `too many messages to one chat in a short while are refused`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            val limit = AgentChatLimits.rateLimitFor(f.access.maxHops)
            repeat(limit) { n ->
                f.service.handle(f.send("message $n"))
                f.activity.running -= "c1"
            }

            val reason = refusalOf { f.service.handle(f.send("one more")) }

            assertTrue(reason, reason.contains("already got $limit messages"))
            assertEquals(limit, f.claude.prompts.size)
        }

    @Test
    fun `two agents can answer each other up to the limit without the rate limit cutting in`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND, on = "claude-code-local", chat = "c1")
            f.access.allow(AgentChatGrant.SEND, on = "local-android", chat = "ses_a")
            val limit = AgentChatLimits.DEFAULT_MAX_HOPS

            // Claude Code's chat answering back into OpenCode's.
            fun back(text: String): JSONObject =
                JSONObject().put("runtimeId", "local-android").put("sessionId", "ses_a").put("message", text)

            for (hop in 1..limit) {
                val toClaude = hop % 2 == 1
                val data =
                    if (toClaude) {
                        f.service.handle(f.send("hop $hop"))
                    } else {
                        f.service.handle(f.call("send", back("hop $hop"), chat = "c1"))
                    }
                assertEquals("sent", data.getString("status"))
                val target = if (toClaude) f.claude else f.opencode
                val delivered = target.prompts.last().second.text
                assertTrue(delivered, delivered.startsWith("[agent-message hop=$hop/$limit "))
                // What the app delivered is the newest message from the user in the chat that received it.
                val transcript = listOf(said("m$hop", "user", delivered))
                if (toClaude) f.claude.messages = transcript else f.opencode.messages = transcript
                f.activity.running -= if (toClaude) "c1" else "ses_a"
            }

            // The next answer, back from Claude Code's chat, is the first past the limit. The same
            // sender asking again stays within it: the exchange has not grown.
            val reason = refusalOf { f.service.handle(f.call("send", back("one too many"), chat = "c1")) }

            assertTrue(reason, reason.contains("passed its limit of $limit messages"))
            assertEquals((limit + 1) / 2, f.claude.prompts.size)
            assertEquals(limit / 2, f.opencode.prompts.size)
        }

    @Test
    fun `an agent whose chat is not identified has its approval on the chat it is about`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.call("send", f.sendArgs(), chat = null)) }
            runCurrent()

            val raised = f.raised
            assertEquals("c1", raised.sessionId)
            assertEquals("Write docs" to "claude-code-local", f.activity.raisedWith.single())
            assertEquals("From: an agent whose chat is not identified", raised.patterns.first())

            f.service.respond(raised.id, PermissionResponse.ONCE)
            runCurrent()

            assertEquals("sent", call.await().getString("status"))
            assertTrue(f.claude.prompts.single().second.text.contains("From: an agent whose chat is not identified."))
        }

    @Test
    fun `a new chat always asks, and its first message goes with it`() =
        runTest {
            val f = fixture()
            val args =
                JSONObject()
                    .put("runtimeId", "claude-code")
                    .put("workspacePath", "/workspace/app/")
                    .put("title", "Parser tests")
                    .put("message", "Add tests for the parser")

            val call = async { f.service.handle(f.call("create", args)) }
            runCurrent()

            // Nothing is made before the user says so, and there is nothing to remember.
            val raised = f.raised
            assertFalse(raised.canAlwaysAllow)
            assertEquals("ses_a", raised.sessionId)
            assertEquals("New chat on Claude Code", raised.permission)
            assertEquals(
                listOf(
                    "From: OpenCode · “Fix login”",
                    "To: a new chat on Claude Code",
                    "Folder: /workspace/app",
                    "Title: Parser tests",
                    "First message:",
                    "Add tests for the parser",
                ),
                raised.patterns,
            )
            assertTrue(f.claude.created.isEmpty())

            f.service.respond(raised.id, PermissionResponse.ONCE)
            runCurrent()

            val data = call.await()
            assertEquals("sent", data.getString("status"))
            assertTrue(data.getBoolean("created"))
            assertEquals("new-1", data.getString("sessionId"))
            assertEquals("Parser tests" to "/workspace/app", f.claude.created.single())
            val prompt = f.claude.prompts.single().second
            assertTrue(prompt.text, prompt.text.startsWith("[agent-message hop=1/15 from=ses_a]"))
            assertTrue(prompt.text, prompt.text.endsWith("Add tests for the parser"))
            assertNull(prompt.agent)
            assertEquals(1, f.refreshes)
            assertTrue(f.access.stored.isEmpty())
        }

    @Test
    fun `a new chat without a message is only created`() =
        runTest {
            val f = fixture()
            val args = JSONObject().put("runtimeId", "claude-code").put("title", JSONObject.NULL).put("message", JSONObject.NULL)
            val call = async { f.service.handle(f.call("create", args)) }
            runCurrent()
            assertEquals(listOf("From: OpenCode · “Fix login”", "To: a new chat on Claude Code"), f.raised.patterns)
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            runCurrent()

            val data = call.await()

            assertEquals("created", data.getString("status"))
            assertEquals(null to null, f.claude.created.single())
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `a project the agent does not have is refused before the user is asked`() =
        runTest {
            val f = fixture()
            val args = JSONObject().put("runtimeId", "claude-code").put("workspacePath", "/nowhere")

            val reason = refusalOf { f.service.handle(f.call("create", args)) }

            assertTrue(reason, reason.contains("not one of"))
            assertTrue(reason, reason.contains("/workspace/app"))
            assertTrue(f.activity.raised.isEmpty())
        }

    @Test
    fun `a refused new chat is not made`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.call("create", JSONObject().put("runtimeId", "claude-code").put("message", "go"))) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.REJECT)
            runCurrent()

            assertEquals("rejected", call.await().getString("status"))
            assertTrue(f.claude.created.isEmpty())
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `a reply goes back to whoever holds the ticket the send gave, and to nobody else without an allow`() =
        runTest {
            val f = fixture()
            val call = async { f.service.handle(f.call("send", f.sendArgs(), chat = null)) }
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            runCurrent()
            val ticket = call.await().getString("replyTicket")
            assertEquals(1, f.claude.prompts.size)
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            // No ticket: another agent, which may neither read nor message this chat, gets nothing.
            val reason = refusalOf { f.service.handle(f.waitFor("c1")) }
            assertTrue(reason, reason.contains("replyTicket"))
            refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", "not-the-ticket"), chat = null)) }
            // The ticket is its holder's own, whoever it says it is...
            assertEquals("idle", f.service.handle(f.call("wait", f.waitArgs("c1", ticket))).getString("status"))
            // ...and it fetches that one reply: what the chat says afterwards is not its sender's to read.
            refusalOf { f.service.handle(f.call("wait", f.waitArgs("c1", ticket), chat = null)) }
        }
}
