package com.yugahashimoto.andcode.feature.androidcontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbOutputParsersTest {
    @Test
    fun `instrumentation run with a failure and an ignored test is summarized`() {
        val run = InstrumentationOutputParser.parse(FAILED_RUN)
        val summary = InstrumentationOutputParser.summarize(run)

        assertEquals("failed", summary.getString("outcome"))
        assertEquals(3, summary.getInt("ran"))
        assertEquals(1, summary.getInt("passed"))
        assertEquals(1, summary.getInt("failed"))
        assertEquals(1, summary.getInt("ignored"))
        assertEquals(3, summary.getInt("expected"))
        assertEquals("1.234", summary.getString("timeSeconds"))
        val failure = summary.getJSONArray("failures").getJSONObject(0)
        assertEquals("com.example.CartTest#totalIncludesTax", failure.getString("test"))
        assertTrue(failure.getString("stack").startsWith("java.lang.AssertionError: expected:<110> but was:<100>"))
        assertTrue(failure.getString("stack").contains("at com.example.CartTest.totalIncludesTax(CartTest.kt:21)"))
    }

    @Test
    fun `instrumentation run that passes reports passed`() {
        val output =
            """
            INSTRUMENTATION_STATUS: class=com.example.A
            INSTRUMENTATION_STATUS: numtests=1
            INSTRUMENTATION_STATUS: test=one
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_STATUS: class=com.example.A
            INSTRUMENTATION_STATUS: numtests=1
            INSTRUMENTATION_STATUS: test=one
            INSTRUMENTATION_STATUS_CODE: 0
            INSTRUMENTATION_RESULT: stream=

            Time: 0.5

            OK (1 test)


            INSTRUMENTATION_CODE: -1
            """.trimIndent()

        val summary = InstrumentationOutputParser.summarize(InstrumentationOutputParser.parse(output))

        assertEquals("passed", summary.getString("outcome"))
        assertEquals(1, summary.getInt("passed"))
        assertFalse(summary.has("failures"))
    }

    @Test
    fun `instrumentation run cut short by a crash names the running test`() {
        val output =
            """
            INSTRUMENTATION_STATUS: class=com.example.A
            INSTRUMENTATION_STATUS: numtests=2
            INSTRUMENTATION_STATUS: test=first
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_RESULT: shortMsg=Process crashed.
            INSTRUMENTATION_CODE: 0
            """.trimIndent()

        val run = InstrumentationOutputParser.parse(output)
        val summary = InstrumentationOutputParser.summarize(run)

        assertEquals("com.example.A" to "first", run.unfinished)
        assertEquals("incomplete", summary.getString("outcome"))
        assertEquals("com.example.A#first", summary.getString("crashedDuring"))
        assertEquals("Process crashed.", summary.getString("runStopped"))
    }

    @Test
    fun `missing runner is an error`() {
        val runner = "com.example.test/androidx.test.runner.AndroidJUnitRunner"
        val output =
            """
            INSTRUMENTATION_STATUS: id=ActivityManagerService
            INSTRUMENTATION_STATUS: Error=Unable to find instrumentation info for: ComponentInfo{$runner}
            INSTRUMENTATION_STATUS_CODE: -1
            android.util.AndroidException: INSTRUMENTATION_FAILED: $runner
            """.trimIndent()

        val summary = InstrumentationOutputParser.summarize(InstrumentationOutputParser.parse(output))

        assertEquals("error", summary.getString("outcome"))
        assertTrue(summary.getString("error").startsWith("Unable to find instrumentation info"))
    }

    @Test
    fun `uiautomator dump becomes a redacted compact snapshot`() {
        val windows = UiAutomatorDumpParser.parse(UI_DUMP)
        val root = UiAutomatorDumpParser.rootFor(windows, packageName = null)
        val snapshot = AndroidUiTreeSerializer.serialize(root)

        assertEquals("com.example.app", snapshot.getString("packageName"))
        val elements = snapshot.getJSONArray("elements")
        val texts = (0 until elements.length()).map { elements.getJSONObject(it).optString("text") }
        assertTrue("Tom & Jerry's <shop>" in texts)
        assertTrue(AndroidUiTreeSerializer.REDACTED_TEXT in texts)
        assertFalse("hunter2" in texts)
        assertFalse("12:30" in texts)
        val button = (0 until elements.length()).map(elements::getJSONObject).first { it.optString("text") == "Buy" }
        assertEquals("com.example.app:id/buy", button.getString("id"))
        assertEquals(listOf(40, 900, 1040, 1020), (0 until 4).map { button.getJSONArray("bounds").getInt(it) })
        assertTrue(button.getBoolean("clickable"))
        val field = (0 until elements.length()).map(elements::getJSONObject).first { it.optBoolean("password") }
        assertTrue(field.getBoolean("editable"))
    }

    @Test
    fun `uiautomator dump filtered to a package that is not on screen fails with what is`() {
        val windows = UiAutomatorDumpParser.parse(UI_DUMP)
        val error = assertThrows(IllegalArgumentException::class.java) { UiAutomatorDumpParser.rootFor(windows, "com.other") }
        assertTrue(error.message!!.contains("com.example.app"))
    }

    @Test
    fun `uiautomator dump of a password manager is refused`() {
        val xml =
            """<hierarchy rotation="0"><node class="android.widget.FrameLayout" package="com.x8bit.bitwarden" """ +
                """bounds="[0,0][10,10]"/></hierarchy>"""
        val root = UiAutomatorDumpParser.rootFor(UiAutomatorDumpParser.parse(xml), null)
        assertThrows(IllegalArgumentException::class.java) { AndroidUiTreeSerializer.serialize(root) }
    }

    @Test
    fun `empty uiautomator output is an error`() {
        assertThrows(IllegalArgumentException::class.java) { UiAutomatorDumpParser.parse("ERROR: could not get idle state.") }
    }

    @Test
    fun `crash buffer yields java native and anr reports for the package only`() {
        val crashes = AdbLogParsers.crashes(CRASH_LOG, "com.example.app")

        assertEquals(listOf("java", "native", "anr"), crashes.map(AppCrash::type))
        val java = crashes[0]
        assertEquals(4321, java.pid)
        assertEquals(1_702_290_000_123L, java.timeMillis)
        assertEquals("java.lang.IllegalStateException: cart is empty", java.summary)
        assertTrue(java.details.contains("at com.example.app.CartActivity.onCreate(CartActivity.kt:12)"))
        assertEquals("com.example.app:sync", crashes[1].processName)
        assertTrue(crashes[1].summary.startsWith("signal 11 (SIGSEGV)"))
        assertEquals("Reason: Input dispatching timed out", crashes[2].summary)
    }

    @Test
    fun `am start output is read`() {
        val ok =
            AdbLogParsers.amStartResult(
                """
                Starting: Intent { act=android.intent.action.VIEW dat=myapp://item/42 pkg=com.example.app }
                Status: ok
                LaunchState: COLD
                Activity: com.example.app/.ItemActivity
                TotalTime: 523
                WaitTime: 530
                Complete
                """.trimIndent(),
            )
        assertEquals("ok", ok.getString("status"))
        assertEquals("com.example.app/.ItemActivity", ok.getString("activity"))
        assertEquals(523L, ok.getLong("totalTimeMs"))

        val error =
            AdbLogParsers.amStartResult(
                "Starting: Intent { act=android.intent.action.VIEW dat=nope://x }\n" +
                    "Error: Activity not started, unable to resolve Intent { act=android.intent.action.VIEW dat=nope://x flg=0x10000000 }",
            )
        assertEquals("error", error.getString("status"))
        assertNull(error.optString("activity").ifEmpty { null })

        val deliveredToTop =
            AdbLogParsers.amStartResult(
                """
                Starting: Intent { act=android.intent.action.VIEW dat=myapp://item/99 pkg=com.example.app }
                Error: Activity not started, intent has been delivered to currently running top-most instance.
                Status: ok
                Activity: com.example.app/.ItemActivity
                TotalTime: 42
                Complete
                """.trimIndent(),
            )
        assertEquals("ok", deliveredToTop.getString("status"))
        assertTrue(deliveredToTop.getBoolean("deliveredToTop"))
        assertEquals("com.example.app/.ItemActivity", deliveredToTop.getString("activity"))
        assertEquals(42L, deliveredToTop.getLong("totalTimeMs"))
    }

    companion object {
        val FAILED_RUN =
            """
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=1
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stream=
            com.example.CartTest:
            INSTRUMENTATION_STATUS: test=addsItem
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=1
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stream=.
            INSTRUMENTATION_STATUS: test=addsItem
            INSTRUMENTATION_STATUS_CODE: 0
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=2
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stream=
            INSTRUMENTATION_STATUS: test=totalIncludesTax
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=2
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: expected:<110> but was:<100>
            	at org.junit.Assert.fail(Assert.java:89)
            	at com.example.CartTest.totalIncludesTax(CartTest.kt:21)

            INSTRUMENTATION_STATUS: stream=
            Error in totalIncludesTax(com.example.CartTest):
            java.lang.AssertionError: expected:<110> but was:<100>

            INSTRUMENTATION_STATUS: test=totalIncludesTax
            INSTRUMENTATION_STATUS_CODE: -2
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=3
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stream=
            INSTRUMENTATION_STATUS: test=slowCheckout
            INSTRUMENTATION_STATUS_CODE: 1
            INSTRUMENTATION_STATUS: class=com.example.CartTest
            INSTRUMENTATION_STATUS: current=3
            INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
            INSTRUMENTATION_STATUS: numtests=3
            INSTRUMENTATION_STATUS: stream=
            INSTRUMENTATION_STATUS: test=slowCheckout
            INSTRUMENTATION_STATUS_CODE: -3
            INSTRUMENTATION_RESULT: stream=

            Time: 1.234
            There was 1 failure:
            1) totalIncludesTax(com.example.CartTest)
            java.lang.AssertionError: expected:<110> but was:<100>

            FAILURES!!!
            Tests run: 2,  Failures: 1


            INSTRUMENTATION_CODE: -1
            """.trimIndent()

        const val UI_DUMP =
            """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0">""" +
                """<node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.android.systemui" """ +
                """content-desc="" clickable="false" bounds="[0,0][1080,80]"><node index="0" text="12:30" resource-id="" """ +
                """class="android.widget.TextView" package="com.android.systemui" content-desc="" clickable="false" """ +
                """bounds="[10,0][100,80]" /></node>""" +
                """<node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example.app" """ +
                """content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" """ +
                """focused="false" scrollable="false" long-clickable="false" password="false" selected="false" """ +
                """bounds="[0,80][1080,2400]">""" +
                """<node index="0" text="Tom &amp; Jerry&apos;s &lt;shop&gt;" resource-id="com.example.app:id/title" """ +
                """class="android.widget.TextView" package="com.example.app" content-desc="" clickable="false" """ +
                """bounds="[40,120][1040,200]" />""" +
                """<node index="1" text="hunter2" resource-id="com.example.app:id/pin" class="android.widget.EditText" """ +
                """package="com.example.app" content-desc="" clickable="true" focused="true" password="true" """ +
                """bounds="[40,300][1040,400]" />""" +
                """<node index="2" text="Buy" resource-id="com.example.app:id/buy" class="android.widget.Button" """ +
                """package="com.example.app" content-desc="" clickable="true" password="false" bounds="[40,900][1040,1020]" />""" +
                """</node></hierarchy>"""

        val CRASH_LOG =
            """
            --------- beginning of crash
            1702290000.123  4321  4321 E AndroidRuntime: FATAL EXCEPTION: main
            1702290000.123  4321  4321 E AndroidRuntime: Process: com.example.app, PID: 4321
            1702290000.123  5555  5555 E AndroidRuntime: FATAL EXCEPTION: main
            1702290000.123  4321  4321 E AndroidRuntime: java.lang.IllegalStateException: cart is empty
            1702290000.123  5555  5555 E AndroidRuntime: Process: com.other.app, PID: 5555
            1702290000.124  4321  4321 E AndroidRuntime: 	at com.example.app.CartActivity.onCreate(CartActivity.kt:12)
            1702290005.000  6000  6000 F DEBUG   : *** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
            1702290005.000  6000  6000 F DEBUG   : pid: 4400, tid: 4400, name: sync  >>> com.example.app:sync <<<
            1702290005.000  6000  6000 F DEBUG   : signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
            1702290009.000  1000  1100 E ActivityManager: ANR in com.example.app (com.example.app/.CartActivity)
            1702290009.000  1000  1100 E ActivityManager: PID: 4500
            1702290009.000  1000  1100 E ActivityManager: Reason: Input dispatching timed out
            1702290010.000  1000  1100 E ActivityManager: ANR in com.other.app
            """.trimIndent()
    }
}
