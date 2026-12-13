package com.yugahashimoto.andcode.feature.androidcontrol

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

/** Every executor call fails, so a test notices any device step it did not expect. */
private val unsupported =
    Proxy.newProxyInstance(AndroidControlExecutor::class.java.classLoader, arrayOf(AndroidControlExecutor::class.java)) { _, method, _ ->
        throw UnsupportedOperationException(method.name)
    } as AndroidControlExecutor

class AdbDevToolsTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Answers each adb command with the canned output of the first matching key. */
    private class FakeAdb(
        private val workspace: File,
        private val answers: List<Pair<String, String>>,
        private val keyguardLocked: Boolean = false,
    ) : AndroidControlExecutor by unsupported {
        val commands = mutableListOf<String>()
        var exitCode = 0

        override fun adbToFile(
            adbArgs: String,
            outputGuestPath: String,
            timeoutSeconds: Long,
        ): Int {
            commands += adbArgs
            val output = answers.firstOrNull { (key, _) -> key in adbArgs }?.second.orEmpty()
            File(workspace, outputGuestPath.removePrefix("/workspace/")).apply { parentFile?.mkdirs() }.writeText(output)
            return exitCode
        }

        override fun isKeyguardLocked(): Boolean = keyguardLocked

        override fun ownPackageName(): String = "com.amatsuhara.andcode.debug"

        override fun adbScreenshot(outputGuestPath: String): String = outputGuestPath
    }

    private fun bridge(executor: AndroidControlExecutor): AndroidControlBridge =
        AndroidControlBridge(
            rootfsDir = folder.root,
            workspaceDir = folder.root,
            isEnabled = { true },
            executor = executor,
            clock = { 1_702_290_000_000L },
            sleep = {},
        )

    private fun call(
        bridge: AndroidControlBridge,
        op: String,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val pending = File(bridge.bridgeDir, "pending").apply { mkdirs() }
        File(pending, "req.json").writeText(JSONObject().put("op", op).put("args", args).toString())
        bridge.pollOnce()
        return JSONObject(File(bridge.bridgeDir, "responses/req.json").readText())
    }

    @Test
    fun `open link launches the uri and reports a crash after the launch`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "am start" to "Status: ok\nActivity: com.example.app/.ItemActivity\nTotalTime: 300\n",
                    "pidof" to
                        "\nANDCODE_SPLIT\n" +
                        "1702289000.000  10  10 E AndroidRuntime: FATAL EXCEPTION: main\n" +
                        "1702289000.000  10  10 E AndroidRuntime: Process: com.example.app, PID: 10\n" +
                        "1702289000.000  10  10 E AndroidRuntime: java.lang.Error: old crash\n" +
                        "1702290001.000  11  11 E AndroidRuntime: FATAL EXCEPTION: main\n" +
                        "1702290001.000  11  11 E AndroidRuntime: Process: com.example.app, PID: 11\n" +
                        "1702290001.000  11  11 E AndroidRuntime: java.lang.NullPointerException: item\n",
                ),
            )

        val response = call(bridge(adb), "adbOpenLink", JSONObject().put("uri", "myapp://item/42?ref=a&b=c"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals("ok", data.getString("status"))
        assertEquals("com.example.app", data.getString("package"))
        assertFalse(data.getBoolean("running"))
        assertTrue(data.getBoolean("crashed"))
        val crashes = data.getJSONArray("crashes")
        assertEquals(1, crashes.length())
        assertEquals("java.lang.NullPointerException: item", crashes.getJSONObject(0).getString("summary"))
        assertEquals(
            "shell 'am start -W -a android.intent.action.VIEW -d \"myapp://item/42?ref=a&b=c\"'",
            adb.commands.first(),
        )
        assertTrue(File(folder.root, AdbDevTools.TMP_DIR).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `open link delivered to top instance still runs the crash check`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "am start" to
                        "Starting: Intent { act=android.intent.action.VIEW dat=myapp://item/42 }\n" +
                        "Error: Activity not started, intent has been delivered to currently running top-most instance.\n" +
                        "Status: ok\nActivity: com.example.app/.ItemActivity\nTotalTime: 18\n",
                    "pidof" to "4321\nANDCODE_SPLIT\n",
                ),
            )

        val response = call(bridge(adb), "adbOpenLink", JSONObject().put("uri", "myapp://item/42"))

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals("ok", data.getString("status"))
        assertTrue(data.getBoolean("deliveredToTop"))
        assertTrue(data.getBoolean("running"))
        assertFalse(data.getBoolean("crashed"))
        assertEquals(2, adb.commands.size)
    }

    @Test
    fun `open link refuses values that could break out of the shell`() {
        val adb = FakeAdb(folder.root, emptyList())
        val bridge = bridge(adb)
        for (uri in listOf("myapp://x'; reboot", "myapp://\$(id)", "myapp://a b", "not a uri", "myapp://`id`")) {
            val response = call(bridge, "adbOpenLink", JSONObject().put("uri", uri))
            assertFalse(uri, response.getBoolean("ok"))
        }
        assertFalse(call(bridge, "adbOpenLink", JSONObject().put("activity", "com.x/.A;id")).getBoolean("ok"))
        assertTrue(adb.commands.isEmpty())
    }

    @Test
    fun `run tests finds the runner, parses the result and keeps the raw output`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "pm list instrumentation" to
                        "instrumentation:com.other.test/androidx.test.runner.AndroidJUnitRunner (target=com.other)\n" +
                        "instrumentation:com.example.app.test/androidx.test.runner.AndroidJUnitRunner (target=com.example.app)\n",
                    "am instrument" to AdbOutputParsersTest.FAILED_RUN,
                ),
            )

        val args = JSONObject().put("target", "com.example.app").put("testClass", "com.example.CartTest#totalIncludesTax")
        val response = call(bridge(adb), "adbRunTests", args)

        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals("failed", data.getString("outcome"))
        assertEquals("com.example.app.test/androidx.test.runner.AndroidJUnitRunner", data.getString("runner"))
        assertEquals(
            "shell 'am instrument -w -r -e class com.example.CartTest#totalIncludesTax " +
                "com.example.app.test/androidx.test.runner.AndroidJUnitRunner'",
            adb.commands.last(),
        )
        val raw = File(folder.root, data.getString("rawOutput").removePrefix("/workspace/"))
        assertTrue(raw.readText().contains("INSTRUMENTATION_CODE"))
    }

    @Test
    fun `run tests without an installed test apk says how to get one`() {
        val adb = FakeAdb(folder.root, listOf("pm list instrumentation" to ""))
        val response = call(bridge(adb), "adbRunTests", JSONObject().put("target", "com.example.app"))
        assertFalse(response.getBoolean("ok"))
        assertTrue(response.getString("error").contains("assembleDebugAndroidTest"))
    }

    @Test
    fun `clear app data only touches debuggable apps`() {
        val debuggable =
            FakeAdb(
                folder.root,
                listOf("pm path" to "package:/data/app/base.apk\nANDCODE_DEBUGGABLE\n", "pm clear" to "Success\n"),
            )
        val ok = call(bridge(debuggable), "adbClearAppData", JSONObject().put("packageName", "com.example.app"))
        assertTrue(ok.toString(), ok.getBoolean("ok"))
        assertEquals("shell 'pm clear com.example.app'", debuggable.commands.last())

        val release =
            FakeAdb(folder.root, listOf("pm path" to "package:/data/app/base.apk\n    pkgFlags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]\n"))
        val refused = call(bridge(release), "adbClearAppData", JSONObject().put("packageName", "com.whatsapp"))
        assertFalse(refused.getBoolean("ok"))
        assertTrue(release.commands.none { "pm clear" in it })

        val own = FakeAdb(folder.root, emptyList())
        val ownArgs = JSONObject().put("packageName", "com.amatsuhara.andcode.debug")
        assertFalse(call(bridge(own), "adbClearAppData", ownArgs).getBoolean("ok"))
        assertTrue(own.commands.isEmpty())
    }

    @Test
    fun `ui dump returns the compact tree and refuses the lock screen`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf("uiautomator dump" to "UI hierchary dumped to: x.xml\nANDCODE_SPLIT\n${AdbOutputParsersTest.UI_DUMP}"),
            )
        val response = call(bridge(adb), "adbUiDump", JSONObject().put("screenshot", true))
        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals("com.example.app", data.getJSONObject("snapshot").getString("packageName"))
        assertTrue(data.getString("screenshot").endsWith(".png"))

        val locked = FakeAdb(folder.root, emptyList(), keyguardLocked = true)
        assertFalse(call(bridge(locked), "adbUiDump").getBoolean("ok"))
        assertTrue(locked.commands.isEmpty())
    }

    @Test
    fun `app logs returns crashes and the app's own lines`() {
        val adb =
            FakeAdb(
                folder.root,
                listOf(
                    "pidof" to
                        "4321\nANDCODE_SPLIT\n" +
                        "1702290000.123  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main\n" +
                        "1702290000.123  4321  4321 E AndroidRuntime: Process: com.example.app, PID: 4321\n" +
                        "1702290000.123  4321  4321 E AndroidRuntime: java.lang.Error: boom\n" +
                        "ANDCODE_SPLIT\n\nANDCODE_SPLIT\n12-11 10:00:00.000  4321  4321 I Cart: loaded 3 items\n",
                ),
            )
        val response = call(bridge(adb), "adbAppLogs", JSONObject().put("packageName", "com.example.app"))
        assertTrue(response.toString(), response.getBoolean("ok"))
        val data = response.getJSONObject("data")
        assertEquals(4321, data.getInt("pid"))
        assertEquals("java.lang.Error: boom", data.getJSONArray("crashes").getJSONObject(0).getString("summary"))
        assertTrue(data.getString("log").contains("loaded 3 items"))
        assertTrue(adb.commands.single().contains("--pid=\${P%% *}"))
    }
}
