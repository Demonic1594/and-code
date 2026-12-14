package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The browser MCP script's page tools (browser_text, browser_wait_for, history in browser_navigate,
 * browser_select, browser_fill_form), under the host's python3 against a fake page that answers each
 * script by a piece of its text. Skipped where python3 is missing.
 */
class BrowserMcpToolsScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPython() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
    }

    // A page that answers Runtime.evaluate by the first key found in the expression (a list answers once per
    // call, keeping its last answer), answers other methods by name, and records every call.
    private val fakePage =
        """
        import json
        m.LOAD_POLL_S = 0
        m.WAIT_POLL_S = 0
        class Page:
            def __init__(self, answers, calls=None):
                self.answers = answers
                self.calls = calls if calls is not None else []
            def call(self, method, **params):
                self.calls.append((method, params.get("expression", params.get("text", params.get("entryId")))))
                if method == "Runtime.evaluate":
                    for key, value in self.answers.items():
                        if key in params["expression"]:
                            if isinstance(value, list):
                                value = value.pop(0) if len(value) > 1 else value[0]
                            return {"result": {"value": value}}
                    return {"result": {}}
                return self.answers.get(method, {})
            def close(self):
                pass
        def use(page):
            class Session:
                def open_page_session(self):
                    return page
            m._session = lambda: Session()
            return page
        """.trimIndent()

    @Test
    fun `browser_text reads the page in parts the agent can continue from`() {
        val answer =
            run(
                """
                use(Page({"innerText ||": json.dumps({"url": "https://a.example/", "title": "A", "text": "x" * 250})}))
                print(m.tool_text({"max_chars": 200}).splitlines()[2])
                print(m.tool_text({"offset": 200, "max_chars": 200}).splitlines()[1] == "x" * 50)
                use(Page({"innerText ||": None}))
                print(m.tool_text({"ref": 3}) == m.STALE_REF, m.tool_text({"offset": -1}) == m.BAD_OFFSET)
                """.trimIndent(),
            )

        assertEquals(
            "... 50 more characters; call browser_text with offset=200 for the next part\nTrue\nTrue True",
            answer,
        )
    }

    @Test
    fun `browser_wait_for waits for text to appear and to go, and says when it gave up`() {
        val answer =
            run(
                """
                use(Page({"t.includes": [[False, True], [True, True], [True, False]]}))
                print(m.tool_wait_for({"text": "Done", "text_gone": "Loading", "timeout_s": 1}))
                use(Page({"t.includes": [[False, False]]}))
                print(m.tool_wait_for({"text": "Never", "timeout_s": 0.05}))
                print(m.tool_wait_for({"text": ""}) == m.BAD_WAIT_TEXT)
                """.trimIndent(),
            )

        assertEquals(
            "\"Done\" is on the page and \"Loading\" is gone from the page\n" +
                "timed out after 0.05 s waiting for \"Never\" to appear\nTrue",
            answer,
        )
    }

    @Test
    fun `browser_navigate goes back and forward through history, never to the hidden browser's start page`() {
        val answer =
            run(
                """
                two = {"currentIndex": 1, "entries": [{"id": 10, "url": "https://a.example/0"}, {"id": 11, "url": "https://a.example/1"}]}
                calls = []
                use(Page({
                    "__andcodeLeaving ===": [["complete", True, "https://a.example/1"], ["complete", False, "https://a.example/0"]],
                    "location.href": "https://a.example/0",
                    "Page.getNavigationHistory": two,
                }, calls))
                print(m.tool_navigate({"action": "back"}), [c for c in calls if c[0] == "Page.navigateToHistoryEntry"])
                # Back within the same document (a #fragment or pushState entry): the marked document stays.
                use(Page({
                    "__andcodeLeaving ===": [["complete", True, "https://a.example/1"], ["complete", True, "https://a.example/0"]],
                    "location.href": "https://a.example/0",
                    "Page.getNavigationHistory": two,
                }))
                print(m.tool_navigate({"action": "back"}))
                use(Page({"Page.getNavigationHistory": two}))
                print(m.tool_navigate({"action": "forward"}))
                marker = {"currentIndex": 1, "entries": [{"id": 10, "url": m.HIDDEN_MARKER_PREFIX + "x"}, two["entries"][1]]}
                use(Page({"Page.getNavigationHistory": marker}))
                print(m.tool_navigate({"action": "back"}))
                print(m.tool_navigate({"action": "up"}) == m.BAD_ACTION)
                print(m.tool_navigate({"action": "back", "url": "https://b.example/"}))
                """.trimIndent(),
            )

        assertEquals(
            "went back to https://a.example/0 (loaded) [('Page.navigateToHistoryEntry', 10)]\n" +
                "went back to https://a.example/0 (loaded)\n" +
                "there is no page to go forward to\n" +
                "there is no page to go back to\n" +
                "True\n" +
                "pass a url or an action, not both",
            answer,
        )
    }

    @Test
    fun `browser_select picks an option and lists the options when none matches`() {
        val answer =
            run(
                """
                use(Page({"tagName !== 'SELECT'": {"picked": ["Japan"]}}))
                print(m.tool_select({"ref": 4, "value": "JP"}))
                use(Page({"tagName !== 'SELECT'": {"error": "no option", "options": ["Japan", "France"]}}))
                print(m.tool_select({"ref": 4, "value": "Spain"}))
                use(Page({"tagName !== 'SELECT'": {"error": "not a select"}}))
                print(m.tool_select({"ref": 4, "value": "x"}) == m.NOT_A_SELECT)
                use(Page({"tagName !== 'SELECT'": {"error": "no option", "options": ["Afghanistan"], "more": 194}}))
                print(m.tool_select({"ref": 4, "value": "Atlantis"}))
                """.trimIndent(),
            )

        assertEquals(
            "selected: \"Japan\"\nno option matches; it offers: \"Japan\", \"France\"\nTrue\n" +
                "no option matches; it offers: \"Afghanistan\" ... 194 more not shown",
            answer,
        )
    }

    /**
     * A field that becomes a password field as it is focused (or passes focus to one) is refused as browser_type
     * refuses it, and the fields after it are left alone.
     */
    @Test
    fun `browser_fill_form stops at a field that turns into a password field on focus`() {
        val answer =
            run(
                """
                calls = []
                use(Page({
                    "const type = (el.type": ["text", "text", "text"],
                    "el.focus(); if": "ok",
                    "current-password": [False, True],
                }, calls))
                print(m.tool_fill_form({"fields": [{"ref": 1, "value": "a"}, {"ref": 2, "value": "b"}, {"ref": 3, "value": "c"}]}))
                print([c for c in calls if c[0] == "Input.insertText"])
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "[1] filled",
                "[2] refused: that is a password field. Ask the user to type their own password, or call browser_handoff so they can.",
                "the fields after it were not touched",
                "[('Input.insertText', 'a')]",
            ),
            answer.lines(),
        )
    }

    /** A password field among the fields is for the user to type, so none of them is touched. */
    @Test
    fun `browser_fill_form refuses fields that include a password before typing anything`() {
        val answer =
            run(
                """
                calls = []
                use(Page({"const type = (el.type": ["text", "password"]}, calls))
                refused = m.tool_fill_form({"fields": [{"ref": 1, "value": "a"}, {"ref": 2, "value": "b"}]})
                print(refused == m.PASSWORD_REFUSED, [c for c in calls if c[0] == "Input.insertText"])
                """.trimIndent(),
            )

        assertEquals("True []", answer)
    }

    @Test
    fun `browser_fill_form fills each kind of field and says what happened to each`() {
        val answer =
            run(
                """
                calls = []
                use(Page({
                    "const type = (el.type": ["text", "check", "select", "value", "other", "disabled", "stale"],
                    "el.focus(); if": "ok",
                    "const want =": "ok",
                    "tagName !== 'SELECT'": {"picked": ["Two"]},
                    "getOwnPropertyDescriptor": "ok",
                }, calls))
                print(m.tool_fill_form({"fields": [
                    {"ref": 1, "value": "Ann"}, {"ref": 2, "value": True}, {"ref": 3, "value": "2"}, {"ref": 4, "value": "2026-12-31"},
                    {"ref": 5, "value": "x"}, {"ref": 6, "value": "x"}, {"ref": 7, "value": "x"},
                ]}))
                print([c for c in calls if c[0] == "Input.insertText"])
                print(m.tool_fill_form({"fields": [{"ref": 1}]}) == m.BAD_FIELDS)
                use(Page({"const type = (el.type": ["check"]}))
                print(m.tool_fill_form({"fields": [{"ref": 2, "value": "yes"}]}))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "[1] filled",
                "[2] checked",
                "[3] selected: \"Two\"",
                "[4] set",
                "[5] that element is not a field; use browser_click for buttons and links",
                "[6] that field is disabled or read-only",
                "[7] that handle is gone from the page; call browser_read again for fresh ones",
                "[('Input.insertText', 'Ann')]",
                "True",
                "[2] pass true or false for a checkbox, radio button or switch",
            ).joinToString("\n"),
            answer,
        )
    }

    @Test
    fun `browser_network lists requests in a line each and shows one in full by its number`() {
        val answer =
            run(
                """
                listed = {"url": "http://127.0.0.1:5173/", "doc": "d1", "next": 3, "dropped": 0, "entries": [
                    {"id": 1, "kind": "fetch", "method": "POST", "url": "http://127.0.0.1:5173/api/login?next=…", "state": "done",
                     "status": 401, "statusText": "Unauthorized", "mime": "application/json; charset=utf-8", "duration": 41, "size": 2048},
                    {"id": 2, "kind": "script", "resource": True, "method": "GET", "url": "https://cdn.example/x.js", "state": "done",
                     "status": 0, "duration": 120, "size": 0, "cached": True},
                    {"id": 3, "kind": "websocket", "method": "GET", "url": "ws://127.0.0.1:5173/hmr", "state": "pending", "frames": 4},
                ]}
                calls = []
                use(Page({"agentNetwork(": json.dumps(listed)}, calls))
                print(m.tool_network({"failed_only": True, "type": "fetch", "filter": "api"}))
                print(calls[-1][1].split("agentNetwork(")[1].split(") : null")[0])
                detail = {"id": 1, "kind": "fetch", "method": "POST", "url": "http://127.0.0.1:5173/api/login?next=/home",
                    "state": "done", "status": 401, "statusText": "Unauthorized", "mime": "application/json", "duration": 41,
                    "size": 2048, "reqHeaders": [["content-type", "application/json"], ["authorization", "[hidden]"]],
                    "reqBody": '{"user":"ann","password":"[hidden]"}', "resHeaders": [["content-type", "application/json"]],
                    "resBody": '{"error":"bad password","detail":"' + "z" * 100 + '"}'}
                use(Page({"agentRequest(": json.dumps(detail)}))
                print(m.tool_network({"id": 1, "max_chars": 120}))
                use(Page({"agentRequest(": json.dumps({"gone": "dropped"})}))
                print(m.tool_network({"id": 9}))
                print(m.tool_network({"since": "x:y"}) == m.BAD_NETWORK_SINCE, m.tool_network({"target": "tab"}) == m.BAD_TARGET)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "http://127.0.0.1:5173/",
                "#1 fetch POST /api/login?next=… -> 401 Unauthorized (41 ms, 2.0 kB, application/json)",
                "#2 script GET https://cdn.example/x.js -> loaded from cache (120 ms)",
                "#3 websocket GET ws://127.0.0.1:5173/hmr -> pending (4 frames)",
                "pass id=<number> for one request's headers, body and timing",
                "next: d1:3 (pass since=d1:3 to read only what comes after this)",
                "0, null, {\"filter\": \"api\", \"failed\": true, \"kinds\": [\"fetch\"]}",
                "#1 fetch POST http://127.0.0.1:5173/api/login?next=/home",
                "status: 401 Unauthorized",
                "took: 41 ms, 2.0 kB, application/json",
                "request headers:",
                "  content-type: application/json",
                "  authorization: [hidden]",
                "request body:",
                "  {",
                "   \"user\": \"ann\",",
                "   \"password\": \"[hidden]\"",
                "  }",
                "response headers:",
                "  content-type: applicati",
                "... cut at 120 characters; pass max_chars (up to 20000) to read more",
                "sign-in and session headers, and password, token and secret values, are hidden",
                "request #9 is no longer kept (the log keeps the last 250); list again with browser_network",
                "True True",
            ).joinToString("\n"),
            answer,
        )
    }

    @Test
    fun `browser_check reloads the page and reports errors, failed requests and layout problems in one call`() {
        val answer =
            run(
                """
                import base64, tempfile
                report = {
                    "log": {"url": "http://127.0.0.1:5173/", "doc": "d2", "next": 4, "entries": [
                        {"kind": "log", "text": "ready"},
                        {"kind": "warn", "text": "React key missing"},
                        {"kind": "uncaught", "text": "TypeError: x is undefined", "source": "app.js:12"},
                        {"kind": "network", "text": "GET /api/items -> 500"}]},
                    "net": {"url": "http://127.0.0.1:5173/", "doc": "d2", "next": 3, "entries": [
                        {"id": 1, "kind": "document", "resource": True, "method": "GET", "url": "http://127.0.0.1:5173/", "state": "done", "status": 200},
                        {"id": 2, "kind": "fetch", "method": "GET", "url": "http://127.0.0.1:5173/api/items", "state": "done",
                         "status": 500, "statusText": "Internal Server Error", "duration": 33},
                        {"id": 3, "kind": "fetch", "method": "GET", "url": "http://127.0.0.1:5173/api/slow", "state": "pending"}]},
                    "layout": {"viewport": {"width": 412, "height": 915}, "pageWidth": 640,
                        "wide": [{"path": "div#app > table.grid", "left": 8, "right": 640, "width": 632}],
                        "images": [{"path": "img.logo", "src": "/logo.png"}], "viewportTag": False,
                        "taps": [{"path": "a.close", "width": 16, "height": 16}], "tapCount": 2, "empty": False, "scanned": 120, "elements": 120}}
                shot = tempfile.mkdtemp() + "/shot.png"
                calls = []
                use(Page({"agentCheck(": json.dumps(report), "document.readyState": [["complete", False, "http://127.0.0.1:5173/"]],
                          "Page.captureScreenshot": {"data": base64.b64encode(b"png").decode()}}, calls))
                print(m.tool_check({"settle_ms": 1, "save_path": shot}).replace(shot, "<shot>"))
                print([c[0] for c in calls if c[0] != "Runtime.evaluate"], open(shot, "rb").read())
                clean = {"log": {"url": "http://127.0.0.1:5173/", "doc": "d3", "next": 1, "entries": [{"kind": "log", "text": "hi"}]},
                    "net": {"url": "http://127.0.0.1:5173/", "doc": "d3", "next": 1, "entries": [{"id": 1, "kind": "fetch", "state": "done", "status": 200}]},
                    "layout": {"viewport": {"width": 412, "height": 915}, "pageWidth": 412, "wide": [], "images": [], "viewportTag": True,
                        "taps": [], "tapCount": 0, "empty": False, "scanned": 30, "elements": 30}}
                calls = []
                use(Page({"agentCheck(": json.dumps(clean)}, calls))
                print(m.tool_check({"reload": False, "screenshot": False, "settle_ms": 1}))
                print([c[0] for c in calls if c[0] != "Runtime.evaluate"])
                use(Page({}))
                print(m.tool_check({"reload": False, "screenshot": False, "settle_ms": 1}) == m.NO_CHECK, m.tool_check({"target": "tab"}) == m.BAD_TARGET)
                noisy = {"log": {"url": "http://127.0.0.1:5173/", "doc": "d4", "next": 12, "entries": [
                    {"kind": "error", "text": "first boom"},
                    {"kind": "error", "text": "second boom"},
                    *[{"kind": "warn", "text": f"w{i}"} for i in range(10)]]},
                    "net": {"url": "http://127.0.0.1:5173/", "doc": "d4", "next": 0, "entries": []},
                    "layout": {"viewport": {"width": 412, "height": 915}, "pageWidth": 412, "wide": [], "images": [], "viewportTag": True,
                        "taps": [], "tapCount": 0, "empty": False, "scanned": 10, "elements": 10}}
                noisy_out = m.format_check(noisy, "not reloaded", None)
                print("first boom" in noisy_out, "second boom" in noisy_out, "w9" in noisy_out, "w0" in noisy_out)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "http://127.0.0.1:5173/ (reloaded past the cache), screen 412x915 CSS px",
                "Console: 1 error, 1 warning",
                "  [uncaught] TypeError: x is undefined (app.js:12)",
                "  [warn] React key missing",
                "Requests: 3, 1 failed, 1 still waiting for an answer",
                "  #2 fetch GET /api/items -> 500 Internal Server Error (33 ms)",
                "  #3 fetch GET /api/slow -> pending",
                "Layout:",
                "  the page is 640 px wide on a 412 px screen, so it scrolls sideways",
                "    div#app > table.grid reaches 8..640 px (632 px wide)",
                "  broken image: img.logo (/logo.png)",
                "  no <meta name=\"viewport\"> tag, so phones show the page zoomed out",
                "  2 links or buttons are smaller than 24x24 px to tap: a.close 16x16",
                "Screenshot: <shot>",
                "next: browser_console since=d2:4 and browser_network since=d2:3 read only what comes after this check " +
                    "(without since, everything this page logged); browser_inspect for one element",
                "['Page.reload', 'Page.captureScreenshot'] b'png'",
                "http://127.0.0.1:5173/ (not reloaded), screen 412x915 CSS px",
                "Requests: 1",
                "Layout: fits the screen, no broken images",
                "No console errors, failed requests or layout problems found.",
                "next: browser_console since=d3:1 and browser_network since=d3:1 read only what comes after this check " +
                    "(without since, everything this page logged); browser_inspect for one element",
                "[]",
                "True True",
                "True True True False",
            ).joinToString("\n"),
            answer,
        )
    }

    @Test
    fun `browser_inspect says where an element is, why it does not show, and which rules style it`() {
        val answer =
            run(
                """
                found = {"url": "http://127.0.0.1:5173/", "count": 3, "index": 1, "path": "main > div.card", "tag": "div", "ref": None,
                    "attrs": [["class", "card"], ["style", "opacity: 0"]], "text": "Hello",
                    "box": {"x": 10, "y": 900, "width": 300, "height": 40, "margin": [8, 8, 8, 8], "padding": [4, 12, 4, 12], "border": [0, 0, 1, 0]},
                    "viewport": {"width": 412, "height": 915, "scrollY": 0}, "hidden": "it has opacity: 0", "inline": "opacity: 0",
                    "styles": [["display", "flex"], ["opacity", "0"]], "usual": 31,
                    "matched": {"rules": [{"selector": ".card", "css": "display: flex;", "source": "http://127.0.0.1:5173/app.css",
                        "condition": "@media (max-width: 600px)"}], "total": 3, "unreadable": 1},
                    "children": {"count": 14, "first": ["h2", "p (2)"]}}
                calls = []
                use(Page({"agentInspect(": json.dumps(found)}, calls))
                print(m.tool_inspect({"selector": ".card", "index": 1, "properties": ["Opacity"], "pseudo": "before"}))
                print(calls[-1][1].split("agentInspect(")[1].split(") : null")[0])
                use(Page({"agentInspect(": json.dumps({"error": "index", "count": 2})}))
                print(m.tool_inspect({"selector": "li", "index": 5}))
                print(m.tool_inspect({"selector": "a", "pseudo": "::nope"}) == m.BAD_PSEUDO, m.tool_inspect({"selector": "a", "properties": "x"}) == m.BAD_PROPERTIES)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "http://127.0.0.1:5173/",
                "main > div.card ::before (2 of 3 matches; pass index for another)",
                "box: 300x40 at (10, 900); margin 8, padding 4 12, border 0 0 1 0 (viewport 412x915, scrolled 0)",
                "shown: no, it has opacity: 0",
                "text: \"Hello\"",
                "attributes: class=\"card\"",
                "style attribute: opacity: 0",
                "computed styles (31 more at their usual value not shown; pass properties to see any):",
                "  display: flex",
                "  opacity: 0",
                "CSS rules that match, in stylesheet order (a later rule wins at equal specificity):",
                "  .card { display: flex; }  (http://127.0.0.1:5173/app.css, inside @media (max-width: 600px))",
                "  ... 2 more matching rules not shown",
                "  (1 stylesheets from other sites could not be read)",
                "children (14): h2, p (2), ... 12 more",
                "{\"selector\": \".card\", \"index\": 1, \"properties\": [\"opacity\"], \"pseudo\": \"::before\", \"depth\": 0}",
                "index is past the end: 2 elements match (index 0 to 1)",
                "True True",
            ).joinToString("\n"),
            answer,
        )
    }

    @Test
    fun `the preview is found by the id the app gave it, never by its address alone`() {
        val answer =
            run(
                """
                import types
                state = {"preview": {"id": "p1", "url": "http://127.0.0.1:5173/"}}
                m.read_state = lambda: state
                m._find_devtools_socket = lambda: "webview_devtools_remote_1"
                targets = [
                    {"id": "G", "type": "page", "url": "http://127.0.0.1:5173/", "webSocketDebuggerUrl": "ws://x/G"},
                    {"id": "W", "type": "page", "url": "https://example.com/", "webSocketDebuggerUrl": "ws://x/W"},
                    {"id": "P", "type": "page", "url": "http://localhost:5173/", "webSocketDebuggerUrl": "ws://x/P"},
                    {"id": "S", "type": "page", "url": "https://andcode.preview/index.html", "webSocketDebuggerUrl": "ws://x/S"},
                ]
                print([t["id"] for t in m.preview_candidates(targets, state["preview"])])
                ids = {"G": "other", "P": "p1"}
                opened = []
                class Cdp:
                    def __init__(self, name): pass
                    def list_targets(self): return targets
                    def open_target(self, target, gone):
                        opened.append(target["id"])
                        return Page({"__andcodePreviewId": ids.get(target["id"])})
                m.CdpSession = Cdp
                m.open_preview_session()
                print(opened)
                ids["P"] = "old"
                opened.clear()
                try:
                    m.open_preview_session()
                except m.CdpError as error:
                    print(str(error) == m.PREVIEW_NOT_SHOWN, opened)
                state["preview"] = None
                try:
                    m.tool_console({"target": "preview"})
                except m.CdpError as error:
                    print(str(error) == m.NO_PREVIEW)
                """.trimIndent(),
            )

        assertEquals(listOf("['G', 'P', 'S']", "['G', 'P']", "True ['G', 'P', 'S']", "True").joinToString("\n"), answer)
    }

    private fun run(code: String): String = runner.run(fakePage + "\n" + code)
}
