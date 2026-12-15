package com.yugahashimoto.andcode.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * browser_text on a page that hides most of its text, like a mobile encyclopedia article whose
 * sections start collapsed. It reads what is shown, says how much it left out and reads the rest
 * with include_hidden. The script's page code runs under node against a stub of such a page.
 * Skipped without python3 and node.
 */
class BrowserTextHiddenTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val runner by lazy { BrowserMcpScriptRunner(folder) }

    @Before
    fun needsPythonAndNode() {
        assumeTrue("needs python3", BrowserMcpScriptRunner.pythonStarts())
        assumeTrue(
            "needs node",
            runCatching { ProcessBuilder("node", "--version").start().waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false),
        )
    }

    @Test
    fun `the reply says how much text is hidden, and include_hidden reads it`() {
        val shown = text("{}").lines()

        assertEquals(listOf("Paris - https://example.org/wiki/Paris", "Paris", "", "Paris is a city.", "", "History"), shown.take(6))
        assertEquals(
            "... 1281 of the 1313 characters of text here are not shown (collapsed sections, closed <details>, display: none), " +
                "so they are not above; call browser_text with include_hidden: true to read them too, or tap what expands them",
            shown.last(),
        )

        val all = text("{'include_hidden': True, 'max_chars': 300}").lines()
        assertEquals("Paris - https://example.org/wiki/Paris (hidden text included)", all.first())
        assertTrue(all[7], all[7].startsWith("Paris is the capital of France."))
        assertTrue(all.joinToString("\n"), "var secret" !in all.joinToString("\n"))
        assertEquals("... 1013 more characters; call browser_text with offset=300, include_hidden: true for the next part", all.last())
    }

    @Test
    fun `an inline SVG's style sheet is not text`() {
        // SVG elements keep their tag names in lower case.
        val answer = text("{'include_hidden': True}", article = "Short.", svgStyle = SVG_STYLE)

        assertTrue(answer, "fill" !in answer)
        assertTrue(answer, "not shown" !in text("{}", article = "Short.", svgStyle = SVG_STYLE))
    }

    @Test
    fun `a few hidden menus are not worth a line`() {
        val answer = text("{}", article = "Short.")

        assertTrue(answer, "not shown" !in answer)
    }

    private fun text(
        args: String,
        article: String = "Paris is the capital of France. ".repeat(40).trim(),
        svgStyle: String = "",
    ): String {
        val page = stub(article, svgStyle)
        return runner.run(
            """
            import subprocess
            class Page:
                def call(self, method, **params):
                    done = subprocess.run(["node", r'''${page.absolutePath}'''], input=params["expression"],
                                          capture_output=True, text=True, check=True)
                    return {"result": {"value": done.stdout.strip()}}
                def close(self):
                    pass
            class Session:
                def open_page_session(self):
                    return Page()
            m._session = lambda: Session()
            print(m.tool_text($args))
            """.trimIndent(),
        )
    }

    /**
     * A body with a heading, a paragraph, a script, an inline SVG with [svgStyle] and a closed <details>
     * holding [article]; innerText has only what shows.
     */
    private fun stub(
        article: String,
        svgStyle: String,
    ): File =
        folder.newFile().apply {
            writeText(
                """
                const vm = require('vm');
                const expr = require('fs').readFileSync(0, 'utf8');
                function el(tag, kids, shownText) {
                  const node = { nodeType: 1, tagName: tag, firstChild: null, nextSibling: null, innerText: shownText };
                  let prev = null;
                  for (const kid of kids) { if (prev) prev.nextSibling = kid; else node.firstChild = kid; prev = kid; }
                  return node;
                }
                const t = (value) => ({ nodeType: 3, nodeValue: value, nextSibling: null });
                const body = el('BODY', [
                  el('H1', [t('Paris')]),
                  el('P', [t('Paris is a city.')]),
                  el('SCRIPT', [t('var secret = 1;')]),
                  el('svg', [el('style', [t('$svgStyle')])]),
                  el('DETAILS', [el('SUMMARY', [t('History')]), el('SECTION', [t('$article')])]),
                ], 'Paris\n\nParis is a city.\n\nHistory');
                const page = { JSON, Math, String, location: { href: 'https://example.org/wiki/Paris' },
                  document: { title: 'Paris', body, querySelector: () => null } };
                vm.createContext(page);
                console.log(vm.runInContext(expr, page));
                """.trimIndent(),
            )
        }

    private companion object {
        // An inline SVG's style sheet, long enough to count as hidden text if it were taken for text.
        val SVG_STYLE = ".a { fill: red } ".repeat(30)
    }
}
