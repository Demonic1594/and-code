package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The screen size the browser tools read, on a page wider than the screen. Chrome and Android WebView
 * size innerWidth and innerHeight to the page zoomed all the way out, so a phone 384 CSS px wide
 * reports 1536x2655 there (4 times too big, as a device test found). The tools must use the layout
 * viewport instead: the report, browser_scroll's default distance and browser_check's comparison.
 * The scripts' page code runs under node against a stub of such a page. Skipped without python3 and node.
 */
class BrowserViewportTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPythonAndNode() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
        assumeTrue("needs node", starts("node", "--version"))
    }

    @Test
    fun `the viewport line and browser_scroll use the 384 px screen, not innerWidth's 1536`() {
        val answers = listOf("", "quirks", "novisual").map { mode -> runTools(mode) }

        val expected =
            listOf(
                "viewport: 384x663 CSS px, devicePixelRatio 3.75, scroll 0,0 of height 4000 " +
                    "(browser_click takes CSS px: screenshot px / devicePixelRatio)",
                "scrolled the page to x=0, y=530 of 2738x4000 (view 384x663); call browser_read for what is now in view",
                "scrolled the page to x=307, y=0 of 2738x4000 (view 384x663); call browser_read for what is now in view",
                "scrollBy 0,530.4",
                "scrollBy 307.2,0",
            )
        // Standards mode, quirks mode (the body holds the viewport's size) and a WebView without visualViewport.
        answers.forEach { assertEquals(expected, it.lines()) }
    }

    @Test
    fun `while the user has zoomed in, the default scroll moves most of what is shown, in the page's own px`() {
        val answer = runTools("zoomed")

        assertEquals(
            listOf(
                "viewport: 384x663 CSS px, devicePixelRatio 3.75, scroll 0,0 of height 4000 " +
                    "(browser_click takes CSS px: screenshot px / devicePixelRatio)",
                "scrollBy 0,265.6",
            ),
            answer.lines().filter { it.startsWith("viewport") || it.startsWith("scrollBy 0") },
        )
    }

    @Test
    fun `a click beyond the 384 px screen is refused, though it is inside innerWidth`() {
        val answer = runTools("", "print(m.tool_click({'x': 1000, 'y': 100}))")

        assertEquals(
            "no element: (1000, 100) is outside the visible viewport. Use browser_scroll to bring the target into view. " +
                "viewport: 384x663 CSS px, devicePixelRatio 3.75, scroll 0,0 of height 4000 " +
                "(browser_click takes CSS px: screenshot px / devicePixelRatio)",
            answer.lines().first(),
        )
    }

    @Test
    fun `browser_check compares the page's width with the 384 px screen`() {
        val layout = runAgentLayout()

        assertEquals("""{"width":384,"height":663} 2738 div#wide""", layout)
        // Zoomed in, the page and its boxes are still measured in the 384 px layout viewport, so is the screen.
        assertEquals(layout, runAgentLayout(zoomed = true))
        val report =
            runner.run(
                """
                import json
                view, page, wide = '$layout'.split(' ')
                print(m.format_check({"url": "http://127.0.0.1:8080/", "layout": {"viewport": json.loads(view), "pageWidth": int(page),
                    "wide": [{"path": wide, "left": 8, "right": 1808, "width": 1800}], "images": [], "viewportTag": True,
                    "taps": [], "tapCount": 0, "empty": False, "scanned": 3}}, "not reloaded", None))
                """.trimIndent(),
            )
        assertEquals(true, report.contains("screen 384x663 CSS px"))
        assertEquals(true, report.contains("the page is 2738 px wide on a 384 px screen, so it scrolls sideways"))
    }

    /** Runs the tools against the stub page in [mode], printing the viewport line, two scrolls and what the page saw. */
    private fun runTools(
        mode: String,
        extra: String = "",
    ): String {
        val page = stubPage
        return runner.run(
            """
            import json, subprocess
            log = []
            class Page:
                def call(self, method, **params):
                    done = subprocess.run(["node", r'''${page.absolutePath}''', "$mode"], input=params["expression"],
                                          capture_output=True, text=True, check=True)
                    out = json.loads(done.stdout)
                    log.extend(out["log"])
                    return {"result": {"value": out["value"]}}
                def close(self):
                    pass
            class Session:
                def open_page_session(self):
                    return Page()
            m._session = lambda: Session()
            $extra
            print(m._viewport_line(m._viewport(Page())))
            print(m.tool_scroll({"direction": "down"}))
            print(m.tool_scroll({"direction": "right"}))
            print("\n".join(line for line in log if line.startswith("scrollBy")))
            """.trimIndent(),
        )
    }

    /**
     * A page 384x663 CSS px on screen at device pixel ratio 3.75, laid out with an 1800 px block so it
     * is 2738 px wide, where innerWidth and innerHeight say 1536x2655. Reads an expression on stdin and
     * prints its value and the scrolls and hit tests it made. "quirks" puts the viewport's size on the
     * body, "novisual" leaves visualViewport out and "zoomed" has the user zoomed in to twice the size.
     */
    private val stubPage: File by lazy {
        folder.newFile("page.js").apply {
            writeText(
                """
                const vm = require('vm');
                const expr = require('fs').readFileSync(0, 'utf8');
                const mode = process.argv[2] || '';
                const log = [];
                const viewport = { clientWidth: 384, clientHeight: 663, scrollWidth: 2738, scrollHeight: 4000 };
                const tall = { clientWidth: 384, clientHeight: 4000, scrollWidth: 2738, scrollHeight: 4000 };
                const page = {
                  innerWidth: 1536, innerHeight: 2655, devicePixelRatio: 3.75, scrollX: 0, scrollY: 0, JSON, Math,
                  getComputedStyle: () => ({ overflowX: 'visible', overflowY: 'visible' }),
                  scrollBy(o) { log.push('scrollBy ' + o.left + ',' + o.top); page.scrollX += o.left; page.scrollY += o.top; },
                  document: {
                    compatMode: mode === 'quirks' ? 'BackCompat' : 'CSS1Compat',
                    documentElement: mode === 'quirks' ? tall : viewport,
                    body: mode === 'quirks' ? viewport : tall,
                    elementFromPoint(x, y) { log.push('elementFromPoint ' + x + ',' + y); return null; },
                  },
                };
                page.document.scrollingElement = page.document.documentElement;
                if (mode === 'zoomed') page.visualViewport = { width: 192, height: 331.5, scale: 2 };
                else if (mode !== 'novisual') page.visualViewport = { width: 384, height: 663, scale: 1 };
                page.window = page;
                vm.createContext(page);
                console.log(JSON.stringify({ value: vm.runInContext(expr, page), log }));
                """.trimIndent(),
            )
        }
    }

    /** Runs the page agent's agentLayout on the same overflowing page: its screen, page width and first wide element. */
    private fun runAgentLayout(zoomed: Boolean = false): String {
        val visual = if (zoomed) "{ width: 192, height: 331.5, scale: 2 }" else "{ width: 384, height: 663, scale: 1 }"
        val agent =
            listOf("src/main/assets/devtools/andcode-devtools.js", "app/src/main/assets/devtools/andcode-devtools.js")
                .map(::File)
                .first { it.isFile }
        val probe =
            folder.newFile().apply {
                writeText(
                    """
                    const vm = require('vm');
                    const source = require('fs').readFileSync(process.argv[2], 'utf8');
                    const quiet = {};
                    ['log', 'info', 'warn', 'error', 'debug', 'trace', 'table', 'dir', 'assert', 'count', 'time',
                     'timeEnd', 'group', 'groupCollapsed', 'groupEnd', 'clear'].forEach((name) => { quiet[name] = () => {}; });
                    function box(left, width) { return { left, right: left + width, top: 0, bottom: 20, width, height: 20 }; }
                    const wide = { tagName: 'DIV', id: 'wide', nodeType: 1, getAttribute: () => null, hasAttribute: () => false,
                                   getBoundingClientRect: () => box(8, 1800) };
                    const body = { tagName: 'BODY', nodeType: 1, scrollWidth: 2738, innerText: 'x', getAttribute: () => null,
                                   getElementsByTagName: () => [wide], querySelector: () => null, getBoundingClientRect: () => box(0, 384) };
                    wide.parentElement = body;
                    const page = {
                      console: quiet, location: { href: 'http://127.0.0.1:8080/' }, performance: { now: () => 1 },
                      setTimeout: () => 0, Date, JSON, Math, String, Number, Array, Object, Error, Promise, Map, Set, RegExp, URL,
                      addEventListener() {}, Request: function () {}, navigator: {}, fetch: () => Promise.reject(new Error('x')),
                      innerWidth: 1536, innerHeight: 2655, visualViewport: $visual,
                      getComputedStyle: () => ({ position: 'static', overflowX: 'visible', visibility: 'visible' }),
                      document: {
                        title: 'Wide', addEventListener() {}, compatMode: 'CSS1Compat', body,
                        documentElement: { clientWidth: 384, clientHeight: 663, scrollWidth: 2738 },
                        querySelector: () => ({}),
                      },
                    };
                    page.window = page;
                    page.top = page;
                    vm.createContext(page);
                    vm.runInContext(source, page);
                    const data = JSON.parse(page.__andcodeDT.agentCheck()).layout;
                    if (data.error) throw new Error(data.error);
                    console.log(JSON.stringify(data.viewport) + ' ' + data.pageWidth + ' ' + data.wide[0].path);
                    """.trimIndent(),
                )
            }
        val process = ProcessBuilder("node", probe.absolutePath, agent.absolutePath).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
        return output.trim()
    }

    private fun starts(vararg command: String): Boolean =
        runCatching { ProcessBuilder(*command).start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
}
