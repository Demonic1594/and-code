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

    private fun run(code: String): String = runner.run(fakePage + "\n" + code)
}
