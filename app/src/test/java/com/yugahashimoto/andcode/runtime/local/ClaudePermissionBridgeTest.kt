package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.UUID

class ClaudePermissionBridgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `pollPending surfaces a new permission request once`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"ls"}""",
                permissionLabel = "Bash",
            ),
        )

        val first = bridge.pollPending()
        assertEquals(1, first.size)
        assertEquals(requestId, first.single().requestId)
        assertEquals("Bash", first.single().toolName)
        assertTrue(first.single().permissionLabel.contains("Bash"))

        assertTrue(bridge.pollPending().isEmpty())
    }

    @Test
    fun `pendingRequests recovers a request the event stream already carried`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.QUESTION,
                toolName = "AskUserQuestion",
                toolInputJson = """{"questions":[{"question":"Pick?","options":[{"label":"A"}]}]}""",
                permissionLabel = "AskUserQuestion",
            ),
        )

        // The watcher already emitted it; a chat opened later must still find it on disk.
        bridge.pollPending()
        assertEquals(listOf(requestId), bridge.pendingRequests().map { it.requestId })
    }

    @Test
    fun `pendingRequests does not consume the watcher's one-shot emission`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )

        assertEquals(listOf(requestId), bridge.pendingRequests().map { it.requestId })
        assertEquals(listOf(requestId), bridge.pollPending().map { it.requestId })
    }

    @Test
    fun `respond writes a response the hook can read`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()

        assertTrue(bridge.respond(requestId, PermissionResponse.ONCE, remember = false))
        val response = bridge.readResponse(requestId)
        assertNotNull(response)
        assertEquals("allow", response!!.decision)
        assertFalse(response.remember)
    }

    @Test
    fun `reject writes deny`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        assertTrue(bridge.respond(requestId, PermissionResponse.REJECT, remember = false, message = "nope"))
        assertEquals("deny", bridge.readResponse(requestId)!!.decision)
        assertEquals("nope", bridge.readResponse(requestId)!!.message)
    }

    @Test
    fun `a reject without a message tells the agent not to retry`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = "{}",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()

        assertTrue(bridge.respond(requestId, PermissionResponse.REJECT, remember = false))

        assertEquals(ClaudePermissionBridge.DECLINED_MESSAGE, bridge.readResponse(requestId)!!.message)
    }

    @Test
    fun `always allow records a remembered rule`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"git status"}""",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))
        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
        assertFalse(bridge.isAlwaysAllowed("Write", """{"file_path":"a"}"""))
        // The answer is in the history, with the rule it left behind.
        val entry = bridge.approvals.entries.value.single()
        assertEquals(ApprovalLog.PHONE, entry.how)
        assertTrue(entry.allowed)
        assertEquals("git status", entry.summary)
        assertEquals("git status", entry.rule)
    }

    @Test
    fun `allowing a whole MCP server covers its other tools and no other server's`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "mcp__browser__browser_read",
                toolInputJson = """{"ref":"e1"}""",
                permissionLabel = "mcp__browser__browser_read",
                cwd = "/root/shop",
            ),
        )
        val request = bridge.pollPending().single()
        assertEquals("browser", bridge.toPermissionRequest(request).mcpServer)
        assertNull(bridge.toPermissionRequest(request.copy(toolName = "Bash")).mcpServer)

        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true, wholeServer = true))

        assertTrue(bridge.isAlwaysAllowed("mcp__browser__browser_click", """{"ref":"e2"}""", cwd = "/root/shop"))
        // Whatever the input: a server's tool taking a "command" is still that server's.
        assertTrue(bridge.isAlwaysAllowed("mcp__browser__browser_eval", """{"command":"x; y"}""", cwd = "/root/shop"))
        assertFalse(bridge.isAlwaysAllowed("mcp__docs__query", "{}", cwd = "/root/shop"))
        assertFalse(bridge.isAlwaysAllowed("mcp__browser__browser_click", "{}", cwd = "/root/blog"))
        val rule = bridge.rules.value.single()
        assertEquals("mcp__browser__*", rule.toolName)
        assertEquals("browser", ClaudePermissionBridge.serverOfRule(rule.toolName))
        assertEquals("mcp__browser__*", bridge.approvals.entries.value.single().rule)
    }

    @Test
    fun `only MCP tools name a server`() {
        assertEquals("browser", ClaudePermissionBridge.mcpServerOf("mcp__browser__browser_read"))
        assertNull(ClaudePermissionBridge.mcpServerOf("Bash"))
        assertNull(ClaudePermissionBridge.mcpServerOf("mcp__browser"))
        assertNull(ClaudePermissionBridge.serverOfRule("mcp__browser__browser_read"))
        // A deeper name written by hand is not read as a rule for server "a".
        assertNull(ClaudePermissionBridge.serverOfRule("mcp__a__b__*"))
        assertFalse(ClaudePermissionBridge.coversServer("mcp__browser__*", "mcp__browserx__read"))
    }

    @Test
    fun `a refusal on the phone is in the history without a rule`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Write",
                toolInputJson = """{"file_path":"/root/.bashrc","content":"x"}""",
                permissionLabel = "Write",
            ),
        )
        bridge.pollPending()
        bridge.respond(requestId, PermissionResponse.REJECT, remember = false)

        val entry = bridge.approvals.entries.value.single()
        assertFalse(entry.allowed)
        assertEquals("/root/.bashrc", entry.summary)
        assertEquals(null, entry.rule)
    }

    @Test
    fun `an always-allowed command does not cover a chained one`() {
        val bridge = ClaudePermissionBridge(folder.root)
        approveAlways(bridge, "git status")

        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status --short"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status; rm -rf ~"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git statusfoo"}"""))
    }

    @Test
    fun `a chained command approved with always is not remembered`() {
        val bridge = ClaudePermissionBridge(folder.root)
        approveAlways(bridge, "git status && rm -rf ~")

        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"anything"}"""))
    }

    @Test
    fun `a tool-wide rule never covers a command`() {
        val bridge = ClaudePermissionBridge(folder.root)
        java.io.File(folder.root, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash"}]}""")

        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"rm -rf ~"}"""))
    }

    @Test
    fun `always allow is offered only where a rule can be kept`() {
        val bridge = ClaudePermissionBridge(folder.root)

        fun requestFor(command: String?) =
            ClaudePermissionBridge.Request(
                requestId = UUID.randomUUID().toString(),
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = command?.let { buildJsonObject { put("command", it) }.toString() } ?: "{}",
                permissionLabel = "Bash",
            )

        assertTrue(bridge.toPermissionRequest(requestFor("mkdir /tmp/always9")).canAlwaysAllow)
        // Chained, redirected and wrapped commands are approved once by design: no button for them.
        assertFalse(bridge.toPermissionRequest(requestFor("mkdir /tmp/x && touch /tmp/y")).canAlwaysAllow)
        assertFalse(bridge.toPermissionRequest(requestFor("ls > /tmp/out")).canAlwaysAllow)
        assertFalse(bridge.toPermissionRequest(requestFor("bash -c ls")).canAlwaysAllow)
        // A call without a command becomes a tool-wide rule, so it can always be remembered.
        assertTrue(bridge.toPermissionRequest(requestFor(null)).canAlwaysAllow)
        // A command that is not a string has no rule to keep, so it is not offered.
        val objectCommand =
            ClaudePermissionBridge.Request(
                requestId = UUID.randomUUID().toString(),
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":{"nested":"rm"}}""",
                permissionLabel = "Bash",
            )
        assertFalse(bridge.toPermissionRequest(objectCommand).canAlwaysAllow)
        // A blocked command is never allowed, so it is not offered either.
        bridge.block("mkdir")
        assertFalse(bridge.toPermissionRequest(requestFor("mkdir /tmp/always9")).canAlwaysAllow)
    }

    private fun approveAlways(
        bridge: ClaudePermissionBridge,
        command: String,
        cwd: String? = null,
    ) {
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = buildJsonObject { put("command", command) }.toString(),
                permissionLabel = "Bash",
                cwd = cwd,
            ),
        )
        bridge.pollPending()
        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))
    }

    @Test
    fun `always allow is kept for the project it was approved in`() {
        val bridge = ClaudePermissionBridge(folder.root)
        approveAlways(bridge, "npm test", cwd = "/root/shop/")

        assertEquals(
            listOf(ClaudePermissionBridge.CommandRule("Bash", "npm test", blocks = false, project = "/root/shop")),
            bridge.rules.value,
        )
        val call = """{"command":"npm test"}"""
        assertTrue(bridge.isAlwaysAllowed("Bash", call, cwd = "/root/shop"))
        assertTrue(bridge.isAlwaysAllowed("Bash", call, cwd = "/root/shop/web"))
        assertFalse(bridge.isAlwaysAllowed("Bash", call, cwd = "/root/shopfront"))
        assertFalse(bridge.isAlwaysAllowed("Bash", call, cwd = null))

        // The same command approved in another project is a second rule, forgotten on its own.
        approveAlways(bridge, "npm test", cwd = "/root/blog")
        bridge.forget(ClaudePermissionBridge.CommandRule("Bash", "npm test", blocks = false, project = "/root/shop"))

        assertFalse(bridge.isAlwaysAllowed("Bash", call, cwd = "/root/shop"))
        assertTrue(bridge.isAlwaysAllowed("Bash", call, cwd = "/root/blog"))
    }

    @Test
    fun `a rule from before projects, or approved without a directory, applies everywhere`() {
        File(folder.root, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"ls"}]}""")
        val bridge = ClaudePermissionBridge(folder.root)
        approveAlways(bridge, "git status", cwd = null)

        assertTrue(bridge.rules.value.all { it.project == null })
        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"ls -la"}""", cwd = "/anywhere"))
        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}""", cwd = "/root/shop"))
    }

    @Test
    fun `only an absolute directory below the root names a project`() {
        assertEquals("/root/shop", ClaudePermissionBridge.projectOf("/root/shop//"))
        // A trailing space is part of the directory's name, so it is a different project.
        assertEquals("/root/shop ", ClaudePermissionBridge.projectOf("/root/shop "))
        assertFalse(ClaudePermissionBridge.appliesIn("/root/shop ", "/root/shop"))
        assertNull(ClaudePermissionBridge.projectOf("/"))
        assertNull(ClaudePermissionBridge.projectOf("shop"))
        assertNull(ClaudePermissionBridge.projectOf(""))
        assertTrue(ClaudePermissionBridge.appliesIn(null, null))
        assertFalse(ClaudePermissionBridge.appliesIn("/root/shop", "relative/shop"))
        assertFalse(ClaudePermissionBridge.appliesIn("/root/shop", "/root/shop/../blog"))
    }

    @Test
    fun `answer question writes answers payload`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.QUESTION,
                toolName = "AskUserQuestion",
                toolInputJson = """{"questions":[{"question":"Pick?","options":[{"label":"A"}]}]}""",
                permissionLabel = "AskUserQuestion",
            ),
        )
        bridge.pollPending()
        assertTrue(
            bridge.answerQuestion(
                requestId,
                questionsJson = """[{"question":"Pick?","options":[{"label":"A"}]}]""",
                answers = mapOf("Pick?" to "A"),
            ),
        )
        val response = bridge.readResponse(requestId)!!
        assertEquals("allow", response.decision)
        assertNotNull(response.answersJson)
        assertTrue(response.answersJson!!.contains("Pick?"))
    }

    @Test
    fun `unknown request id returns false`() {
        val bridge = ClaudePermissionBridge(folder.root)
        assertFalse(bridge.respond("missing", PermissionResponse.ONCE, remember = false))
        assertNull(bridge.readResponse("missing"))
    }

    @Test
    fun `hook settings fragment marks and-code permission hook`() {
        val fragment = ClaudePermissionHooks.settingsFragment()
        assertTrue(fragment.contains("PermissionRequest"))
        assertTrue(fragment.contains(ClaudePermissionHooks.HOOK_GUEST_PATH))
        assertTrue(fragment.contains("and-code-claude-permission"))
    }

    @Test
    fun `mergeSettings injects hook without dropping existing hooks`() {
        val existing =
            """
            {
              "hooks": {
                "Stop": [{ "matcher": "*", "hooks": [{ "type": "command", "command": "echo hi" }] }]
              }
            }
            """.trimIndent()
        val merged = ClaudePermissionHooks.mergeSettingsJson(existing)
        assertTrue(merged.contains("echo hi"))
        assertTrue(merged.contains("PermissionRequest"))
        assertTrue(merged.contains(ClaudePermissionHooks.HOOK_GUEST_PATH))
    }

    @Test
    fun `mergeSettings checks blocked commands before every Bash call and keeps the user's own`() {
        val existing =
            """
            {
              "hooks": {
                "PreToolUse": [
                  { "matcher": "Edit", "hooks": [{ "type": "command", "command": "my-lint" }] },
                  { "matcher": "Bash", "hooks": [{ "type": "command", "command": "/old/and-code-claude-permission-hook.sh --pre-tool-use" }] }
                ]
              }
            }
            """.trimIndent()

        val preToolUse =
            kotlinx.serialization.json.Json.parseToJsonElement(ClaudePermissionHooks.mergeSettingsJson(existing))
                .jsonObject.getValue("hooks").jsonObject.getValue("PreToolUse").jsonArray
        val commands =
            preToolUse.map {
                it.jsonObject.getValue(
                    "hooks",
                ).jsonArray.single().jsonObject.getValue("command").jsonPrimitive.content
            }

        assertEquals(listOf("my-lint", ClaudePermissionHooks.BLOCK_CHECK_COMMAND), commands)
        assertEquals("Bash", preToolUse.last().jsonObject.getValue("matcher").jsonPrimitive.content)
    }

    @Test
    fun `a blocked command is refused and listed until it is forgotten`() {
        val bridge = ClaudePermissionBridge(folder.root)

        assertTrue(bridge.block(" rm  -rf "))
        assertFalse(bridge.block("  "))
        val rule = ClaudePermissionBridge.CommandRule("Bash", "rm -rf", blocks = true)

        assertEquals(listOf(rule), bridge.rules.value)
        assertEquals(rule, bridge.blockedBy("Bash", """{"command":"cd x && rm -rf /"}"""))
        assertNull(bridge.blockedBy("Bash", """{"command":"rm -r x"}"""))
        assertNull(bridge.blockedBy("Read", """{"file_path":"/x"}"""))
        // A second bridge on the same folder reads the same rules, as the guest hook does.
        assertEquals(listOf(rule), ClaudePermissionBridge(folder.root).rules.value)

        bridge.forget(rule)

        assertTrue(bridge.rules.value.isEmpty())
        assertNull(bridge.blockedBy("Bash", """{"command":"rm -rf /"}"""))
    }

    @Test
    fun `a blocked command is never remembered as always allowed`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.block("rm -rf")
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"rm -rf build"}""",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()

        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))

        assertEquals(listOf(ClaudePermissionBridge.CommandRule("Bash", "rm -rf", blocks = true)), bridge.rules.value)
        File(folder.root, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"rm -rf"}]}""")
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"rm -rf build"}"""))
    }

    @Test
    fun `an always-allow rule shows in the list and can be forgotten`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"git status --short"}""",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true)
        val rule = ClaudePermissionBridge.CommandRule("Bash", "git status", blocks = false)

        assertEquals(listOf(rule), bridge.rules.value)

        bridge.forget(rule)

        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
        assertTrue(bridge.rules.value.isEmpty())
    }

    @Test
    fun `an approval of a command blocked while it waited still refuses it`() {
        val bridge = ClaudePermissionBridge(folder.root)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(
            ClaudePermissionBridge.Request(
                requestId = requestId,
                androidSessionId = "session-1",
                kind = ClaudePermissionBridge.Kind.PERMISSION,
                toolName = "Bash",
                toolInputJson = """{"command":"rm -rf build"}""",
                permissionLabel = "Bash",
            ),
        )
        bridge.pollPending()
        bridge.block("rm -rf")

        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))

        assertEquals("deny", bridge.readResponse(requestId)!!.decision)
        assertEquals(ClaudePermissionBridge.blockedMessage("rm -rf"), bridge.readResponse(requestId)!!.message)
        assertFalse(bridge.isAlwaysAllowed("Bash", """{"command":"rm -rf build"}"""))
    }

    @Test
    fun `forgetting the last blocking rule removes the file the hook checks`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.block("rm -rf")

        bridge.forget(ClaudePermissionBridge.CommandRule("Bash", "rm -rf", blocks = true))

        assertFalse(File(folder.root, ClaudePermissionBridge.BLOCK_RULES_FILE).exists())
    }

    @Test
    fun `an unreadable blocking rules file is kept rather than replaced`() {
        val file = File(folder.root, ClaudePermissionBridge.BLOCK_RULES_FILE)
        file.writeText("{not json")
        val bridge = ClaudePermissionBridge(folder.root)

        assertFalse(bridge.block("sudo"))
        bridge.forget(ClaudePermissionBridge.CommandRule("Bash", "sudo", blocks = true))

        assertEquals("{not json", file.readText())
    }

    @Test
    fun `mergeSettings keeps the user's handlers that share a group with AndCode's`() {
        val existing =
            """
            {
              "hooks": {
                "PreToolUse": [
                  { "matcher": "Bash", "hooks": [
                    { "type": "command", "command": "my-audit" },
                    { "type": "command", "command": "/old/and-code-claude-permission-hook.sh --pre-tool-use" }
                  ] }
                ]
              }
            }
            """.trimIndent()

        val groups =
            kotlinx.serialization.json.Json.parseToJsonElement(ClaudePermissionHooks.mergeSettingsJson(existing))
                .jsonObject.getValue("hooks").jsonObject.getValue("PreToolUse").jsonArray
        val commands =
            groups.map {
                    group ->
                group.jsonObject.getValue("hooks").jsonArray.map { it.jsonObject.getValue("command").jsonPrimitive.content }
            }

        assertEquals(listOf(listOf("my-audit"), listOf(ClaudePermissionHooks.BLOCK_CHECK_COMMAND)), commands)
    }

    private fun guestRequest(
        requestId: String,
        command: String = "git status",
    ) = ClaudePermissionBridge.Request(
        requestId = requestId,
        androidSessionId = "session-1",
        kind = ClaudePermissionBridge.Kind.PERMISSION,
        toolName = "Bash",
        toolInputJson = """{"command":"$command"}""",
        permissionLabel = "Bash",
    )

    /**
     * The guest writes the pending files, id included, and the reply's path is built from that id:
     * one naming another path must not put the reply among the app's own files.
     */
    @Test
    fun `a request whose id is a path is ignored and never answered`() {
        val bridgeRoot = File(folder.root, "claude-bridge")
        val appFolder = folder.newFolder("shared_prefs")
        val bridge = ClaudePermissionBridge(bridgeRoot)
        val escapingId = "../../shared_prefs/settings"
        File(bridgeRoot, "pending/${UUID.randomUUID()}.json").writeText(
            """{"kind":"permission","requestId":"$escapingId","androidSessionId":"s","toolName":"Bash",""" +
                """"toolInput":{"command":"ls"},"permissionLabel":"Bash"}""",
        )

        assertEquals(emptyList<ClaudePermissionBridge.Request>(), bridge.pollPending())
        assertFalse(bridge.respond(escapingId, PermissionResponse.ONCE, remember = false))

        assertEquals(emptyList<String>(), appFolder.list()!!.toList())
    }

    @Test
    fun `a reply is never written through a link the guest planted`() {
        val bridgeRoot = File(folder.root, "claude-bridge")
        val prefs = File(folder.newFolder("shared_prefs"), "settings.xml").apply { writeText("<map/>") }
        val bridge = ClaudePermissionBridge(bridgeRoot)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(guestRequest(requestId))
        bridge.pollPending()
        Files.createSymbolicLink(File(bridgeRoot, "responses/$requestId.json.tmp").toPath(), prefs.toPath())

        assertTrue(bridge.respond(requestId, PermissionResponse.ONCE, remember = false))

        assertEquals("<map/>", prefs.readText())
        assertEquals("allow", bridge.readResponse(requestId)!!.decision)
    }

    @Test
    fun `a remembered rule is never written through a link the guest planted`() {
        val bridgeRoot = File(folder.root, "claude-bridge")
        val prefs = File(folder.newFolder("shared_prefs"), "settings.xml").apply { writeText("<map/>") }
        val bridge = ClaudePermissionBridge(bridgeRoot)
        val requestId = UUID.randomUUID().toString()
        bridge.writeGuestRequest(guestRequest(requestId))
        bridge.pollPending()
        Files.createSymbolicLink(File(bridgeRoot, "always-rules.json.tmp").toPath(), prefs.toPath())

        assertTrue(bridge.respond(requestId, PermissionResponse.ALWAYS, remember = true))

        assertEquals("<map/>", prefs.readText())
        assertTrue(bridge.isAlwaysAllowed("Bash", """{"command":"git status"}"""))
    }

    private fun sessionRequest(
        requestId: String,
        session: String,
    ) = ClaudePermissionBridge.Request(
        requestId = requestId,
        androidSessionId = session,
        kind = ClaudePermissionBridge.Kind.PERMISSION,
        toolName = "Bash",
        toolInputJson = """{"command":"ls"}""",
        permissionLabel = "Bash",
    )

    @Test
    fun `a stopped chat's prompts and answers are removed and others stay`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.writeGuestRequest(sessionRequest("gone", "deleted-chat"))
        bridge.writeGuestRequest(sessionRequest("kept", "other-chat"))
        bridge.pollPending()
        assertTrue(bridge.respond("gone", PermissionResponse.REJECT, remember = false))

        bridge.discardSession("deleted-chat")

        assertFalse(File(folder.root, "pending/gone.json").exists())
        assertFalse(File(folder.root, "responses/gone.json").exists())
        // A new bridge, as after an app restart, finds only the other chat's prompt.
        assertEquals(listOf("kept"), ClaudePermissionBridge(folder.root).pollPending().map { it.requestId })
    }

    @Test
    fun `a prompt older than the hook could still be waiting is not shown again`() {
        val bridge = ClaudePermissionBridge(folder.root)
        bridge.writeGuestRequest(sessionRequest("old", "chat"))
        bridge.writeGuestRequest(sessionRequest("new", "chat"))
        File(folder.root, "pending/old.json").setLastModified(System.currentTimeMillis() - 3L * 60 * 60 * 1000)

        assertEquals(listOf("new"), bridge.pollPending().map { it.requestId })
        assertFalse(File(folder.root, "pending/old.json").exists())
    }
}
