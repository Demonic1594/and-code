package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.feature.access.FilesAccessBridge
import com.yugahashimoto.andcode.feature.access.NativeAccessPolicy
import com.yugahashimoto.andcode.feature.androidcontrol.AdbAppDatabaseTools
import com.yugahashimoto.andcode.feature.androidcontrol.AndroidControlBridge
import com.yugahashimoto.andcode.feature.browser.AgentActivity
import com.yugahashimoto.andcode.feature.browser.BROWSER_COMMAND_PATH
import com.yugahashimoto.andcode.feature.browser.BROWSER_STATE_PATH
import com.yugahashimoto.andcode.feature.browser.BROWSER_STATUS_PATH
import com.yugahashimoto.andcode.feature.browser.HiddenPageMarker
import com.yugahashimoto.andcode.feature.schedule.ScheduleBridge
import com.yugahashimoto.andcode.feature.settings.AgentSettingsBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The guest's Python scripts copy some values from the app ("keep in step with ..."): where a bridge's
 * files live, how long a request waits, a marker the app looks for. Nothing ties the copies together
 * at build time, so this test reads each script's top-level `NAME = value` lines and fails as soon as
 * one side changes without the other. It needs no python3.
 */
class MirroredScriptConstantsTest {
    @Test
    fun `each file bridge sits where the app polls it`() {
        mapOf(
            "andcode-run-mcp.py" to RunBridge.BRIDGE_RELATIVE_PATH,
            "andcode-run.py" to RunBridge.BRIDGE_RELATIVE_PATH,
            "andcode-android-mcp.py" to AndroidControlBridge.BRIDGE_RELATIVE_PATH,
            "andcode-schedule-mcp.py" to ScheduleBridge.BRIDGE_RELATIVE_PATH,
            "andcode-settings-mcp.py" to AgentSettingsBridge.BRIDGE_RELATIVE_PATH,
        ).forEach { (script, relative) ->
            val name = BRIDGE_DIR.matchEntire(rawValue(script, "BRIDGE_ROOT"))?.groupValues?.get(2) ?: error("$script: BRIDGE_ROOT")
            assertEquals(script, "/$relative", "${constant(BRIDGE_MODULE, "ROOT")}/$name-bridge")
        }
        assertEquals(AgentBridgeRoot.GUEST_ROOT, constant(BRIDGE_MODULE, "ROOT"))
        assertEquals("/${AgentBridgeRoot.RELATIVE_ROOT}", AgentBridgeRoot.GUEST_ROOT)
    }

    @Test
    fun `the Android tools read database copies where the app writes them`() {
        assertEquals(
            "Path(\"/workspace/${AdbAppDatabaseTools.DATABASES_DIR}\")",
            rawValue("andcode-android-mcp.py", "DB_SNAPSHOT_ROOT"),
        )
        assertEquals("/workspace/${AndroidControlBridge.WORKSPACE_RELATIVE_PATH}/screenshots", AndroidControlBridge.SCREENSHOT_GUEST_DIR)
    }

    @Test
    fun `the files server asks where the app answers, and knows AndCode's own folders`() {
        val script = "andcode-files-access.py"
        assertTrue(source(script).contains("bridge.bridge_dir(\"files\")"))
        assertEquals("${AgentBridgeRoot.RELATIVE_ROOT}/files-bridge", FilesAccessBridge.BRIDGE_RELATIVE_PATH)
        assertEquals(FilesAccessBridge.MAX_PATHS.toString(), constant(script, "MAX_PATHS"))
        val waits = millis(script, "TIMEOUT_S")
        assertTrue(FilesAccessBridge.REQUEST_EXPIRES_AFTER_MILLIS in (waits + 1)..(waits + 10_000))
        assertEquals(NativeAccessPolicy.WORKSPACE, constant(script, "WORKSPACE"))
        assertEquals(NativeAccessPolicy.OWN_FOLDERS, QUOTED.findAll(rawValue(script, "OWN")).map { it.groupValues[1] }.toList())
    }

    @Test
    fun `the files server finds the syntax trees where the app unpacks them`() {
        assertEquals(GuestSearchTools.SYNTAX_TREES_HOME, constant("andcode-files-syntax.py", "BUNDLE"))
    }

    @Test
    fun `the bridge module names the chat the way the app reads it`() {
        assertEquals(BridgeChat.SESSION_ENV, constant(BRIDGE_MODULE, "SESSION_ENV"))
        assertEquals(BridgeChat.AGENT_ENV, constant(BRIDGE_MODULE, "AGENT_ENV"))
        assertEquals(BridgeChat.MAX_LENGTH.toString(), constant(BRIDGE_MODULE, "MAX_CHAT_LENGTH"))
        assertTrue(source(BRIDGE_MODULE).contains("payload[\"${BridgeChat.KEY}\"] = chat"))
    }

    @Test
    fun `the app keeps a request just past the time the guest waits for its answer`() {
        mapOf(
            "andcode-run-mcp.py" to RunBridge.REQUEST_EXPIRES_AFTER_MILLIS,
            "andcode-run.py" to RunBridge.REQUEST_EXPIRES_AFTER_MILLIS,
            "andcode-android-mcp.py" to AndroidControlBridge.REQUEST_EXPIRES_AFTER_MILLIS,
            "andcode-schedule-mcp.py" to ScheduleBridge.REQUEST_EXPIRES_AFTER_MILLIS,
            "andcode-settings-mcp.py" to AgentSettingsBridge.REQUEST_EXPIRES_AFTER_MILLIS,
        ).forEach { (script, expiresAfter) ->
            val waits = millis(script, "RESPONSE_TIMEOUT_S")
            // Longer, or the app drops a request the guest still waits on; not much longer, or a
            // request the guest gave up on can still run minutes later.
            assertTrue("$script waits ${waits}ms, the app keeps requests ${expiresAfter}ms", expiresAfter in (waits + 1)..(waits + 10_000))
        }
    }

    @Test
    fun `the browser server uses the app's command files and markers`() {
        val script = "andcode-browser-mcp.py"
        assertEquals("/$BROWSER_COMMAND_PATH", constant(script, "COMMAND_FILE"))
        assertEquals("/$BROWSER_STATUS_PATH", constant(script, "STATUS_FILE"))
        assertEquals("/$BROWSER_STATE_PATH", constant(script, "STATE_FILE"))
        assertEquals(HiddenPageMarker.url(""), constant(script, "HIDDEN_MARKER_PREFIX"))
        assertEquals(AgentActivity.MARKER, constant(script, "AGENT_ACTIVITY_MARKER"))
    }

    @Test
    fun `the chat server's tool is the one the app watches for`() {
        assertEquals(AgentMessages.TOOL_NAME, constant("andcode-chat-mcp.py", "TOOL_NAME"))
    }

    @Test
    fun `each agent waits longer for a tool than the server's own longest wait`() {
        val run = "andcode-run-mcp.py"
        listOf(millis(run, "MAX_WAIT_S"), millis(run, "MAX_SHELL_TIMEOUT_S")).forEach {
            assertTrue("run waits ${it}ms", LocalRuntimeInstaller.RUN_MCP_TIMEOUT_MILLIS > it)
        }
        assertTrue(LocalRuntimeInstaller.FILES_MCP_TIMEOUT_MILLIS > millis("andcode-files-mcp.py", "COMMAND_TIMEOUT_S"))
        mapOf(
            "andcode-android-mcp.py" to LocalRuntimeInstaller.ANDROID_MCP_TIMEOUT_MILLIS,
            "andcode-schedule-mcp.py" to LocalRuntimeInstaller.SCHEDULE_MCP_TIMEOUT_MILLIS,
            "andcode-settings-mcp.py" to LocalRuntimeInstaller.SETTINGS_MCP_TIMEOUT_MILLIS,
        ).forEach { (script, clientTimeout) ->
            assertTrue(script, clientTimeout > millis(script, "RESPONSE_TIMEOUT_S"))
        }
    }

    private fun millis(
        script: String,
        name: String,
    ): Long = (constant(script, name).toDouble() * 1000).toLong()

    /** The value of a top-level `NAME = ...` line: a number, a string, or `Path("...")`'s string. */
    private fun constant(
        script: String,
        name: String,
    ): String {
        val value = rawValue(script, name)
        STRING.matchEntire(value)?.let { return it.groupValues[2] }
        PATH.matchEntire(value)?.let { return it.groupValues[2] }
        check(NUMBER.matches(value)) { "$script: $name = $value is not a plain literal" }
        return value.replace("_", "")
    }

    private fun rawValue(
        script: String,
        name: String,
    ): String {
        val line =
            source(script).lineSequence().firstOrNull { it.startsWith("$name = ") }
                ?: error("$script has no top-level $name")
        return line.substringAfter("= ").substringBefore("  #").trim()
    }

    private fun source(script: String): String =
        listOf("src/main/assets/scripts/$script", "app/src/main/assets/scripts/$script")
            .map(::File)
            .first(File::isFile)
            .readText()

    private companion object {
        val STRING = Regex("""(["'])(.*)\1""")
        val PATH = Regex("""Path\((["'])(.*)\1\)""")
        val QUOTED = Regex("""\"([^\"]*)\"""")
        val NUMBER = Regex("""\d[\d_]*(\.\d+)?""")
        val BRIDGE_DIR = Regex("""andcode_bridge\.bridge_dir\((["'])([a-z]+)\1\)""")
        const val BRIDGE_MODULE = "andcode_bridge.py"
    }
}
