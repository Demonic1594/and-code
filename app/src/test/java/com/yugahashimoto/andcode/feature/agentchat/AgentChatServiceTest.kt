package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.settings.AgentChatGrant
import com.yugahashimoto.andcode.data.settings.AgentChatGrants
import com.yugahashimoto.andcode.feature.chat.ToolRisk
import com.yugahashimoto.andcode.feature.chat.ToolRisks
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.SessionApproval
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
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
 * The decisions of the service, against two local agents (OpenCode and Claude Code) with OpenCode's
 * chat on screen: what asks the user, what is refused, what goes out and what comes back.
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
            assertTrue(prompt.text, prompt.text.startsWith("[agent-message hop=1/3 from=ses_a]\n"))
            assertTrue(prompt.text, prompt.text.contains("From: OpenCode chat “Fix login”."))
            assertTrue(prompt.text, prompt.text.endsWith("\n\nWhich file holds the parser?"))
            // Carried from the chat's last request, as a reply from the notification shade does.
            assertEquals("plan", prompt.agent)
            assertEquals("claude-sonnet", prompt.modelId)
            assertTrue(f.activity.isRunning("c1"))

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
                    said("m1", "user", "[agent-message hop=1/3] x"),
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
                    said("m1", "user", "[agent-message hop=1/3] x"),
                    said("m2", "assistant", "Here is the summary", completed = 3L),
                )
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            val reply = f.service.handle(f.waitFor("c1"))
            assertEquals("idle", reply.getString("status"))
            assertEquals("Here is the summary", reply.getJSONObject("reply").getString("text"))
        }

    @Test
    fun `a chat that is running a turn is not messaged, and the agent is told to wait`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.activity.running += "c1"

            val reason = refusalOf { f.service.handle(f.send()) }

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

            assertTrue(refusalOf { f.service.handle(f.send()) }.startsWith("busy"))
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
            f.opencode.messages = listOf(said("m0", "user", agentMessage(1, "A message from another agent.", "start")))

            f.service.handle(f.send("answer two"))

            assertTrue(f.claude.prompts.single().second.text.startsWith("[agent-message hop=2/3 from=ses_a]"))
            f.activity.running -= "c1"
            f.opencode.messages = listOf(said("m0", "user", agentMessage(MAX_HOPS, "A message from another agent.", "start")))

            assertTrue(refusalOf { f.service.handle(f.send("answer four")) }.contains("limit of $MAX_HOPS hops"))
            assertEquals(1, f.claude.prompts.size)
        }

    @Test
    fun `the hop is counted on the chat that answers too, so an agent that cannot be named is stopped as well`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages = listOf(said("m0", "user", agentMessage(MAX_HOPS, "A message from another agent.", "earlier")))

            val reason = refusalOf { f.service.handle(f.call("send", f.sendArgs(), chat = null)) }

            assertTrue(reason, reason.contains("limit of $MAX_HOPS hops"))
            assertTrue(f.claude.prompts.isEmpty())
        }

    @Test
    fun `the same chat asking again is a new question, not the next hop`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            f.claude.messages =
                listOf(
                    said("m0", "user", agentMessage(MAX_HOPS, "A message from another agent.", "earlier", from = "ses_a")),
                )

            f.service.handle(f.send("and one more"))

            assertTrue(f.claude.prompts.single().second.text.startsWith("[agent-message hop=1/3 from=ses_a]"))
        }

    @Test
    fun `too many messages to one chat in a short while are refused`() =
        runTest {
            val f = fixture()
            f.access.allow(AgentChatGrant.SEND)
            repeat(AgentChatLimits.RATE_LIMIT_COUNT) { n ->
                f.service.handle(f.send("message $n"))
                f.activity.running -= "c1"
            }

            val reason = refusalOf { f.service.handle(f.send("one more")) }

            assertTrue(reason, reason.contains("already got ${AgentChatLimits.RATE_LIMIT_COUNT} messages"))
            assertEquals(AgentChatLimits.RATE_LIMIT_COUNT, f.claude.prompts.size)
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
            assertTrue(prompt.text, prompt.text.startsWith("[agent-message hop=1/3 from=ses_a]"))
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
    fun `a reply goes back only to the chat that asked for it`() =
        runTest {
            val f = fixture()
            f.service.handle(f.call("send", f.sendArgs(), chat = null))
            runCurrent()
            f.service.respond(f.raised.id, PermissionResponse.ONCE)
            runCurrent()
            assertEquals(1, f.claude.prompts.size)
            f.claude.events.emit(OpenCodeEvent.SessionIdle("c1"))
            runCurrent()

            // Another agent, which may neither read nor message this chat, does not get the answer.
            val reason = refusalOf { f.service.handle(f.waitFor("c1")) }
            assertTrue(reason, reason.contains("not open to agents"))
            // The one the user let message it does.
            assertEquals(
                "idle",
                f.service.handle(
                    f.call("wait", JSONObject().put("runtimeId", "claude-code-local").put("sessionId", "c1"), chat = null),
                ).getString("status"),
            )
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

    /** Runs [block], which must be refused, and returns the reason the agent is given. */
    private suspend fun refusalOf(block: suspend () -> JSONObject): String {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("expected a refusal but got $error", error is AgentChatRefused)
        return error?.message.orEmpty()
    }

    private fun TestScope.fixture(): Fixture {
        val opencode = FakeTarget("local-android", LocalAgent.OPEN_CODE)
        val claude = FakeTarget("claude-code-local", LocalAgent.CLAUDE_CODE)
        val registry =
            RuntimeRegistry(
                store = FakeStore("local-android"),
                localTarget = opencode,
                additionalTargets = listOf(claude),
                remoteFactory = { error("unused") },
            )
        val access = FakeAccess()
        val activity = FakeActivity()
        val notifier = FakeNotifier()
        val listed =
            mutableListOf(
                RuntimeSessionRef("local-android", LocalAgent.OPEN_CODE, OpenCodeSession(id = "ses_a", title = "Fix login")),
                RuntimeSessionRef(
                    "claude-code-local",
                    LocalAgent.CLAUDE_CODE,
                    OpenCodeSession(id = "c1", title = "Write docs", directory = "/workspace/app"),
                ),
                RuntimeSessionRef(
                    "claude-code-local",
                    LocalAgent.CLAUDE_CODE,
                    OpenCodeSession(id = "c2", title = "Child", parentId = "c1"),
                ),
                RuntimeSessionRef("claude-code-local", LocalAgent.CLAUDE_CODE, OpenCodeSession(id = "c3", title = "Private")),
                RuntimeSessionRef("remote-1", null, OpenCodeSession(id = "r1", title = "On the PC")),
            )
        val fixture = Fixture(access, activity, notifier, opencode, claude, registry, FakeCatalog(listed))
        fixture.service =
            AgentChatService(
                registry = registry,
                catalog = fixture.catalog,
                activity = activity,
                access = access,
                notifier = notifier,
                card = AgentChatCardText.English,
                agentText = AgentChatAgentText.English,
                // What outlives a call (the approval's wait, the watch on a turn) must not hold the test open.
                scope = backgroundScope,
                timing = AgentChatTiming(now = { testScheduler.currentTime }),
            )
        return fixture
    }

    private fun said(
        id: String,
        role: String,
        text: String,
        completed: Long? = null,
        agent: String? = null,
        model: OpenCodeModelReference? = null,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info =
                OpenCodeMessageInfo(
                    id = id,
                    sessionId = "c1",
                    role = role,
                    time = OpenCodeTime(completed = completed),
                    agent = agent,
                    model = model,
                ),
            parts = listOf(OpenCodePart(type = "text", text = text)),
        )

    private class Fixture(
        val access: FakeAccess,
        val activity: FakeActivity,
        val notifier: FakeNotifier,
        val opencode: FakeTarget,
        val claude: FakeTarget,
        val registry: RuntimeRegistry,
        val catalog: FakeCatalog,
    ) {
        lateinit var service: AgentChatService

        /** How often the service found the list behind and asked for a new one. */
        val refreshes: Int get() = catalog.refreshes

        /** The one approval waiting for the user. */
        val raised: PermissionRequest get() = activity.raised.values.single()

        fun call(
            op: String,
            args: JSONObject = JSONObject(),
            chat: String? = "ses_a",
        ): JSONObject = JSONObject().put("op", op).put("args", args).put("chat", chat ?: JSONObject.NULL)

        fun read(
            sessionId: String = "c1",
            runtimeId: String = "claude-code-local",
        ): JSONObject = call("read", JSONObject().put("runtimeId", runtimeId).put("sessionId", sessionId))

        fun send(
            text: String = "Which file holds the parser?",
            waitForReply: Boolean? = null,
            timeoutSeconds: Int? = null,
        ): JSONObject = call("send", sendArgs(text, waitForReply, timeoutSeconds))

        fun sendArgs(
            text: String = "Which file holds the parser?",
            waitForReply: Boolean? = null,
            timeoutSeconds: Int? = null,
        ): JSONObject =
            JSONObject()
                .put("runtimeId", "claude-code-local")
                .put("sessionId", "c1")
                .put("message", text)
                .apply {
                    if (waitForReply != null) put("waitForReply", waitForReply)
                    if (timeoutSeconds != null) put("timeoutSeconds", timeoutSeconds)
                }

        fun waitFor(sessionId: String): JSONObject =
            call("wait", JSONObject().put("runtimeId", "claude-code-local").put("sessionId", sessionId))

        fun waitForApproval(approvalId: String): JSONObject = call("wait", JSONObject().put("approvalId", approvalId))
    }

    /** The chats the app lists, and a count of the times the service asked for them again. */
    private class FakeCatalog(
        val listed: MutableList<RuntimeSessionRef>,
    ) : AgentChatCatalog {
        var refreshes = 0

        override fun sessions(): List<RuntimeSessionRef> = listed.toList()

        override fun refresh() {
            refreshes++
        }
    }

    private class FakeStore(
        override var selectedRuntimeId: String?,
    ) : RuntimeConnectionStore {
        override fun connections(): List<ConnectionProfile> = emptyList()

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private class FakeAccess(
        var enabled: Boolean = true,
    ) : AgentChatAccessStore {
        val stored = mutableMapOf<String, AgentChatGrants>()

        override fun grants(
            runtimeId: String,
            sessionId: String,
        ): AgentChatGrants = stored["$runtimeId/$sessionId"] ?: AgentChatGrants.ASKING

        override fun grant(
            runtimeId: String,
            sessionId: String,
            grant: AgentChatGrant,
        ) {
            val current = grants(runtimeId, sessionId)
            stored["$runtimeId/$sessionId"] =
                current.copy(read = current.read || grant == AgentChatGrant.READ, send = current.send || grant == AgentChatGrant.SEND)
        }

        /** The user's own choice from the Tools panel, by default for Claude Code's chat `c1`. */
        fun allow(
            vararg grants: AgentChatGrant,
            on: String = "claude-code-local",
            chat: String = "c1",
        ) {
            stored["$on/$chat"] = AgentChatGrants(read = AgentChatGrant.READ in grants, send = AgentChatGrant.SEND in grants)
        }

        fun block(
            runtimeId: String,
            sessionId: String,
        ) {
            stored["$runtimeId/$sessionId"] = AgentChatGrants(blocked = true)
        }
    }

    private class FakeActivity : AgentChatActivity {
        val raised = LinkedHashMap<String, PermissionRequest>()
        val raisedWith = mutableListOf<Pair<String?, String>>()
        val running = mutableSetOf<String>()
        val finished = mutableListOf<Pair<String, Boolean>>()

        override suspend fun raisePermission(
            request: PermissionRequest,
            title: String?,
            runtimeId: String,
        ) {
            raised[request.id] = request
            raisedWith += title to runtimeId
        }

        override fun resolvePermission(permissionId: String) {
            raised.remove(permissionId)
        }

        override fun isRunning(sessionId: String): Boolean = sessionId in running

        override fun markRunning(sessionId: String) {
            running += sessionId
        }

        override fun markFinished(
            sessionId: String,
            unread: Boolean,
        ) {
            running -= sessionId
            finished += sessionId to unread
        }
    }

    private class FakeNotifier : AgentChatNotifier {
        val permissions = mutableListOf<String>()
        val questions = mutableListOf<String>()

        /** Each session whose turn ended, to whether it ended well. */
        val finishes = mutableListOf<Pair<String, Boolean>>()

        override fun asked(
            request: PermissionRequest,
            title: String?,
            runtimeId: String,
        ) {
            permissions += request.id
        }

        override fun asked(
            request: QuestionRequest,
            title: String?,
            runtimeId: String,
        ) {
            questions += request.id
        }

        override fun finished(
            sessionId: String,
            title: String?,
            runtimeId: String,
        ) {
            finishes += sessionId to true
        }

        override fun failed(
            sessionId: String,
            message: String?,
            runtimeId: String,
        ) {
            finishes += sessionId to false
        }
    }

    private class FakeTarget(
        override val id: String,
        override val agent: LocalAgent?,
    ) : RuntimeTarget {
        override val type: RuntimeType = RuntimeType.LOCAL
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected("1.0"))
        override var sessionApproval: SessionApproval = SessionApproval.ASKS

        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 64)
        val prompts = mutableListOf<Pair<String, PromptRequest>>()
        val created = mutableListOf<Pair<String?, String?>>()
        var messages: List<OpenCodeMessage> = emptyList()
        var busy: Set<String>? = null
        var failSends = false

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession {
            created += title to directory
            return OpenCodeSession(id = "new-${created.size}", title = title.orEmpty(), directory = directory)
        }

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = messages

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = listOf(WorkspaceRef("/workspace/app", "app", "/workspace/app"))

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            prompts += sessionId to request
            if (failSends) error("send failed")
        }

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override suspend fun busySessionIds(directory: String?): Set<String>? = busy

        override fun events(): Flow<OpenCodeEvent> = events
    }
}
