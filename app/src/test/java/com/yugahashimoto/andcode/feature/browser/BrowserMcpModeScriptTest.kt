package com.yugahashimoto.andcode.feature.browser

import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The browser MCP script's two browsers, under the host's python3: which page each one drives, what
 * the agent is told when there is none, and the commands and status it shares with the app
 * ([BrowserOpenCommand], [AgentBrowserState]). Skipped where python3 is missing.
 */
class BrowserMcpModeScriptTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPython() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
    }

    // A WebView whose renderer died: DevTools says so instead of answering.
    private val crashingWs =
        """
        class CrashingWs:
            def __init__(self):
                self.replies = ['{"method": "Inspector.targetCrashed", "params": {}}']
            def send_text(self, text):
                pass
            def recv_text(self):
                if not self.replies:
                    raise TimeoutError("waited out the socket timeout")
                return self.replies.pop(0)
        """.trimIndent()

    // The app's WebViews as DevTools lists them: an artifact preview on screen, the Guest Browser, the hidden page.
    private val targets =
        """
        targets = [
            {"id": "ART", "type": "page", "url": "http://127.0.0.1:5173/", "description": '{"attached": true, "visible": true}'},
            {"id": "GUEST", "type": "page", "url": "https://visible.example/", "description": '{"attached": true, "visible": false}'},
            {"id": "HID", "type": "page", "url": "https://hidden.example/", "description": '{"attached": false, "visible": true}'},
        ]
        """.trimIndent()

    // This server's agent opened the hidden page the app answered as r1. One line, to sit in any block.
    private val choseHidden = """m._last_chosen_mode = "hidden"; m._hidden_requests.add("r1"); m._last_hidden_request = "r1""""

    @Test
    fun `the hidden browser drives the target the app named and nothing else`() {
        val chosen =
            run(
                targets + "\n" + choseHidden + "\n" +
                    """
                    state = {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1"}, "guestBrowserOpen": True}
                    print(m.choose_page(targets, state)["id"])
                    for gone in ([t for t in targets if t["id"] != "HID"], []):
                        try:
                            m.choose_page(gone, state)
                        except m.PageGone as error:
                            print(str(error) == m.HIDDEN_GONE)
                    """.trimIndent(),
            )

        assertEquals("HID\nTrue\nTrue", chosen)
    }

    @Test
    fun `with no hidden page the agent learns why, and never falls through to a page on screen`() {
        val answers =
            run(
                targets + "\n" + choseHidden + "\n" +
                    """
                    for state in (
                        {"mode": "hidden", "hidden": None, "ended": "closed_by_user"},
                        {"mode": "hidden", "hidden": None, "ended": "renderer_gone"},
                        {"mode": "hidden", "hidden": None, "ended": "agent_control_off"},
                        {"mode": "hidden", "hidden": None, "ended": None},
                        {"mode": "hidden", "hidden": {"state": "starting", "targetId": None, "requestId": "r1"}},
                        {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "theirs"}},
                    ):
                        try:
                            print(m.choose_page(targets, state))
                        except m.CdpError as error:
                            print(str(error))
                    # No WebView left to hold the socket open: still why the hidden browser went, not the Guest Browser's.
                    m._find_devtools_socket = lambda: None
                    m.read_state = lambda: {"mode": "hidden", "hidden": None, "ended": "idle"}
                    try:
                        m._session()
                    except m.CdpError as error:
                        print(str(error) == m.HIDDEN_ENDED["idle"])
                    """.trimIndent(),
            )

        val lines = answers.lines()
        assertEquals(7, lines.size)
        assertTrue(lines[0], lines[0].startsWith("The user closed the hidden browser"))
        assertTrue(lines[1], lines[1].startsWith("The hidden browser's page stopped responding") && "Nothing reloads" in lines[1])
        assertTrue(lines[2], lines[2].contains("'Let agents control this browser' is off"))
        assertTrue(lines[3], lines[3].startsWith("No hidden browser is open."))
        assertEquals("The hidden browser is still starting; retry in a moment.", lines[4])
        assertTrue(lines[5], lines[5].startsWith("Another agent has opened a page of its own in the hidden browser"))
        assertEquals("True", lines[6])
    }

    /**
     * The status is the app's, shared by every agent's server: one agent opening the hidden browser
     * moves no other agent's tools onto it, and one that chose it too is told its page is gone.
     */
    @Test
    fun `each agent keeps the browser it chose, whatever another agent opens`() {
        val answers =
            run(
                targets + "\n" +
                    """
                    on_screen = '{"attached": true, "visible": true}'
                    pages = [dict(t, description=on_screen) if t["id"] == "GUEST" else t for t in targets if t["id"] != "ART"]
                    theirs = {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "b1"}, "guestBrowserOpen": True}
                    print(m.chosen_mode(theirs), m.choose_page(pages, theirs)["id"])
                    m._last_chosen_mode = "visible"
                    print(m.chosen_mode(theirs), m.choose_page(pages, theirs)["id"])
                    m._last_chosen_mode = "hidden"
                    m._hidden_requests.add("a1")
                    try:
                        m.choose_page(pages, theirs)
                    except m.CdpError as error:
                        print(str(error) == m.HIDDEN_TAKEN)
                    """.trimIndent(),
            )

        // A server that chose nothing yet starts on the visible browser too.
        assertEquals("visible GUEST\nvisible GUEST\nTrue", answers)
    }

    /** Only the page the agent opened last becomes its visible browser with View: an earlier one it viewed does not. */
    @Test
    fun `a page the agent viewed earlier never stands in for the hidden page it opened since`() {
        val answers =
            run(
                targets + "\n" + choseHidden + "\n" +
                    """
                    m._hidden_requests.add("r2")
                    m._last_hidden_request = "r2"
                    viewed = {"mode": "visible", "ended": "viewed", "guestBrowserOpen": True, "visibleTargetId": "GUEST", "viewedRequestId": "r1"}
                    closed = dict(viewed, mode="hidden", hidden=None, ended="closed_by_user")
                    taken = dict(viewed, mode="hidden", hidden={"state": "ready", "targetId": "HID", "requestId": "theirs"}, ended=None)
                    for state in (closed, taken, viewed):
                        try:
                            m.choose_page(targets, state)
                        except m.CdpError as error:
                            print(m.chosen_mode(state), str(error) in (m.HIDDEN_ENDED["closed_by_user"], m.HIDDEN_TAKEN, m.HIDDEN_ENDED["viewed"]))
                    print(m.chosen_mode(dict(viewed, viewedRequestId="r2")))
                    """.trimIndent(),
            )

        assertEquals("hidden True\nhidden True\nhidden True\nvisible", answers)
    }

    /** With the hidden browser holding the DevTools socket open, an artifact or chat preview on screen is reachable too. */
    @Test
    fun `the visible browser is never the hidden page, the artifact preview or the chat's preview`() {
        val answers =
            run(
                targets + "\n" +
                    """
                    closed = {"mode": "visible", "hidden": {"state": "ready", "targetId": "HID"}, "guestBrowserOpen": False}
                    try:
                        m.choose_page(targets, closed)
                    except m.CdpError as error:
                        print(str(error) == m.VISIBLE_NOT_OPEN)
                    on_screen = '{"attached": true, "visible": true}'
                    guest = [dict(t, description=on_screen) if t["id"] == "GUEST" else t for t in targets if t["id"] != "ART"]
                    marker = {"id": "NEW", "type": "page", "url": m.HIDDEN_MARKER_PREFIX + "x", "description": "{}"}
                    static = {"id": "CARD", "type": "page", "url": "https://andcode.preview/index.html", "description": on_screen}
                    shown = {"mode": "visible", "hidden": {"state": "ready", "targetId": "HID"}, "guestBrowserOpen": True}
                    print(m.choose_page(guest + [marker, static], shown)["id"])
                    viewed = {"mode": "visible", "hidden": None, "ended": "viewed", "guestBrowserOpen": True, "visibleTargetId": "HID"}
                    print(m.choose_page(targets, viewed)["id"])
                    print(m.choose_page([t for t in targets if t["id"] == "ART"], None)["id"])
                    """.trimIndent(),
            )

        // The last: before the app writes any status, the page on screen, as before there were modes.
        assertEquals("True\nGUEST\nHID\nART", answers)
    }

    /** The chat that opened the hidden browser ended: the next chat's agent starts on the visible browser. */
    @Test
    fun `the visible browser's not-open error says when the last chat's hidden browser closed with it`() {
        val answers =
            run(
                targets + "\n" +
                    """
                    ended = {"mode": "visible", "ended": "chat_ended", "guestBrowserOpen": False}
                    for state in (ended, dict(ended, ended="viewed"), dict(ended, ended=None)):
                        try:
                            m.choose_page(targets, state)
                        except m.CdpError as error:
                            plain = str(error) == m.VISIBLE_NOT_OPEN
                            print(plain, str(error) == m._visible_not_open(state), str(error).endswith("closed when that chat ended."))
                    """.trimIndent(),
            )

        assertEquals("False True True\nTrue True False\nTrue True False", answers)
    }

    @Test
    fun `a hidden page whose renderer dies says it is gone and will not come back by itself`() {
        val outcome =
            run(
                crashingWs + "\n" +
                    """
                    try:
                        m._PageSession(CrashingWs(), m.HIDDEN_GONE).call("Runtime.evaluate", expression="1")
                    except m.PageGone as error:
                        print(str(error) == m.HIDDEN_GONE)
                    """.trimIndent(),
            )

        assertEquals("True", outcome)
    }

    /** The status the app writes is the one the script reads: the same fields, end to end. */
    @Test
    fun `the script reads the status the app writes`() {
        val state =
            AgentBrowserState()
                .startHidden("r1", "https://hidden.example/", now = 0)
                .hiddenReady("HID")
        val file = folder.newFile("browser-state.json").apply { writeText(state.statusJson(now = 0)) }
        val answers =
            run(
                targets + "\n" +
                    """
                    from pathlib import Path
                    m.STATE_FILE = Path(r'''${file.absolutePath}''')
                    $choseHidden
                    state = m.read_state()
                    print(m.chosen_mode(state), state["lastRequestId"], m.choose_page(targets, state)["id"])
                    """.trimIndent(),
            )

        assertEquals("hidden r1 HID", answers)
    }

    @Test
    fun `browser_show asks for the hidden browser and waits for the app to open it`() {
        val runtime = folder.newFolder("runtime-hidden")
        val home = File(File(runtime, "environment/rootfs"), BROWSER_COMMAND_PATH)
        val answers =
            run(
                """
                from pathlib import Path
                m.COMMAND_FILE = Path(r'''${home.absolutePath}''')
                m._new_request_id = lambda: "r1"
                m._await_load = lambda target_id: None
                m.HIDDEN_OPEN_TIMEOUT = 0
                show = {"url": "https://example.com/a", "mode": "hidden"}
                m.read_state = lambda: {"mode": "hidden", "lastRequestId": "r1", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1"}}
                print(m.tool_show(show).startswith("opened https://example.com/a in the hidden browser"))
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "r1", "hidden": None, "ended": "viewed", "viewedRequestId": "r1"}
                print(m.tool_show(show).startswith("the user tapped View as the hidden browser opened"))
                m.read_state = lambda: {"mode": "hidden", "lastRequestId": "r1", "hidden": None, "ended": "agent_control_off"}
                print(m.tool_show(show) == m.HIDDEN_ENDED["agent_control_off"])
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "older"}
                print(m.tool_show(show).startswith("the app has not opened the hidden browser yet"))
                print(m.tool_show(dict(show, mode="popup")) == m.BAD_MODE)
                print(m.tool_show({"mode": "hidden"}) == m.HIDDEN_NEEDS_URL)
                print(m.tool_show({}) == m.NOTHING_TO_HAND_OVER)
                """.trimIndent(),
            )

        assertEquals(List(7) { "True" }.joinToString("\n"), answers)
        assertEquals(
            BrowserCommand.Open("https://example.com/a", BrowserMode.HIDDEN, "r1"),
            consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime),
        )
    }

    @Test
    fun `browser_close leaves a close command, and handing the page over a visible open without an address`() {
        val runtime = folder.newFolder("runtime-close")
        val home = File(File(runtime, "environment/rootfs"), BROWSER_COMMAND_PATH)
        val prelude =
            """
            from pathlib import Path
            m.COMMAND_FILE = Path(r'''${home.absolutePath}''')
            m._new_request_id = lambda: "r2"
            m.CLOSE_TIMEOUT = 0
            m.VISIBLE_OPEN_TIMEOUT = 0
            m._hidden_requests.add("r1")
            open_state = {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1"}}
            m.read_state = lambda: open_state
            """.trimIndent()

        assertEquals("asked the app to close the hidden browser", run(prelude + "\nprint(m.tool_close({}))"))
        assertEquals(BrowserCommand.Close("r2"), consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime))

        assertTrue(run(prelude + "\nprint(m.tool_show({'mode': 'visible'}))").startsWith("asked the app to show the hidden page"))
        assertEquals(
            BrowserCommand.Open(null, BrowserMode.VISIBLE, "r2", ownHidden = "r1"),
            consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime),
        )
        // A visible open closes this agent's hidden page only: it names that one, and no other agent's.
        val url = "https://example.com/b"
        run(prelude + "\nm.tool_show({'url': '$url'})")
        assertEquals(
            BrowserCommand.Open(url, BrowserMode.VISIBLE, "r2", ownHidden = "r1"),
            consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime),
        )
        run(prelude + "\nopen_state['hidden']['requestId'] = 'theirs'\nm.tool_show({'url': '$url'})")
        assertEquals(BrowserCommand.Open(url, BrowserMode.VISIBLE, "r2"), consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime))

        val none = "no hidden browser of this agent's is open, and the Guest Browser is not open: there is nothing to close"
        assertEquals(none, run(prelude + "\nopen_state['hidden'] = None\nprint(m.tool_close({}))"))
        // Another agent's hidden page is not this one's to close or hand over.
        val theirs = prelude + "\nopen_state['hidden']['requestId'] = 'theirs'\n"
        assertEquals(none, run(theirs + "print(m.tool_close({}))"))
        assertEquals("True", run(theirs + "print(m.tool_show({'mode': 'visible'}) == m.NOTHING_TO_HAND_OVER)"))
    }

    /**
     * The Guest Browser on the user's screen is theirs: browser_close never closes it, not even a page the
     * agent opened there or one the user took over with View, and says why instead of leaving a command.
     */
    @Test
    fun `browser_close never closes the Guest Browser on the user's screen`() {
        val answers =
            run(
                choseHidden + "\n" +
                    """
                    def no_command(command):
                        raise AssertionError("browser_close left a command: " + str(command))
                    m._write_command = no_command
                    for state in (
                        {"mode": "visible", "ended": "viewed", "guestBrowserOpen": True, "visibleTargetId": "HID", "viewedRequestId": "r1"},
                        {"mode": "visible", "appOnScreen": False, "offScreen": {"url": "https://a.example/", "targetId": "G", "requestId": "r2"}},
                        {"mode": "visible", "guestBrowserOpen": True, "visibleTargetId": "G"},
                        {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "theirs"}, "guestBrowserOpen": True},
                    ):
                        m.read_state = lambda: state
                        print(m.tool_close({}))
                    """.trimIndent(),
            )

        val lines = answers.lines()
        assertEquals(4, lines.size)
        assertTrue(
            lines[0],
            lines[0].startsWith("no hidden browser of this agent's is open: the user took its page onto their screen with View."),
        )
        assertTrue(lines[1], lines[1].contains("waits off screen and moves onto the user's screen when they come back"))
        lines.forEach { assertTrue(it, it.endsWith(VISIBLE_IS_USERS)) }
    }

    /**
     * The app closes a hidden page left unused for five minutes, often between two batches of one task.
     * The agent's next call opens it again at its last address and says the old page's handles are gone;
     * a call that acted on the old page is not made. A page closed any other way stays closed.
     */
    @Test
    fun `after the idle close the next call reopens the hidden page at its last address`() {
        val url = "https://example.com/a"
        val prelude =
            choseHidden + "\n" +
                """
                calls = []
                state = {"mode": "hidden", "hidden": None, "ended": "idle", "lastRequestId": "r1"}
                m.read_state = lambda: state
                m._hidden_urls["r1"] = "$url"
                def show(args):
                    calls.append(args)
                    state.update({"hidden": {"state": "ready", "targetId": "HID", "requestId": "r1", "url": args["url"]}, "ended": None})
                    return "opened " + args["url"] + " in the hidden browser; the user's screen did not change."
                m.tool_show = show
                for name in ("browser_text", "browser_click", "browser_status"):
                    m.HANDLERS[name] = lambda args, name=name: "ran " + name
                """.trimIndent()
        val reopened = "The hidden browser had closed after five minutes without use, so it was opened again at $url."

        val text = run(prelude + "\nprint(m.run_tool('browser_text', {}))\nprint(calls)")
        assertEquals(listOf("ran browser_text", "[{'mode': 'hidden', 'url': '$url'}]"), text.lines().drop(1))
        assertTrue(text, text.lines().first().startsWith(reopened) && "handles from browser_read" in text)

        val click = run(prelude + "\nprint(m.run_tool('browser_click', {'ref': 'e3'}))")
        assertTrue(
            click,
            click.startsWith(
                reopened,
            ) && click.endsWith("This call was not made: call browser_read, then repeat it if it still makes sense."),
        )
        // Once open again, the next call runs as usual.
        assertEquals("ran browser_text", run(prelude + "\nm.run_tool('browser_text', {})\nprint(m.run_tool('browser_text', {}))"))

        val failed = run(prelude + "\nm.tool_show = lambda args: 'Could not open the page'\nprint(m.run_tool('browser_text', {}))")
        assertEquals(
            "The hidden browser had closed after five minutes without use, and opening it again at $url did not work: " +
                "Could not open the page",
            failed,
        )
        // browser_status describes the closed browser, it does not reopen it.
        assertEquals("ran browser_status\n[]", run(prelude + "\nprint(m.run_tool('browser_status', {}))\nprint(calls)"))
        // Kept closed: a page closed another way, no address, another agent's page that closed (the status is
        // shared), the app back on the visible browser after a chat switch (a server may serve several chats),
        // and a call that reads the chat's preview, which does not need the hidden page.
        val kept =
            listOf(
                "state['ended'] = 'closed_by_user'",
                "state['ended'] = 'renderer_gone'",
                "m._hidden_urls.clear()",
                "state['lastRequestId'] = 'theirs'",
                "state['mode'] = 'visible'",
            )
        assertEquals("ran browser_text\n[]", run(prelude + "\nprint(m.run_tool('browser_text', {'target': 'preview'}))\nprint(calls)"))
        for (change in kept) {
            assertEquals(change, "ran browser_text\n[]", run(prelude + "\n$change\nprint(m.run_tool('browser_text', {}))\nprint(calls)"))
        }
        // One try per close: an app that does not answer is not asked again on every call.
        val twice = "\nm.tool_show = lambda args: calls.append(args) or 'no answer'\nm.run_tool('browser_text', {})\n"
        assertEquals("ran browser_text\n1", run(prelude + twice + "print(m.run_tool('browser_text', {}))\nprint(len(calls))"))
    }

    @Test
    fun `the last address remembered is where the agent's last call left its hidden page`() {
        val answer =
            run(
                choseHidden + "\n" +
                    """
                    m._remember_hidden_url("r1", "https://example.com/a")
                    m._remember_hidden_url("r1", "about:blank")
                    m._remember_hidden_url("r1", None)
                    print(m._hidden_urls.get("r1"))
                    # A click that follows a link: the address after the call counts, not the one before it.
                    state = {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1", "url": "https://example.com/a"}}
                    m.read_state = lambda: state
                    def click(args):
                        state["hidden"] = dict(state["hidden"], url="https://example.com/b")
                        return "clicked: A"
                    m.HANDLERS["browser_click"] = click
                    m.run_tool("browser_click", {"ref": 1})
                    print(m._hidden_urls.get("r1"))
                    # Another agent's page is not this one's to remember.
                    state["hidden"] = {"state": "ready", "targetId": "HID", "requestId": "theirs", "url": "https://example.com/c"}
                    m.run_tool("browser_click", {"ref": 1})
                    print(m._hidden_urls.get("r1"), "theirs" in m._hidden_urls)
                    """.trimIndent(),
            )

        assertEquals("https://example.com/a\nhttps://example.com/b\nhttps://example.com/b False", answer)
    }

    /**
     * A server can serve several chats. Chat B's hidden open that the app answers only after the call gave
     * up still has its address, and an idle close of that page reopens it there, not at chat A's page.
     */
    @Test
    fun `an idle close reopens the page at the address its own request opened`() {
        val answer =
            run(
                """
                m._last_chosen_mode = "hidden"
                m._hidden_requests.add("rA")
                m._remember_hidden_url("rA", "https://a.example/")
                m._write_command = lambda command: "rB"
                m._await_answer = lambda request_id, timeout: None
                print(m.tool_show({"mode": "hidden", "url": "https://b.example/"}) == m.HIDDEN_NOT_OPENED_YET)
                state = {"mode": "hidden", "hidden": None, "ended": "idle", "lastRequestId": "rB"}
                m.read_state = lambda: state
                calls = []
                m.tool_show = lambda args: calls.append(args) or "no answer"
                m.HANDLERS["browser_text"] = lambda args: "ran browser_text"
                m.run_tool("browser_text", {})
                print(calls)
                """.trimIndent(),
            )

        assertEquals("True\n[{'mode': 'hidden', 'url': 'https://b.example/'}]", answer)
    }

    /**
     * A reopen the app answers only after the call gave up: once the page opens, the next call that acts
     * on the old page is not made and says the page loaded afresh, as after a reopen answered in time.
     */
    @Test
    fun `a reopen the app answers late still stops a call made for the old page`() {
        val url = "https://example.com/a"
        val answer =
            run(
                choseHidden + "\n" +
                    """
                    m._hidden_urls["r1"] = "$url"
                    state = {"mode": "hidden", "hidden": None, "ended": "idle", "lastRequestId": "r1"}
                    m.read_state = lambda: state
                    def show(args):
                        m._hidden_requests.add("r2")
                        m._last_hidden_request = "r2"
                        return m.HIDDEN_NOT_OPENED_YET
                    m.tool_show = show
                    for name in ("browser_text", "browser_click", "browser_inspect", "browser_status"):
                        m.HANDLERS[name] = lambda args, name=name: "ran " + name
                    print(m.run_tool("browser_text", {}))
                    state.update({"hidden": {"state": "ready", "targetId": "HID", "requestId": "r2", "url": "$url"}, "ended": None})
                    print(m.run_tool("browser_inspect", {"target": "preview", "ref": 3}))
                    print(m.run_tool("browser_status", {}))
                    print(m.run_tool("browser_click", {"ref": "e3"}))
                    print(m.run_tool("browser_click", {"ref": "e3"}))
                    """.trimIndent(),
            ).lines()

        assertEquals(5, answer.size)
        assertTrue(
            answer[0],
            answer[0].startsWith("The hidden browser had closed after five minutes without use, and opening it again at $url did not work"),
        )
        // Calls that do not use the hidden page run as usual and leave the news for the next one that does.
        assertEquals("ran browser_inspect", answer[1])
        assertEquals("ran browser_status", answer[2])
        assertTrue(
            answer[3],
            answer[3].startsWith("The hidden browser had closed after five minutes without use, so it was opened again at $url.") &&
                answer[3].endsWith("This call was not made: call browser_read, then repeat it if it still makes sense."),
        )
        assertEquals("ran browser_click", answer[4])
    }

    /** The visible open waits for the app's answer: on screen, off screen with the user away, or not yet. */
    @Test
    fun `browser_show visible says where the page opened`() {
        val runtime = folder.newFolder("runtime-visible")
        val home = File(File(runtime, "environment/rootfs"), BROWSER_COMMAND_PATH)
        val answers =
            run(
                """
                from pathlib import Path
                m.COMMAND_FILE = Path(r'''${home.absolutePath}''')
                m._new_request_id = lambda: "r1"
                m._await_load = lambda target_id: None
                m.VISIBLE_OPEN_TIMEOUT = 0
                m.VISIBLE_READY_TIMEOUT = 0
                show = {"url": "https://example.com/a"}
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "r1", "guestBrowserOpen": True, "appOnScreen": True}
                print(m.tool_show(show))
                # Answered, but no Guest Browser shows yet (the app locked): not "on the user's screen".
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "r1", "guestBrowserOpen": False, "appOnScreen": True}
                print(m.tool_show(show).startswith("the app took the request to open https://example.com/a, but the Guest Browser"))
                m.read_state = lambda: {
                    "mode": "visible", "lastRequestId": "r1", "appOnScreen": False, "visibleTargetId": "OFF",
                    "offScreen": {"url": "https://example.com/a", "title": "", "targetId": "OFF", "requestId": "r1"},
                }
                print(m.tool_show(show) == "opened https://example.com/a in the visible browser. " + m.OFF_SCREEN)
                # In front but behind its lock: the page waits off screen, and nobody got a notification.
                m.read_state = lambda: {
                    "mode": "visible", "lastRequestId": "r1", "appOnScreen": True, "visibleTargetId": "OFF",
                    "offScreen": {"url": "https://example.com/a", "title": "", "targetId": "OFF", "requestId": "r1"},
                }
                print(m.tool_show(show).endswith(m.OFF_SCREEN_APP_LOCKED))
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "r1", "appOnScreen": False, "offScreen": None}
                print(m.tool_show(show).startswith("the user is not in the app, and https://example.com/a could not be opened"))
                m.read_state = lambda: {"mode": "visible", "lastRequestId": "older"}
                print(m.tool_show(show).startswith("asked the app to open https://example.com/a; it has not answered yet"))
                # The agent's hidden page, handed over with the user away, stays off screen as the visible one.
                m._hidden_requests.add("h1")
                m.read_state = lambda: {
                    "mode": "visible", "lastRequestId": "r1", "appOnScreen": False, "hidden": {"requestId": "h1", "targetId": "HID"},
                    "offScreen": {"url": "https://example.com/a", "title": "", "targetId": "HID", "requestId": "r1"},
                }
                print(m.tool_show({"mode": "visible"}).endswith(m.OFF_SCREEN))
                """.trimIndent(),
            )

        assertEquals(
            listOf("opened https://example.com/a in the Guest Browser on the user's screen") + List(6) { "True" },
            answers.lines(),
        )
        assertEquals(
            BrowserCommand.Open(null, BrowserMode.VISIBLE, "r1", ownHidden = "h1"),
            consumeBrowserCommand(LocalAgent.CLAUDE_CODE, runtime),
        )
    }

    @Test
    fun `browser_status says which browser is active and when the user took the page over`() {
        val answers =
            run(
                targets + "\n" +
                    """
                    m._find_devtools_socket = lambda: "webview_devtools_remote_1"
                    m.CdpSession.list_targets = lambda self: targets
                    $choseHidden
                    m.read_state = lambda: {"mode": "hidden", "hidden": {"state": "ready", "targetId": "HID", "requestId": "r1"}}
                    print(m.tool_status({}))
                    m.read_state = lambda: {
                        "mode": "visible", "ended": "viewed", "guestBrowserOpen": True, "visibleTargetId": "HID", "viewedRequestId": "r1",
                    }
                    print(m.tool_status({}))
                    m.read_state = lambda: {"mode": "hidden", "hidden": None, "ended": "idle"}
                    print(m.tool_status({}))
                    m._last_chosen_mode = "visible"
                    m.read_state = lambda: {
                        "mode": "visible", "appOnScreen": False, "visibleTargetId": "HID",
                        "offScreen": {"url": "https://hidden.example/", "title": "", "targetId": "HID", "requestId": "r2"},
                    }
                    print(m.tool_status({}))
                    """.trimIndent(),
            )

        assertEquals(
            listOf(
                "active: hidden browser (not on the user's screen)",
                "connected: webview_devtools_remote_1 / page: https://hidden.example/ ()",
                "active: visible browser (the Guest Browser on the user's screen)",
                "connected: webview_devtools_remote_1 / page: https://hidden.example/ ()",
                "The user tapped View: the page is on their screen now, in the Guest Browser, as you left it, and counts " +
                    "as the visible browser. The other browser_* tools still act on it while it stays there.",
                "active: hidden browser / The hidden browser was closed after a few minutes without use. " +
                    "Call browser_show with mode \"hidden\" and a URL to open a new one.",
                "active: visible browser (off screen until the user comes back to the app)",
                "the user is not in the app right now",
                "connected: webview_devtools_remote_1 / page: https://hidden.example/ ()",
            ),
            answers.lines(),
        )
    }

    /** The next chat's agent starts on the visible browser; the agent whose hidden browser closed is told why. */
    @Test
    fun `an agent that chose the hidden browser never lands on the user's page after its chat ended`() {
        val answers =
            run(
                targets + "\n" +
                    """
                    on_screen = '{"attached": true, "visible": true}'
                    guest = [dict(t, description=on_screen) for t in targets if t["id"] == "GUEST"]
                    after = {"mode": "visible", "hidden": None, "ended": "chat_ended", "guestBrowserOpen": True}
                    print(m.choose_page(guest, after)["id"])
                    $choseHidden
                    try:
                        m.choose_page(guest, after)
                    except m.CdpError as error:
                        print(str(error) == m.HIDDEN_ENDED["chat_ended"])
                    viewed = {"mode": "visible", "ended": "viewed", "guestBrowserOpen": True, "visibleTargetId": "GUEST", "viewedRequestId": "r1"}
                    print(m.choose_page(guest, viewed)["id"])
                    """.trimIndent(),
            )

        assertEquals("GUEST\nTrue\nGUEST", answers)
    }

    /** Every listed tool can be called; the only handlers not listed are earlier names kept for old instructions. */
    @Test
    fun `every tool is listed once, and every listed tool has a handler`() {
        val answer =
            run(
                """
                names = [tool["name"] for tool in m.TOOLS]
                print(len(names) == len(set(names)), sorted(names) == sorted(set(m.HANDLERS) - m.LEGACY_NAMES))
                print(all({"name", "description", "inputSchema"} <= set(tool) for tool in m.TOOLS))
                """.trimIndent(),
            )

        assertEquals("True True\nTrue", answer)
    }

    private fun run(code: String): String = runner.run(code)

    private companion object {
        const val VISIBLE_IS_USERS =
            "Leave it as it is; to go on out of sight, call browser_show with mode \"hidden\" and a URL."
    }
}
