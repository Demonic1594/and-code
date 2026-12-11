package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * The browser tools that navigate and wait (`browser_navigate`, `browser_history`, `browser_wait_for`),
 * pick drop-down options, read the page's text and run scripts on a local page (`andcode-browser-mcp.py`),
 * driven against a fake page under the host's python3, and their page scripts under node. Skipped where
 * either is missing.
 */
class BrowserNavigationToolsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPython() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
    }

    @Test
    fun `navigating waits for the new page and says where it ended up, or why it could not open`() {
        val answers =
            run(
                FAST_CLOCK,
                LOADING_PAGE,
                """
                page = LoadingPage(); m._session = lambda: Session(page)
                print(m.tool_navigate({"url": "http://127.0.0.1:5173/next"}))
                print(m.tool_navigate({"url": "http://bad.example/"}))
                page = StuckPage(); m._session = lambda: Session(page)
                print(m.tool_navigate({"url": "http://127.0.0.1:5173/slow"}))
                print(page.closed)
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "navigated: Next - http://127.0.0.1:5173/next",
                "could not open http://bad.example/: net::ERR_NAME_NOT_RESOLVED",
                "navigated: Next - http://127.0.0.1:5173/slow " +
                    "(still loading after 10 s; browser_wait_for can wait for what you need)",
                "True",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `history goes back, forward and reloads, and says when there is nowhere to go`() {
        val answers =
            run(
                FAST_CLOCK,
                LOADING_PAGE,
                """
                page = LoadingPage(); m._session = lambda: Session(page)
                print(m.tool_history({"action": "back"}))
                print(m.tool_history({"action": "back"}))
                print(m.tool_history({"action": "forward"}))
                page = LoadingPage(); m._session = lambda: Session(page)
                print(m.tool_history({"action": "reload", "ignore_cache": True}), page.reload_args)
                print(m.tool_history({"action": "sideways"}))
                print(m.tool_history({}))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "went back: Earlier - http://127.0.0.1:5173/a",
                "there is no earlier page to go back to",
                "went forward: Earlier - http://127.0.0.1:5173/",
                "reloaded: Home - http://127.0.0.1:5173/ {'ignoreCache': True}",
                "action must be back, forward or reload",
                "action must be back, forward or reload",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a move within the same document counts once the address has changed`() {
        // pushState or a #fragment never brings a new document, so the marker stays: only the address moves.
        val answer =
            run(
                FAST_CLOCK,
                LOADING_PAGE,
                """
                class SpaPage(LoadingPage):
                    def _load(self, url, title):
                        self.url = url
                page = SpaPage(); m._session = lambda: Session(page)
                page.history = [{"id": 1, "url": "http://127.0.0.1:5173/#/list"}, {"id": 2, "url": "http://127.0.0.1:5173/"}]
                print(m.tool_history({"action": "back"}))
                """.trimIndent(),
            )

        assertEquals("went back: Home - http://127.0.0.1:5173/#/list", answer)
    }

    @Test
    fun `waiting for text polls the page until it shows, and times out saying so`() {
        val answers =
            run(
                FAST_CLOCK,
                """
                class WaitPage:
                    def __init__(self, appear_after):
                        self.polls, self.appear_after = 0, appear_after
                    def call(self, method, **params):
                        self.polls += 1
                        ok = self.polls >= self.appear_after
                        return {"result": {"value": json.dumps({"found": ok, "gone": True})}}
                    def close(self):
                        pass
                page = WaitPage(3); m._session = lambda: Session(page)
                print(m.tool_wait_for({"text": "Saved"}), page.polls)
                page = WaitPage(10 ** 9); m._session = lambda: Session(page)
                print(m.tool_wait_for({"text_gone": "Loading", "timeout_s": 2}))
                print(m.tool_wait_for({"text": "a", "text_gone": "b", "timeout_s": 1}).split(";")[0])
                print(m.tool_wait_for({"seconds": 1.5}))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "done after 0.8 s: waited for \"Saved\" to appear 3",
                "timed out after 2 s waiting for \"Loading\" to disappear; browser_get_text shows what the page says now",
                "timed out after 1 s waiting for \"a\" to appear and \"b\" to disappear",
                "waited 1.5 s",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `a wait that asks for nothing or too long is refused before the browser is reached`() {
        val answers =
            run(
                """
                def unreachable():
                    raise AssertionError("the browser was reached")
                m._session = unreachable
                for args in ({}, {"text": ""}, {"text": 3}, {"seconds": 0}, {"seconds": 31}, {"seconds": True},
                             {"text": "a", "timeout_s": 61}, {"text": "a", "timeout_s": float("nan")}):
                    print(m.tool_wait_for(args))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "pass text to wait for, text_gone to wait to disappear, or seconds to just wait",
                "text and text_gone must be non-empty strings",
                "text and text_gone must be non-empty strings",
                "seconds must be a positive number, at most 30",
                "seconds must be a positive number, at most 30",
                "seconds must be a positive number, at most 30",
                "timeout_s must be a positive number of seconds, at most 60",
                "timeout_s must be a positive number of seconds, at most 60",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `picking an option says what was chosen, or what the drop-down offers`() {
        val answers =
            run(
                """
                class Page:
                    def __init__(self, value):
                        self.value = value
                    def call(self, method, **params):
                        return {"result": {"value": self.value}}
                    def close(self):
                        pass
                for value in (json.dumps({"label": "Japan", "value": "jp"}), "stale", json.dumps({"error": "not select"}),
                              json.dumps({"error": "no option", "options": ["Japan = jp", "France = fr"]}),
                              json.dumps({"error": "disabled"})):
                    page = Page(value); m._session = lambda: Session(page)
                    print(m.tool_select_option({"ref": 4, "label": "japan"}))
                for args in ({"label": "x"}, {"ref": 4}, {"ref": 4, "label": "a", "value": "b"}, {"ref": 4, "value": 3}):
                    print(m.tool_select_option(args))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "selected \"Japan\" (value \"jp\")",
                "that handle is gone from the page; call browser_read again for fresh ones",
                "that element is not a drop-down (<select>); use browser_click for other widgets",
                "no option matches; its options (label = value) are: Japan = jp; France = fr",
                "that drop-down is disabled",
                "pass the handle of the drop-down from browser_read",
                "pass value (the option's value attribute) or label (the text the user sees), not both",
                "pass value (the option's value attribute) or label (the text the user sees), not both",
                "pass value (the option's value attribute) or label (the text the user sees), not both",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `the page's text comes in parts that say where to go on`() {
        val answers =
            run(
                """
                import re
                class TextPage:
                    def __init__(self, text, stale=False):
                        self.text, self.stale = text, stale
                    def call(self, method, **params):
                        if self.stale:
                            return {"result": {"value": json.dumps({"stale": True})}}
                        offset, size = map(int, re.search(r"const offset = (\d+), size = (\d+)", params["expression"]).groups())
                        part = self.text[offset:offset + size]
                        return {"result": {"value": json.dumps({"url": "http://x/", "title": "T", "total": len(self.text), "text": part})}}
                    def close(self):
                        pass
                page = TextPage("abcdefghij"); m._session = lambda: Session(page)
                print(m.tool_get_text({}))
                print(m.tool_get_text({"max_chars": 4}))
                print(m.tool_get_text({"offset": 8, "max_chars": 4}))
                print(m.tool_get_text({"offset": 20}))
                page = TextPage(""); m._session = lambda: Session(page)
                print(m.tool_get_text({}))
                page = TextPage("", stale=True); m._session = lambda: Session(page)
                print(m.tool_get_text({"ref": 4}))
                for args in ({"offset": -1}, {"max_chars": 0}, {"max_chars": 20001}, {"offset": 1.5}, {"offset": True}):
                    print(m.tool_get_text(args))
                """.trimIndent(),
            )

        val bad = "offset must be a whole number from 0, and max_chars from 1 to 20000"
        assertEquals(
            listOf(
                "T - http://x/",
                "abcdefghij",
                "T - http://x/ (characters 0-4 of 10)",
                "abcd",
                "... 6 more characters; call again with offset=4",
                "T - http://x/ (characters 8-10 of 10)",
                "ij",
                "T - http://x/",
                "(offset 20 is past the end: the text is 10 characters)",
                "T - http://x/",
                "(no visible text)",
                "that handle is gone from the page; call browser_read again for fresh ones",
                bad,
                bad,
                bad,
                bad,
                bad,
            ),
            answers.lines(),
        )
    }

    @Test
    fun `scripts run only in a local page's own context, never on another site`() {
        val answers =
            run(
                EVAL_PAGE,
                """
                def evaluate(page, expression):
                    m._session = lambda: Session(page)
                    return m.tool_evaluate({"expression": expression})
                page = EvalPage("http://localhost:3000/", "http://localhost:3000", {"type": "number", "value": 3})
                print(evaluate(page, "1 + 2"))
                sent = [p for method, p in page.calls if method == "Runtime.evaluate"][0]
                print(sent["contextId"], sent["awaitPromise"], sent["returnByValue"], page.calls[-1][0], page.keep_events == frozenset())
                page = EvalPage("https://bank.example/", "https://bank.example")
                print(evaluate(page, "document.cookie"))
                print([method for method, _ in page.calls])
                local = "http://127.0.0.1:5173"
                print(evaluate(EvalPage(local + "/", "https://evil.example"), "1"))
                print(evaluate(EvalPage("http://[::1]:8080/", "http://[::1]:8080", thrown="ReferenceError: x is not defined"), "x"))
                print(evaluate(EvalPage(local + "/", local, {"type": "undefined"}), "void 0"))
                print(evaluate(EvalPage(local + "/", local, {"type": "object", "value": {"a": [1, "b"]}}), "o"))
                print(evaluate(EvalPage(local + "/", local, {"type": "string", "value": "y" * 9000}), "s")[-30:])
                print(m.tool_evaluate({"expression": " "}))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "3",
                "3 True True Runtime.disable True",
                "refused: browser_evaluate runs only on pages served on this device (http://localhost:PORT or " +
                    "http://127.0.0.1:PORT), such as your own dev server; this page is https://bank.example/. Use " +
                    "browser_read, browser_get_text or browser_console on other sites.",
                "['Page.getFrameTree']",
                "the page has no script context right now (it is loading); retry in a moment",
                "the script threw: ReferenceError: x is not defined",
                "undefined",
                "{\"a\": [1, \"b\"]}",
                "yyyyy... (9002 chars, clipped)",
                "pass the JavaScript expression to run",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `every tool says whether it only reads, and the new ones are listed`() {
        val answers =
            run(
                """
                tools = {t["name"]: t for t in m.TOOLS}
                for name in ("browser_history", "browser_wait_for", "browser_select_option", "browser_get_text", "browser_evaluate"):
                    print(name, name in m.HANDLERS, tools[name]["annotations"]["readOnlyHint"])
                print(all(set(t["annotations"]) == {"readOnlyHint", "destructiveHint", "openWorldHint"} for t in m.TOOLS))
                """.trimIndent(),
            )

        assertEquals(
            listOf(
                "browser_history True False",
                "browser_wait_for True True",
                "browser_select_option True False",
                "browser_get_text True True",
                "browser_evaluate True False",
                "True",
            ),
            answers.lines(),
        )
    }

    @Test
    fun `the page scripts pick options, read text and wait as a person would see the page`() {
        val nodeStarts = runCatching { ProcessBuilder("node", "--version").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
        assumeTrue("needs node", nodeStarts)
        val dir = folder.newFolder("scripts")
        run(
            """
            out = r'''${dir.absolutePath}'''
            def save(name, source):
                open(out + "/" + name, "w").write(source)
            save("wait", m.WAIT_JS % (json.dumps("Saved  all"), json.dumps("Loading")))
            save("wait-missing", m.WAIT_JS % (json.dumps("Welcome"), "null"))
            save("select-label", m.ref_expression(4, m.SELECT_JS % (json.dumps("france"), "false")))
            save("select-value", m.ref_expression(4, m.SELECT_JS % (json.dumps("jp"), "true")))
            save("select-none", m.ref_expression(4, m.SELECT_JS % (json.dumps("Mars"), "false")))
            save("select-stale", m.ref_expression(9, m.SELECT_JS % (json.dumps("jp"), "true")))
            save("text-page", m.TEXT_JS % ("null", 0, 100))
            save("text-ref", m.TEXT_JS % ("4", 2, 5))
            save("text-stale", m.TEXT_JS % ("9", 0, 5))
            """.trimIndent(),
        )
        val dom = folder.newFile("dom.js").apply { writeText(FAKE_DOM) }

        fun page(script: String): String {
            val process = ProcessBuilder("node", dom.absolutePath, "${dir.absolutePath}/$script").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue(output, process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0)
            return output.trim()
        }

        assertEquals("{\"found\":true,\"gone\":true}", page("wait"))
        assertEquals("{\"found\":false,\"gone\":true}", page("wait-missing").lines().first())
        // The value goes through the element's own setter (so React sees it), then input and change fire.
        assertEquals("{\"label\":\"France\",\"value\":\"fr\"}\nset:fr,input,change", page("select-label"))
        assertEquals("{\"label\":\"Japan\",\"value\":\"jp\"}\nset:jp,input,change", page("select-value"))
        assertEquals("{\"error\":\"no option\",\"options\":[\"Japan = jp\",\"France = fr\"]}", page("select-none"))
        assertEquals("stale", page("select-stale"))
        assertEquals(
            "{\"url\":\"http://127.0.0.1:5173/\",\"title\":\"T\",\"total\":31,\"text\":\"Hello   there\\n\\nSaved\\n all  done\"}",
            page("text-page"),
        )
        assertEquals("{\"url\":\"http://127.0.0.1:5173/\",\"title\":\"T\",\"total\":12,\"text\":\"pan\\nF\"}", page("text-ref"))
        assertEquals("{\"stale\":true}", page("text-stale"))
    }

    /** Loads the script as module `m`, with a fake browser session at hand, and runs [code]. */
    private fun run(vararg code: String): String = runner.run((listOf(SESSION) + code).joinToString("\n"))

    private companion object {
        val SESSION =
            """
            import json
            class Session:
                def __init__(self, page):
                    self.page = page
                def open_page_session(self):
                    return self.page
            """.trimIndent()

        // Every poll a quarter of a second later, without sleeping.
        val FAST_CLOCK =
            """
            m.time.sleep = lambda seconds: None
            clock = [0.0]
            def tick():
                clock[0] += 0.25
                return clock[0]
            m.time.monotonic = tick
            """.trimIndent()

        // A page whose next document commits on the second poll after a navigation and finishes loading on the third.
        val LOADING_PAGE =
            """
            class LoadingPage:
                def __init__(self):
                    self.url, self.title, self.ready, self.marker = "http://127.0.0.1:5173/", "Home", "complete", None
                    self.pending, self.polls, self.closed, self.reload_args = None, 0, False, None
                    self.history, self.index = [{"id": 1, "url": "http://127.0.0.1:5173/a"}, {"id": 2, "url": self.url}], 1
                def _load(self, url, title):
                    self.pending, self.polls = (url, title), 0
                def call(self, method, **params):
                    if method == "Runtime.evaluate":
                        expression = params["expression"]
                        if self.pending:
                            self.polls += 1
                            if self.polls == 2:
                                (self.url, self.title), self.ready, self.marker = self.pending, "loading", None
                            elif self.polls >= 3:
                                self.ready, self.pending = "complete", None
                        if expression.startswith("window.__andcodeNav ="):
                            self.marker = json.loads(expression.split("=", 1)[1].split(";")[0])
                            return {"result": {"value": True}}
                        fresh = True
                        if "!==" in expression:
                            fresh = self.marker != json.loads(expression.split("!== ")[1].split("}")[0])
                        state = {"url": self.url, "title": self.title, "ready": self.ready, "fresh": fresh}
                        return {"result": {"value": json.dumps(state)}}
                    if method == "Page.navigate":
                        if "bad" in params["url"]:
                            return {"frameId": "F", "errorText": "net::ERR_NAME_NOT_RESOLVED"}
                        self._load(params["url"], "Next")
                        return {"frameId": "F", "loaderId": "L"}
                    if method == "Page.getNavigationHistory":
                        return {"currentIndex": self.index, "entries": self.history}
                    if method == "Page.navigateToHistoryEntry":
                        entry = next(e for e in self.history if e["id"] == params["entryId"])
                        self.index = self.history.index(entry)
                        self._load(entry["url"], "Earlier")
                        return {}
                    if method == "Page.reload":
                        self.reload_args = params
                        self._load(self.url, self.title)
                        return {}
                    raise AssertionError(method)
                def close(self):
                    self.closed = True
            class StuckPage(LoadingPage):
                def call(self, method, **params):
                    if self.pending and self.polls >= 2:
                        self.polls = 1
                    return super().call(method, **params)
            """.trimIndent()

        // A page whose top frame (TOP) has the given address and its page context (id 3) the given origin.
        val EVAL_PAGE =
            """
            class EvalPage:
                def __init__(self, frame_url, origin, value=None, thrown=None):
                    self.frame_url, self.origin, self.value, self.thrown = frame_url, origin, value, thrown
                    self.keep_events, self.events, self.calls = frozenset(), [], []
                def call(self, method, **params):
                    self.calls.append((method, params))
                    if method == "Runtime.enable":
                        created = [
                            {"id": 7, "origin": "http://127.0.0.1:5173", "auxData": {"frameId": "IFRAME", "isDefault": True}},
                            {"id": 8, "origin": "http://127.0.0.1:5173", "auxData": {"frameId": "TOP", "isDefault": False}},
                            {"id": 3, "origin": self.origin, "auxData": {"frameId": "TOP", "isDefault": True}},
                        ]
                        for context in created:
                            event = {"method": "Runtime.executionContextCreated", "params": {"context": context}}
                            if event["method"] in self.keep_events:
                                self.events.append(event)
                        return {}
                    if method == "Page.getFrameTree":
                        return {"frameTree": {"frame": {"id": "TOP", "url": self.frame_url}}}
                    if method == "Runtime.evaluate":
                        if self.thrown:
                            return {"exceptionDetails": {"exception": {"description": self.thrown}}}
                        return {"result": self.value}
                    return {}
                def close(self):
                    pass
            """.trimIndent()

        // Just enough of a page for the select, text and wait scripts: a <select> with handle 4 and some text.
        val FAKE_DOM =
            """
            const events = [];
            let current = 'jp';
            class Proto {}
            Object.defineProperty(Proto.prototype, 'value', {
              get() { return current; },
              set(v) { events.push('set:' + v); current = v; },
              configurable: true,
            });
            const select = Object.create(Proto.prototype);
            Object.assign(select, {
              tagName: 'SELECT', disabled: false, innerText: 'Japan\nFrance',
              options: [
                { value: 'jp', label: '', text: ' Japan ', disabled: false },
                { value: 'fr', label: 'France', text: 'France', disabled: false },
              ],
              scrollIntoView() {},
              dispatchEvent(e) { events.push(e.type); },
            });
            global.Event = class { constructor(type, init) { this.type = type; this.bubbles = init && init.bubbles; } };
            global.document = {
              title: 'T',
              body: { innerText: 'Hello   there \n\n\n\nSaved\n all  done' },
              querySelector: (q) => (q === '[data-andcode-ref="4"]' ? select : null),
            };
            global.location = { href: 'http://127.0.0.1:5173/' };
            global.window = {};
            console.log(eval(require('fs').readFileSync(process.argv[2], 'utf8')));
            console.log(events.join(','));
            """.trimIndent()
    }
}
