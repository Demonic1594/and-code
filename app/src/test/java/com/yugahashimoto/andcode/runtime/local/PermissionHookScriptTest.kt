package com.yugahashimoto.andcode.runtime.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the guest's PermissionRequest hook under the host's sh and jq and checks that its answers
 * have the shape Claude Code reads: `hookSpecificOutput.decision.behavior`, not PreToolUse's
 * `permissionDecision`, which Claude Code drops (and then denies the call). Skipped without jq.
 */
class PermissionHookScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val script =
        listOf(
            "src/main/assets/scripts/and-code-claude-permission-hook.sh",
            "app/src/main/assets/scripts/and-code-claude-permission-hook.sh",
        ).map(::File).first { it.isFile }

    private val bridge by lazy { folder.newFolder("bridge") }

    @Before
    fun needsShellAndJq() {
        assumeTrue("needs sh and jq", runCatching { exec("sh", "-c", "command -v jq").waitFor() == 0 }.getOrDefault(false))
    }

    @Test
    fun `an always-allow rule answers allow in the PermissionRequest shape`() {
        File(bridge, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"git status"}]}""")

        val answer = runHook(bashCall("git status --short"))

        assertEquals("allow", answer.behavior())
        assertNull(answer.hookOutput()["permissionDecision"])
    }

    @Test
    fun `a rule for a whole MCP server allows its tools and asks for another server's`() {
        // A malformed entry and a deeper name written by hand are skipped, not fatal to the match.
        File(bridge, "always-rules.json").writeText(
            """{"rules":[{"project":"x"},{"toolName":"mcp__docs__q__*"},{"toolName":"mcp__browser__*","project":"/root/shop"}]}""",
        )

        fun mcpCall(tool: String) =
            """{"hook_event_name":"PermissionRequest","session_id":"s1","tool_name":"$tool","cwd":"/root/shop",""" +
                """"tool_input":{"ref":"e1"}}"""

        assertEquals("allow", runHook(mcpCall("mcp__browser__browser_click")).behavior())
        assertEquals("deny", runHook(mcpCall("mcp__browserx__read"), response = """{"decision":"deny"}""").behavior())
        assertEquals("deny", runHook(mcpCall("mcp__docs__query"), response = """{"decision":"deny"}""").behavior())
    }

    @Test
    fun `a rule kept for a project allows only there, and the request carries the directory`() {
        File(bridge, "always-rules.json").writeText(
            """{"rules":[{"toolName":"Bash","commandPrefix":"npm test","project":"/root/shop"}]}""",
        )

        assertEquals("allow", runHook(bashCall("npm test", cwd = "/root/shop/web")).behavior())
        val climbing = runHook(bashCall("npm test", cwd = "/root/shop/../blog"), response = """{"decision":"deny"}""")
        assertEquals("deny", climbing.behavior())

        var asked: JsonObject? = null
        val elsewhere =
            runHook(
                bashCall("npm test", cwd = "/root/shopfront"),
                response = """{"decision":"deny","message":"no"}""",
                onRequest = { asked = it },
            )
        assertEquals("deny", elsewhere.behavior())
        assertEquals("/root/shopfront", asked?.get("cwd")?.jsonPrimitive?.content)
    }

    @Test
    fun `a kind allowed by the user runs without asking, and a command is never allowed by kind`() {
        File(bridge, "class-rules.json").writeText("""{"allow":["read","edit"]}""")

        assertEquals("allow", runHook(toolCall("Read", """{"file_path":"/root/shop/a.kt"}""")).behavior())
        assertEquals("allow", runHook(toolCall("Edit", """{"file_path":"src/a.kt"}""")).behavior())
        assertEquals("deny", runHook(bashCall("ls"), response = declined).behavior())
        // The web is a kind of its own, and only exact tool names count.
        assertEquals("deny", runHook(toolCall("WebFetch", """{"url":"https://example.com"}"""), response = declined).behavior())
        assertEquals("deny", runHook(toolCall("read", """{"file_path":"a"}"""), response = declined).behavior())
        assertEquals("deny", runHook(toolCall("mcp__fs__Read", """{"file_path":"a"}"""), response = declined).behavior())
    }

    @Test
    fun `AndCode's reading tools are reading, but not those that can start a language server while that is on`() {
        File(bridge, "class-rules.json").writeText("""{"allow":["read"]}""")
        val servers = File(folder.root, "language-servers.json")
        val lsp = "ANDCODE_LSP"
        val env = mapOf("ANDCODE_LSP_CONFIG" to servers.absolutePath, lsp to "")

        fun call(tool: String) = toolCall(tool, """{"query":"x"}""")
        val search = "mcp__and-code-files__files_search"
        val references = "mcp__and-code-files__files_find_references"
        val impact = "mcp__and-code-files__files_impact"

        assertEquals("allow", runHook(call(search), env = env).behavior())
        assertEquals("allow", runHook(call("mcp__and-code-run__run_logs"), env = env).behavior())
        assertEquals("allow", runHook(call(references), env = env).behavior())
        // Tools that change files or run commands are never reading.
        assertEquals("deny", runHook(call("mcp__and-code-files__files_edit"), response = declined, env = env).behavior())
        assertEquals("deny", runHook(call("mcp__and-code-run__run_shell"), response = declined, env = env).behavior())

        servers.writeText("""{"enabled": true}""")
        assertEquals("deny", runHook(call(references), response = declined, env = env).behavior())
        assertEquals("allow", runHook(call(search), env = env).behavior())
        // The variable the files server reads first decides, both ways.
        assertEquals("allow", runHook(call(impact), env = env + (lsp to "0")).behavior())
        servers.delete()
        val forced = env + (lsp to " On ")
        assertEquals("deny", runHook(call(impact), response = declined, env = forced).behavior())
    }

    @Test
    fun `editing by kind never reaches the hook's rules, settings, git or outside the project`() {
        File(bridge, "class-rules.json").writeText("""{"allow":["edit"]}""")

        listOf(
            "${bridge.path}/block-rules.json",
            "/root/shop/.claude/settings.json",
            "/root/.claude/settings.json",
            "/root/shop/.git/hooks/pre-commit",
            "/root/shop/.mcp.json",
            "/root/shop/../blog/a.kt",
            "/etc/profile",
        ).forEach { path ->
            val answer = runHook(toolCall("Write", buildJsonObject { put("file_path", path) }.toString()), response = declined)
            assertEquals(path, "deny", answer.behavior())
        }
    }

    @Test
    fun `editing by kind does not reach settings or git through a symlink`() {
        File(bridge, "class-rules.json").writeText("""{"allow":["edit"]}""")
        val project = folder.newFolder("shop")
        File(project, "config").mkdirs()
        File(project, "sub").mkdirs()
        // The project's own .claude is a link to config, and sub/.claude is a link to config too.
        java.nio.file.Files.createSymbolicLink(File(project, ".claude").toPath(), File(project, "config").toPath())
        java.nio.file.Files.createSymbolicLink(File(project, "sub/.claude").toPath(), File(project, "config").toPath())

        listOf("config/settings.json", "sub/.claude/settings.json", ".claude/settings.json").forEach { path ->
            val call = toolCall("Write", buildJsonObject { put("file_path", path) }.toString(), cwd = project.path)
            assertEquals(path, "deny", runHook(call, response = declined).behavior())
        }
        val ordinary = toolCall("Write", """{"file_path":"src/a.kt"}""", cwd = project.path)
        assertEquals("allow", runHook(ordinary).behavior())
    }

    @Test
    fun `a damaged kinds file allows nothing`() {
        listOf(
            """{"allow":"xreadx"}""",
            """{"allow":["read",1]}""",
            """{"allow":["read",{}]}""",
            // Two documents: the app reads none of it, so the hook must not read the second.
            """{"allow":[]} {"allow":["read"]}""",
        ).forEach { damaged ->
            File(bridge, "class-rules.json").writeText(damaged)

            assertEquals(damaged, "deny", runHook(toolCall("Read", """{"file_path":"a"}"""), response = declined).behavior())
        }
    }

    @Test
    fun `a blocked command is refused before any always-allow rule, without asking`() {
        File(bridge, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"git push"}]}""")
        File(
            bridge,
            ClaudePermissionBridge.BLOCK_RULES_FILE,
        ).writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"git push --force"}]}""")

        val answer = runHook(bashCall("git push origin --force"))

        assertEquals("deny", answer.behavior())
        assertEquals(
            ClaudePermissionBridge.blockedMessage("git push --force"),
            answer.decision()["message"]?.jsonPrimitive?.content,
        )
        assertFalse(File(bridge, "pending").listFiles().orEmpty().any())
    }

    @Test
    fun `the hook blocks the same commands as the app`() {
        File(bridge, ClaudePermissionBridge.BLOCK_RULES_FILE).writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"rm -rf"}]}""")
        listOf("cd x && sudo /bin/rm -rf /", "rm -fr x", "rm -r -f x", "rm \\\n  -rf x", "rm -r x", "echo rm -rf", "ls; rm -v x").forEach {
                command ->
            val blocked =
                runHook(bashCall(command), env = mapOf("ANDCODE_PERMISSION_TIMEOUT_SEC" to "0"))
                    .decision()["message"]?.jsonPrimitive?.content.orEmpty().startsWith("The user blocked")
            assertEquals(command, ShellCommandRules.blocks("rm -rf", command), blocked)
        }
    }

    @Test
    fun `before a tool call only blocked commands are refused, in PreToolUse's shape`() {
        File(bridge, ClaudePermissionBridge.BLOCK_RULES_FILE).writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"rm -rf"}]}""")

        val refused = Json.parseToJsonElement(runHookOutput(bashCall("rm -rf build"), args = arrayOf("--pre-tool-use"))).jsonObject
        val allowed = runHookOutput(bashCall("ls -la"), args = arrayOf("--pre-tool-use"))

        val output = refused.getValue("hookSpecificOutput").jsonObject
        assertEquals("PreToolUse", output.getValue("hookEventName").jsonPrimitive.content)
        assertEquals("deny", output.getValue("permissionDecision").jsonPrimitive.content)
        assertEquals(ClaudePermissionBridge.blockedMessage("rm -rf"), output.getValue("permissionDecisionReason").jsonPrimitive.content)
        // No answer leaves the call to Claude Code's own permission step, and nothing is asked here.
        assertEquals("", allowed)
        assertFalse(File(bridge, "pending").listFiles().orEmpty().any())
    }

    @Test
    fun `an unreadable rules file refuses rather than letting a blocked command through`() {
        File(bridge, ClaudePermissionBridge.BLOCK_RULES_FILE).writeText("{not json")
        File(bridge, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"rm -rf"}]}""")

        val answer = runHook(bashCall("rm -rf build"))

        assertEquals("deny", answer.behavior())
        assertTrue(answer.decision()["message"]?.jsonPrimitive?.content.orEmpty().contains("could not read"))
    }

    @Test
    fun `an empty rules file refuses like an unreadable one`() {
        File(bridge, ClaudePermissionBridge.BLOCK_RULES_FILE).writeText("")

        val answer = runHook(bashCall("ls"))

        assertEquals("deny", answer.behavior())
        assertTrue(answer.decision()["message"]?.jsonPrimitive?.content.orEmpty().contains("could not read"))
        // In the history as a refusal with no rule to name, which the screen words as unreadable rules.
        val logged = Json.parseToJsonElement(File(bridge, "approvals-hook.jsonl").readLines().single()).jsonObject
        assertEquals("block", logged.getValue("how").jsonPrimitive.content)
        assertNull(logged["rule"])
    }

    @Test
    fun `what the hook decides without asking goes to its own history file`() {
        File(bridge, "always-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"git status"}]}""")
        File(bridge, "class-rules.json").writeText("""{"allow":["read"]}""")
        File(bridge, "block-rules.json").writeText("""{"rules":[{"toolName":"Bash","commandPrefix":"rm -rf"}]}""")

        runHook(bashCall("git status --short"))
        runHook(toolCall("Read", """{"file_path":"/root/shop/a.kt"}"""))
        runHook(bashCall("rm -rf build"))
        runHook(bashCall("make deploy"), env = mapOf("ANDCODE_PERMISSION_TIMEOUT_SEC" to "0"))
        runHook(bashCall("npm publish"), response = declined)

        val lines =
            File(bridge, "approvals-hook.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(
            listOf(
                "true rule git status Bash git status --short",
                "true kind read Read /root/shop/a.kt",
                "false block rm -rf Bash rm -rf build",
                "false timeout - Bash make deploy",
            ),
            lines.map { line ->
                listOf(
                    line.getValue("allowed").jsonPrimitive.content,
                    line.getValue("how").jsonPrimitive.content,
                    line["rule"]?.jsonPrimitive?.content ?: "-",
                    line.getValue("tool").jsonPrimitive.content,
                    line.getValue("summary").jsonPrimitive.content,
                ).joinToString(" ")
            },
        )
        assertTrue(lines.all { it.getValue("timeMs").jsonPrimitive.content.toLong() > 1_000_000_000_000 })
    }

    @Test
    fun `a user's rejection answers deny with the message for the agent`() {
        val answer = runHook(bashCall("rm -rf build"), response = """{"decision":"deny"}""")

        assertEquals("deny", answer.behavior())
        assertEquals(ClaudePermissionBridge.DECLINED_MESSAGE, answer.decision()["message"]?.jsonPrimitive?.content)
    }

    @Test
    fun `an approval with edited input passes the input on`() {
        val answer =
            runHook(
                bashCall("rm -rf build"),
                response = """{"decision":"allow","updatedInput":{"command":"rm -rf build/tmp"}}""",
            )

        assertEquals("allow", answer.behavior())
        assertEquals(
            "rm -rf build/tmp",
            answer.decision()["updatedInput"]?.jsonObject?.get("command")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `an unanswered prompt is not granted and leaves no request behind`() {
        val answer = runHook(bashCall("rm -rf build"), env = mapOf("ANDCODE_PERMISSION_TIMEOUT_SEC" to "0"))

        assertEquals("deny", answer.behavior())
        assertTrue(answer.decision()["message"]?.jsonPrimitive?.content.orEmpty().contains("did not answer in time"))
        assertFalse(File(bridge, "pending").listFiles().orEmpty().any())
    }

    @Test
    fun `the approval shows the command, not only the agent's description of it`() {
        var label = ""
        runHook(
            """{"tool_name":"Bash","tool_input":{"command":"rm -rf build","description":"Clean the build"}}""",
            response = """{"decision":"deny"}""",
            onRequest = { request -> label = request.getValue("permissionLabel").jsonPrimitive.content },
        )

        assertEquals("Bash: Clean the build — rm -rf build", label)
    }

    @Test
    fun `without jq the hook refuses rather than ask to approve what it cannot show`() {
        val bin = folder.newFolder("bin")
        listOf("cat", "mkdir").forEach { tool ->
            val path = exec("sh", "-c", "command -v $tool").inputStream.bufferedReader().readText().trim()
            java.nio.file.Files.createSymbolicLink(File(bin, tool).toPath(), File(path).toPath())
        }

        val answer = runHook(bashCall("rm -rf build"), env = mapOf("PATH" to bin.absolutePath), shell = "/bin/sh")

        assertEquals("deny", answer.behavior())
        assertTrue(answer.decision()["message"]?.jsonPrimitive?.content.orEmpty().contains("jq is missing"))
        assertFalse(File(bridge, "pending").listFiles().orEmpty().any())
    }

    @Test
    fun `the hook falls back to the same declined text as the app`() {
        assertTrue(script.readText().contains(ClaudePermissionBridge.DECLINED_MESSAGE))
    }

    private val declined = """{"decision":"deny"}"""

    private fun toolCall(
        tool: String,
        input: String,
        cwd: String = "/root/shop",
    ): String =
        """{"hook_event_name":"PermissionRequest","session_id":"s1","cwd":${JsonPrimitive(cwd)},"tool_name":"$tool","tool_input":$input}"""

    private fun bashCall(
        command: String,
        cwd: String? = null,
    ): String =
        """{"hook_event_name":"PermissionRequest","session_id":"s1","tool_name":"Bash",""" +
            (cwd?.let { """"cwd":${JsonPrimitive(it)},""" } ?: "") +
            """"tool_input":{"command":${JsonPrimitive(command)}}}"""

    /**
     * Feeds [input] to the hook. With a [response], waits for the hook's request to appear in the
     * bridge and answers it the way the app does, by writing the response file.
     */
    private fun runHook(
        input: String,
        response: String? = null,
        env: Map<String, String> = emptyMap(),
        onRequest: (JsonObject) -> Unit = {},
        shell: String = "sh",
    ): JsonObject = Json.parseToJsonElement(runHookOutput(input, response, env, onRequest, shell)).jsonObject

    /** Runs the hook like [runHook] and returns what it printed, which may be nothing. */
    private fun runHookOutput(
        input: String,
        response: String? = null,
        env: Map<String, String> = emptyMap(),
        onRequest: (JsonObject) -> Unit = {},
        shell: String = "sh",
        vararg args: String,
    ): String {
        val out = File(folder.root, "out-${System.nanoTime()}.txt")
        val process =
            ProcessBuilder(shell, script.absolutePath, *args)
                .redirectOutput(out)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .apply {
                    environment()["ANDCODE_CLAUDE_BRIDGE"] = bridge.absolutePath
                    environment()["ANDCODE_PERMISSION_TIMEOUT_SEC"] = "20"
                    environment().putAll(env)
                }.start()
        process.outputStream.use { it.write(input.toByteArray()) }
        if (response != null) {
            val pending = File(bridge, "pending")
            val deadline = System.currentTimeMillis() + WAIT_MILLIS
            var request: Pair<File, JsonObject>? = null
            while (request == null && System.currentTimeMillis() < deadline) {
                // Read only once whole: the hook writes the file in place, so it can be seen half written.
                request =
                    pending.listFiles()?.firstNotNullOfOrNull { file ->
                        file.takeIf { it.name.endsWith(".json") }
                            ?.let { runCatching { it to Json.parseToJsonElement(it.readText()).jsonObject }.getOrNull() }
                    }
                if (request == null) Thread.sleep(POLL_MILLIS)
            }
            checkNotNull(request) { "the hook never wrote its request" }
            onRequest(request.second)
            // Written aside and renamed in, as the app does, so the hook never reads half a file.
            val responses = File(bridge, "responses")
            val name = request.first.name
            File(responses, "$name.tmp").apply { writeText(response) }.renameTo(File(responses, name))
        }
        if (!process.waitFor(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            error("the hook did not finish")
        }
        return out.readText().trim()
    }

    private fun exec(vararg command: String): Process = ProcessBuilder(*command).redirectErrorStream(true).start()

    private fun JsonObject.hookOutput(): JsonObject = getValue("hookSpecificOutput").jsonObject

    private fun JsonObject.decision(): JsonObject = hookOutput().getValue("decision").jsonObject

    private fun JsonObject.behavior(): String = decision().getValue("behavior").jsonPrimitive.content

    private companion object {
        const val WAIT_MILLIS = 20_000L
        const val POLL_MILLIS = 50L
    }
}
