package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * How quickly the browser MCP script gets to a page, under the host's python3: browser_navigate waits
 * for the new document to load, and the DevTools socket that answered last is tried first. Skipped where
 * python3 is missing.
 */
class BrowserMcpLoadScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPython() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
    }

    /** navigate answers once the new document has loaded, says when it has not yet, and passes on a failure. */
    @Test
    fun `browser_navigate waits for the page to load and says when it could not open`() {
        val answer =
            run(
                """
                m.LOAD_TIMEOUT = 0.3
                m.LOAD_POLL_S = 0
                class Page:
                    # ready: (readyState, still the document marked before navigating) after each look.
                    def __init__(self, ready, navigate):
                        self.ready = list(ready)
                        self.navigate = navigate
                    def call(self, method, **params):
                        if method == "Page.navigate":
                            return self.navigate
                        expression = params["expression"]
                        if expression.startswith("window.__andcodeLeaving ="):
                            return {"result": {}}
                        state, same = self.ready.pop(0) if len(self.ready) > 1 else self.ready[0]
                        return {"result": {"value": [state, same, "https://new.example/"]}}
                    def close(self):
                        pass
                def session(page):
                    class Session:
                        def open_page_session(self):
                            return page
                    return lambda: Session()
                loads = {"frameId": "F", "loaderId": "L"}
                # The document it leaves says "complete" until the new one is in, at any address (a reload too).
                m._session = session(Page([("complete", True), ("loading", False), ("complete", False)], loads))
                print(m.tool_navigate({"url": "https://new.example/"}))
                m._session = session(Page([("interactive", False)], loads))
                print(m.tool_navigate({"url": "https://new.example/"}))
                m._session = session(Page([("complete", True)], {"frameId": "F", "errorText": "net::ERR_NAME_NOT_RESOLVED"}))
                print(m.tool_navigate({"url": "https://new.example/"}))
                m._session = session(Page([("complete", True)], {"frameId": "F"}))
                print(m.tool_navigate({"url": "https://old.example/#part"}))
                # Loaded only once the document is the one the page loads, by its own address.
                print(m.wait_for_load(Page([("complete", False)], {}), 0, committed=lambda href: href == "https://new.example/"))
                print(m.wait_for_load(Page([("complete", False)], {}), 0, committed=lambda href: False))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "navigated to https://new.example/ (loaded)",
                "navigated to https://new.example/; it is still loading after 0.3 s, so browser_read may see part of it",
                "could not open https://new.example/: net::ERR_NAME_NOT_RESOLVED",
                "navigated to https://old.example/#part",
                "True",
                "False",
            ),
            answer.lines(),
        )
    }

    /**
     * A page the app opened (the hidden browser, or the visible one off screen): DevTools lists the address
     * it loads as soon as the app answers, while the document it starts from still says "complete".
     */
    @Test
    fun `browser_show waits for the page the app opened to load the new document`() {
        val answer =
            run(
                """
                m.LOAD_TIMEOUT = 1
                m.LOAD_POLL_S = 0
                marker = m.HIDDEN_MARKER_PREFIX + "1"
                def opened(looks, listed):
                    class Page:
                        def call(self, method, **params):
                            href = looks.pop(0) if len(looks) > 1 else looks[0]
                            return {"result": {"value": ["complete", False, href]}}
                        def close(self):
                            pass
                    class Session:
                        def open_page_session(self):
                            return Page()
                    class Targets:
                        def __init__(self, name):
                            pass
                        def list_targets(self):
                            return [{"id": "T", "url": listed}]
                    m._session = lambda: Session()
                    m.CdpSession = Targets
                m._find_devtools_socket = lambda: "webview_devtools_remote_1"
                # The blank page it starts on, then the page before, then a page that could not load.
                for start, end in [
                    (marker, "https://new.example/"),
                    ("https://old.example/", "https://new.example/"),
                    (marker, "chrome-error://chromewebdata/"),
                ]:
                    looks = [start, start, end]
                    opened(looks, "https://new.example/")
                    m._await_load("T")
                    print(looks)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "['https://new.example/']",
                "['https://new.example/']",
                "['chrome-error://chromewebdata/']",
            ),
            answer.lines(),
        )
    }

    /** The search tries every process of the app on Android: the socket that answered is tried first after that. */
    @Test
    fun `the DevTools socket that answered last is tried first`() {
        val answer =
            run(
                """
                tried = []
                live = {"webview_devtools_remote_7"}
                def can_connect(name):
                    tried.append(name)
                    return name in live
                m._can_connect = can_connect
                m._owned_by_me = lambda pid: True
                m._search_devtools_socket = lambda: next(iter(live), None)
                print(m._find_devtools_socket(), tried)
                tried.clear()
                print(m._find_devtools_socket(), tried)
                live = {"webview_devtools_remote_9"}
                tried.clear()
                print(m._find_devtools_socket(), tried)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "webview_devtools_remote_7 []",
                "webview_devtools_remote_7 ['webview_devtools_remote_7']",
                "webview_devtools_remote_9 ['webview_devtools_remote_7']",
            ),
            answer.lines(),
        )
    }

    private fun run(code: String): String = runner.run(code)
}
