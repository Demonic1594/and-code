package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The hidden browser's page is in no window, and Android WebView draws no frame for it, so a capture
 * there waited six seconds and gave up (a device test). browser_screenshot now says so at once, and
 * browser_check reports without a picture and says why; neither asks the page for one. A page on the
 * user's screen is captured as before. Skipped where python3 is missing.
 */
class BrowserHiddenScreenshotTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPython() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
    }

    private val prelude =
        """
        import base64, json, tempfile
        m._last_chosen_mode = "hidden"; m._hidden_requests.add("r1"); m._last_hidden_request = "r1"
        hidden = {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1", "url": "https://a.example/"}}
        state = dict(hidden)
        m.read_state = lambda: state
        calls = []
        report = {"log": {"url": "https://a.example/", "doc": "d1", "next": 0, "entries": []},
                  "net": {"url": "https://a.example/", "doc": "d1", "next": 0, "entries": []},
                  "layout": {"viewport": {"width": 384, "height": 663}, "pageWidth": 384, "wide": [], "images": [],
                             "viewportTag": True, "taps": [], "tapCount": 0, "empty": False, "scanned": 5, "elements": 5}}
        class Page:
            def call(self, method, **params):
                calls.append(method)
                if method == "Page.captureScreenshot":
                    return {"data": base64.b64encode(b"png").decode()}
                expression = params.get("expression", "")
                if "agentCheck(" in expression:
                    return {"result": {"value": json.dumps(report)}}
                if "devicePixelRatio" in expression:
                    return {"result": {"value": json.dumps({"width": 384, "height": 663, "devicePixelRatio": 2, "scrollHeight": 663})}}
                return {"result": {}}
            def close(self):
                pass
        class Session:
            def open_page_session(self):
                return Page()
        m._session = lambda: Session()
        shot = tempfile.mkdtemp() + "/shot.png"
        def check():
            return [line for line in m.tool_check({"reload": False, "settle_ms": 1, "save_path": shot}).splitlines()
                    if line.startswith("Screenshot")][0].replace(shot, "<shot>")
        """.trimIndent()

    @Test
    fun `in the hidden browser neither tool waits for a picture that cannot come`() {
        val answers =
            run(
                """
                print(m.tool_screenshot({"save_path": shot}) == "No screenshot: " + m.HIDDEN_NOT_DRAWN + ".")
                print(check() == "Screenshot: not taken: " + m.HIDDEN_NOT_DRAWN)
                state = {"mode": "visible", "appOnScreen": False, "offScreen": {"url": "https://a.example/", "targetId": "G", "requestId": "r2"}}
                m._last_chosen_mode = "visible"
                print(m.tool_screenshot({"save_path": shot}) == "No screenshot: " + m.OFF_SCREEN_NOT_DRAWN + ".")
                print("Page.captureScreenshot" in calls)
                """.trimIndent(),
            )

        assertEquals("True\nTrue\nTrue\nFalse", answers)
    }

    @Test
    fun `the reply says how to get a picture`() {
        assertEquals(
            "No screenshot: the hidden browser's page is not drawn anywhere, so there is no picture of it to take. Read it " +
                "with browser_read, browser_text and browser_inspect, or call browser_show with mode \"visible\" to move it " +
                "onto the user's screen, where browser_screenshot works.",
            run("print(m.tool_screenshot({'save_path': shot}))"),
        )
    }

    @Test
    fun `a hidden page that has gone says why, as the other tools do`() {
        val answer =
            run(
                """
                state = {"mode": "hidden", "hidden": None, "ended": "closed_by_user"}
                try:
                    m.tool_screenshot({"save_path": shot})
                except m.CdpError as error:
                    print(str(error) == m.HIDDEN_ENDED["closed_by_user"])
                """.trimIndent(),
            )

        assertEquals("True", answer)
    }

    @Test
    fun `a page on the user's screen is captured as before`() {
        val answers =
            run(
                """
                m._last_chosen_mode = "visible"
                state = {"mode": "visible", "guestBrowserOpen": True, "appOnScreen": True}
                print(m.tool_screenshot({"save_path": shot}).replace(shot, "<shot>").splitlines()[0])
                print(check())
                print(open(shot, "rb").read())
                """.trimIndent(),
            )

        assertEquals("<shot>\nScreenshot: <shot>\nb'png'", answers)
    }

    private fun run(code: String): String = runner.run(prelude + "\n" + code)
}
