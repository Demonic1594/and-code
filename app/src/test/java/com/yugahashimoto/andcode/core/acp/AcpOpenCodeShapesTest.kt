package com.yugahashimoto.andcode.core.acp

import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What OpenCode's ACP server sends (its 2.x Rust server), as the app reads it: tool names apart
 * from titles, output text from `content`, and subagents under their own sessions.
 */
class AcpOpenCodeShapesTest {
    private val codec = AcpProtocolCodec()
    private val json = Json { ignoreUnknownKeys = true }

    private fun update(
        sessionId: String,
        body: String,
    ): AcpSessionUpdate? = codec.parseSessionUpdate(json.parseToJsonElement("""{"sessionId":"$sessionId","update":$body}""").jsonObject)

    @Test
    fun `initialize asks for subagent updates under their own sessions`() {
        val params = json.parseToJsonElement(codec.encodeInitialize(1L, "1.0")).jsonObject["params"]!!.jsonObject
        val meta = params["clientCapabilities"]!!.jsonObject["_meta"]!!.jsonObject
        assertEquals("true", meta["opencode/child-session-updates"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a tool call keeps its name apart from its title, and its output is the content text`() {
        val call =
            update(
                "s1",
                """{"sessionUpdate":"tool_call","toolCallId":"t1","name":"bash","title":"cd /w && git log --oneline -1",
                "kind":"execute","status":"pending","rawInput":{"command":"git log"}}""",
            ) as AcpSessionUpdate.ToolCall
        assertEquals("bash", call.name)
        assertEquals("cd /w && git log --oneline -1", call.title)

        val done =
            update(
                "s1",
                """{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"completed",
                "content":[{"type":"content","content":{"type":"text","text":"abc123 fix"}}],
                "rawOutput":{"metadata":{"exit":0}}}""",
            ) as AcpSessionUpdate.ToolCallUpdate
        assertEquals(JsonPrimitive("abc123 fix"), done.rawOutput)
        assertEquals("0", done.metadata?.get("exit")?.jsonPrimitive?.content)

        val failed =
            update(
                "s1",
                """{"sessionUpdate":"tool_call_update","toolCallId":"t2","status":"failed",
                "rawOutput":{"metadata":{},"error":"no such file"}}""",
            ) as AcpSessionUpdate.ToolCallUpdate
        assertEquals("no such file", failed.error)
        assertNull(failed.rawOutput)

        val legacy =
            update("s1", """{"sessionUpdate":"tool_call_update","toolCallId":"t3","rawOutput":{"output":"plain"}}""")
                as AcpSessionUpdate.ToolCallUpdate
        assertEquals(JsonPrimitive("plain"), legacy.rawOutput)
    }

    @Test
    fun `a subagent update copied into the parent is read as the subagent's own`() {
        val chunk =
            update(
                "parent",
                """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"child text"},
                "_meta":{"opencode/child-session":{"id":"child","parentID":"parent","depth":1}}}""",
            )
        assertEquals(AcpSessionUpdate.AgentMessageChunk("child", "child text"), chunk)
    }

    @Test
    fun `a child update notification names the subagent, its parent and status, then its update`() {
        val status =
            codec.parseChildUpdate(
                json.parseToJsonElement(
                    """{"rootSessionId":"p","childSessionId":"c","parentSessionId":"p","depth":1,"title":"Audit",
                    "type":"status","status":"running"}""",
                ).jsonObject,
            )
        assertEquals(listOf(AcpSessionUpdate.ChildSession("c", "p", "Audit", "running")), status)

        val carried =
            codec.parseChildUpdate(
                json.parseToJsonElement(
                    """{"rootSessionId":"p","childSessionId":"c","parentSessionId":"p","depth":1,"type":"update",
                    "update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hi"}}}""",
                ).jsonObject,
            )
        assertEquals(
            listOf(AcpSessionUpdate.ChildSession("c", "p"), AcpSessionUpdate.AgentMessageChunk("c", "hi")),
            carried,
        )
    }

    @Test
    fun `text is split by a new tool call but not by an update of a tool already shown`() {
        var counter = 0
        val translator = AcpEventTranslator(idGenerator = { "m${++counter}" })
        translator.beginTurn("s1")

        fun text(chunk: String) =
            (translator.translateUpdate(AcpSessionUpdate.AgentMessageChunk("s1", chunk)).single() as OpenCodeEvent.MessagePartUpdated).part

        text("Reading ")
        translator.translateUpdate(AcpSessionUpdate.ToolCall("s1", "t1", "README.md", "in_progress", "read"))
        assertEquals("m1:text:1", text("the files | Name ").id)
        translator.translateUpdate(AcpSessionUpdate.ToolCallUpdate("s1", "t1", "in_progress"))
        val row = text("| Lines |")
        assertEquals("m1:text:1", row.id)
        assertEquals("the files | Name | Lines |", row.text)
    }

    @Test
    fun `a tool part is named by the tool and titled by its title, with metadata and error kept`() {
        val translator = AcpEventTranslator(idGenerator = { "m1" })
        translator.beginTurn("s1")
        val part =
            (
                translator.translateUpdate(
                    AcpSessionUpdate.ToolCall(
                        "s1",
                        "t1",
                        "cd /workspace/deno && du -sh",
                        "in_progress",
                        "execute",
                        name = "bash",
                    ),
                ).single() as OpenCodeEvent.MessagePartUpdated
            ).part
        assertEquals("bash", part.tool)
        assertEquals("cd /workspace/deno && du -sh", part.state?.get("title")?.jsonPrimitive?.content)

        val done =
            (
                translator.translateUpdate(
                    AcpSessionUpdate.ToolCallUpdate(
                        "s1",
                        "t1",
                        "failed",
                        rawOutput = JsonPrimitive("du: denied"),
                        metadata = JsonObject(mapOf("sessionId" to JsonPrimitive("child"))),
                        error = "denied",
                    ),
                ).single() as OpenCodeEvent.MessagePartUpdated
            ).part
        assertEquals("du: denied", done.state?.get("output")?.jsonPrimitive?.content)
        assertEquals("denied", done.state?.get("error")?.jsonPrimitive?.content)
        assertEquals("child", (done.state?.get("metadata") as JsonObject)["sessionId"]?.jsonPrimitive?.content)

        // An agent that sends no name gets one from the kind.
        val read =
            (
                translator.translateUpdate(AcpSessionUpdate.ToolCall("s1", "t2", "README.md", "pending", "read"))
                    .single() as OpenCodeEvent.MessagePartUpdated
            ).part
        assertEquals("read", read.tool)
    }

    @Test
    fun `a subagent is announced once with its parent, busy while it runs and idle when it ends`() {
        val translator = AcpEventTranslator()
        val created = translator.translateUpdate(AcpSessionUpdate.ChildSession("c", "p", "Audit", "created"))
        val session = (created[0] as OpenCodeEvent.SessionCreated).session
        assertEquals("c", session.id)
        assertEquals("p", session.parentId)
        assertEquals("Audit", session.title)
        assertEquals(OpenCodeEvent.SessionStatusChanged("c", "busy"), created[1])

        assertEquals(emptyList<OpenCodeEvent>(), translator.translateUpdate(AcpSessionUpdate.ChildSession("c", "p")))
        val ended = translator.translateUpdate(AcpSessionUpdate.ChildSession("c", "p", status = "completed"))
        assertEquals(listOf(OpenCodeEvent.SessionStatusChanged("c", "idle")), ended)

        val first = translator.translateUpdate(AcpSessionUpdate.ChildSession("d", "p"))
        assertTrue(first[0] is OpenCodeEvent.SessionCreated)
        assertEquals(OpenCodeEvent.SessionStatusChanged("d", "busy"), first[1])
    }

    @Test
    fun `an edit's before and after texts become a patch in the tool's metadata`() {
        val done =
            update(
                "s1",
                """{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"completed",
                "content":[{"type":"diff","path":"/tmp/a.txt","oldText":"one\ntwo\nthree\n","newText":"one\n2\nthree\n"}],
                "rawOutput":{"metadata":{"exit":0}}}""",
            ) as AcpSessionUpdate.ToolCallUpdate
        val metadata = done.metadata!!
        assertEquals("0", metadata["exit"]?.jsonPrimitive?.content)
        val edit = (metadata[AcpProtocolCodec.KEY_CONTENT_DIFFS] as JsonArray).single().jsonObject
        assertEquals("/tmp/a.txt", edit["path"]?.jsonPrimitive?.content)
        val patch = edit["patch"]!!.jsonPrimitive.content
        assertTrue(patch.contains("-two\n+2\n"))
    }

    @Test
    fun `the prompt answer's cache and reasoning tokens are read`() {
        val usage =
            json.decodeFromString<AcpPromptUsage>(
                """{"inputTokens":10,"outputTokens":5,"totalTokens":60,"thoughtTokens":3,"cachedReadTokens":40,"cachedWriteTokens":2}""",
            )
        assertEquals(3L, usage.thoughtTokens)
        assertEquals(40L, usage.cachedReadTokens)
        assertEquals(2L, usage.cachedWriteTokens)
    }
}
