package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The Android, settings and schedule servers each answer one tool where they used to list several. This runs
 * each script under the host's python3 with its file bridge moved into a temporary folder, answers every request
 * with the operation the app was asked for, and checks that each way of calling a merged tool still reaches the
 * same app operation as before, and that the old names still answer without being listed. Skipped where python3
 * is missing.
 */
class MergedBridgeToolsScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        assumeTrue("needs python3", starts("python3", "-c", "pass"))
    }

    @Test
    fun `android lists the merged tools and routes each action to the app operation it had`() {
        val names = listed("andcode-android-mcp.py")
        // 14 merged and kept tools, the 5 on-device test tools from #200, and the app perf, startup and
        // database tools.
        assertEquals(22, names.size)
        listOf("android_status", "android_clipboard", "android_ui_action", "android_notification_act").forEach {
            assertTrue(it, it in names)
        }
        listOf("android_device_info", "android_ui_tap", "android_clipboard_set", "android_notification_dismiss").forEach {
            assertFalse(it, it in names)
        }

        val replies =
            calls(
                "andcode-android-mcp.py",
                "android_clipboard" to """{}""",
                "android_clipboard" to """{"text": "hi", "label": "note"}""",
                "android_ui_action" to """{"action": "tap", "text": "OK"}""",
                "android_ui_action" to """{"action": "swipe", "startX": 1, "startY": 2, "endX": 3, "endY": 4}""",
                "android_ui_action" to """{"action": "type", "text": "abc", "resourceId": "field"}""",
                "android_ui_action" to """{"action": "back"}""",
                "android_notification_act" to """{"key": "k", "action": "reply", "text": "yo"}""",
                "android_notification_act" to """{"key": "k", "action": "dismiss"}""",
                "android_ui_tap" to """{"x": 5, "y": 6}""",
                "android_device_info" to """{}""",
            )
        assertEquals(
            listOf(
                "clipboardGet",
                "clipboardSet",
                "uiTap",
                "uiSwipe",
                "uiInputText",
                "uiGlobalAction",
                "replyNotification",
                "dismissNotification",
                "uiTap",
                "deviceInfo",
            ),
            replies.map { JSONObject(it).getString("op") },
        )
        assertEquals("""{"text":"hi","label":"note"}""", JSONObject(replies[1]).getJSONObject("args").toString())
        assertEquals("back", JSONObject(replies[5]).getJSONObject("args").getString("action"))

        val status = JSONObject(calls("andcode-android-mcp.py", "android_status" to "{}").single())
        assertEquals("capabilitiesStatus", status.getJSONObject("capabilities").getString("op"))
        assertEquals("deviceInfo", status.getJSONObject("device").getString("op"))
    }

    @Test
    fun `android refuses an unknown action or a missing text instead of guessing`() {
        val replies =
            results(
                "andcode-android-mcp.py",
                "android_ui_action" to """{"action": "fly"}""",
                "android_ui_action" to """{"action": "type"}""",
                "android_notification_act" to """{"key": "k", "action": "reply"}""",
            )
        replies.forEach { assertTrue(it.toString(), it.getBoolean("isError")) }
    }

    @Test
    fun `settings_list and settings_set cover get, set many, reset and list edits`() {
        assertEquals(
            listOf("settings_list", "settings_set", "mcp_servers_list", "mcp_server_add", "mcp_server_remove"),
            listed("andcode-settings-mcp.py"),
        )
        val replies =
            calls(
                "andcode-settings-mcp.py",
                "settings_list" to """{"category": "runtime"}""",
                "settings_list" to """{"key": "theme"}""",
                "settings_set" to """{"key": "theme", "value": "dark"}""",
                "settings_set" to """{"values": {"theme": "dark"}}""",
                "settings_set" to """{"key": "theme", "reset": true}""",
                "settings_set" to """{"key": "hiddenModels", "add": ["x"]}""",
                "settings_get" to """{"key": "theme"}""",
                "settings_reset" to """{"key": "theme"}""",
            )
        assertEquals(
            listOf("list", "get", "set", "setMany", "reset", "updateList", "get", "reset"),
            replies.map { JSONObject(it).getString("op") },
        )

        val mixed = results("andcode-settings-mcp.py", "settings_set" to """{"values": {"a": 1}, "key": "b"}""").single()
        assertTrue(mixed.toString(), mixed.getBoolean("isError"))
    }

    @Test
    fun `schedule_list and schedule_update cover get, runs and turning a schedule on or off`() {
        assertEquals(
            listOf("schedule_list", "schedule_create", "schedule_update", "schedule_delete", "schedule_run_now"),
            listed("andcode-schedule-mcp.py"),
        )
        val replies =
            calls(
                "andcode-schedule-mcp.py",
                "schedule_list" to """{}""",
                "schedule_list" to """{"scheduleId": "s1"}""",
                "schedule_list" to """{"runs": true, "scheduleId": "s1"}""",
                "schedule_update" to """{"scheduleId": "s1", "enabled": false}""",
                "schedule_update" to """{"scheduleId": "s1", "enabled": true, "name": "n"}""",
                "schedule_set_enabled" to """{"scheduleId": "s1", "enabled": true}""",
                "schedule_runs" to """{}""",
            )
        assertEquals(
            listOf("list", "get", "runs", "setEnabled", "update", "setEnabled", "runs"),
            replies.map { JSONObject(it).getString("op") },
        )
    }

    @Test
    fun `the browser lists status but still answers browser_info`() {
        val names = listed("andcode-browser-mcp.py")
        assertTrue("browser_status" in names)
        assertFalse("browser_info" in names)
    }

    private fun listed(name: String): List<String> {
        val tools =
            serve(name, INITIALIZE, """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")[1]
                .getJSONObject("result")
                .getJSONArray("tools")
        return (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
    }

    /** The text of each reply, failing on a tool error. */
    private fun calls(
        name: String,
        vararg calls: Pair<String, String>,
    ): List<String> =
        results(name, *calls).map {
            assertFalse(it.toString(), it.optBoolean("isError"))
            it.getJSONArray("content").getJSONObject(0).getString("text")
        }

    private fun results(
        name: String,
        vararg calls: Pair<String, String>,
    ): List<JSONObject> {
        val requests =
            calls.mapIndexed { index, (tool, arguments) ->
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", index + 2)
                    .put("method", "tools/call")
                    .put("params", JSONObject().put("name", tool).put("arguments", JSONObject(arguments)))
                    .toString()
            }
        return serve(name, INITIALIZE, *requests.toTypedArray()).drop(1).map { it.getJSONObject("result") }
    }

    /**
     * Feeds [requests] to a copy of the script whose bridge folder is in [folder], answering every request with the
     * operation and arguments it asked for, and returns the server's replies.
     */
    private fun serve(
        name: String,
        vararg requests: String,
    ): List<JSONObject> {
        val bridges = folder.newFolder()
        val copies = folder.newFolder()
        // The bridge folders come from the shared module beside the script; its copy puts them in [bridges].
        val module = scripts.resolve("andcode_bridge.py").readText()
        val movedModule = module.replace("ROOT = Path(\"/root/.local/share/and-code\")", "ROOT = Path(\"${bridges.absolutePath}\")")
        check(movedModule != module) { "no bridge root found in andcode_bridge.py" }
        File(copies, "andcode_bridge.py").writeText(movedModule)
        val source = scripts.resolve(name).readText()
        // Only the browser has no file bridge; any other script must reach the app through the module.
        check(name == "andcode-browser-mcp.py" || source.contains("andcode_bridge.bridge_dir(")) { "no bridge folder found in $name" }
        val copy = File(copies, name).apply { writeText(source) }
        val input = folder.newFile().apply { writeText(requests.joinToString("\n", postfix = "\n")) }
        val process = ProcessBuilder("python3", "-I", "-B", copy.absolutePath).redirectInput(input).start()
        val app =
            thread(isDaemon = true) {
                while (process.isAlive) {
                    val pending = bridges.walkTopDown().filter { it.parentFile?.name == "pending" && it.name.endsWith(".json") }
                    pending.toList().forEach { request ->
                        val body = JSONObject(request.readText())
                        request.delete()
                        val reply = File(request.parentFile.parentFile, "responses/${request.name}")
                        reply.parentFile.mkdirs()
                        val data = JSONObject().put("op", body.getString("op")).put("args", body.getJSONObject("args"))
                        val written = File(reply.path + ".tmp")
                        written.writeText(JSONObject().put("ok", true).put("data", data).toString())
                        written.renameTo(reply)
                    }
                    Thread.sleep(20)
                }
            }
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        app.join(1_000)
        return output.lines().filter(String::isNotBlank).map(::JSONObject)
    }

    private fun starts(vararg command: String): Boolean =
        runCatching {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)

    private companion object {
        const val INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""

        val scripts: File = listOf("src/main/assets/scripts", "app/src/main/assets/scripts").map(::File).first { it.isDirectory }
    }
}
