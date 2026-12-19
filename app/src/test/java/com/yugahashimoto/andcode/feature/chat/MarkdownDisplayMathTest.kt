package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.text.style.BaselineShift
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The display formulas `MarkdownLite.parse` draws, and the delimiters it leaves as text. */
class MarkdownDisplayMathTest {
    @Test
    fun `display math separates a paragraph from a following table`() {
        val blocks = MarkdownLite.parse("MDP\n\\[\nM=(S,A,P,R,\\gamma)\n\\]\n| symbol | meaning |\n| --- | --- |\n| γ | discount |")
        assertTrue(blocks.first() is MarkdownBlock.Paragraph)
        assertEquals("M=(S,A,P,R,γ)", (blocks[1] as MarkdownBlock.DisplayMath).formula.text)
        assertTrue(blocks[2] is MarkdownBlock.Table)
    }

    @Test
    fun `return formula preserves script ranges and ellipsis`() {
        val source = "\\[\nG_t=R_{t+1}+\\gamma R_{t+2}+\\gamma^2R_{t+3}+\\cdots\n\\]"
        val math = (MarkdownLite.parse(source).single() as MarkdownBlock.DisplayMath).formula
        assertEquals("Gt=Rt+1+γ Rt+2+γ2Rt+3+⋯", math.text)
        assertEquals(listOf("t", "t+1", "t+2", "2", "t+3"), math.spanStyles.map { math.text.substring(it.start, it.end) })
        math.spanStyles.forEachIndexed { index, range ->
            assertEquals(if (index == 3) BaselineShift.Superscript else BaselineShift.Subscript, range.item.baselineShift)
        }
    }

    @Test
    fun `oversized math uses the bounded paragraph path without losing the full message`() {
        val body = "x".repeat(MAX_CHAT_DISPLAY_CHARS - 2) + "_1"
        assertTrue(MarkdownLite.parse("\\[\n$body\n\\]").single() is MarkdownBlock.DisplayMath)
        val source = "\\[\n${body}x\n\\]"
        val paragraph = MarkdownLite.parse(source).single() as MarkdownBlock.Paragraph
        val text = paragraph.inlines.single().text
        assertEquals("[\n${body}x\n]", text)
        assertTrue(boundTextForDisplay(text).shortened)
    }

    @Test
    fun `escaped brackets shell and prices remain literal`() {
        // CommonMark reads `\[` and `\]` as the brackets themselves; the rest of the line stays as it was.
        for (source in listOf("""\[a-z\]""", "$$ echo $$", "echo $$", "Cost $10 and $20", "$$\nhello-world\n$$")) {
            assertEquals(
                MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(source.replace("\\[", "[").replace("\\]", "]")))),
                MarkdownLite.parse(source).single(),
            )
        }
    }

    @Test
    fun `unsupported expressions keep the whole source`() {
        for (body in listOf("""\frac{a}{b}""", "x_{2", "x_i^2", "x^{a_b}", """\gamma+\unknown""", "x^2!")) {
            val source = "\\[\n$body\n\\]"
            assertEquals(MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain("[\n$body\n]"))), MarkdownLite.parse(source).single())
        }
    }

    @Test
    fun `a closing dollar delimiter cannot pair with the next opening delimiter after fallback`() {
        val prose = "where x_1 is the input"
        for (body in listOf("\\frac{a}{b}", "x_i^2", "a\nb")) {
            val prefix = "$$\n$body\n$$\n$prose"
            val blocks = MarkdownLite.parse("$prefix\n$$\ny_2\n$$")
            assertEquals(2, blocks.size)
            assertEquals(MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(prefix))), blocks.first())
            assertEquals("y2", (blocks.last() as MarkdownBlock.DisplayMath).formula.text)
        }
    }

    @Test
    fun `fenced dollars do not change pairing and Markdown still works inside fallback`() {
        val blocks = MarkdownLite.parse("```\n$$\n```\n$$\n- x_1\n$$\nwhere x_1 is the input\n$$\ny_2\n$$\n$$\nz^3\n$$")
        assertEquals(MarkdownBlock.CodeBlock("$$"), blocks.first())
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        assertEquals(listOf("y2", "z3"), blocks.filterIsInstance<MarkdownBlock.DisplayMath>().map { it.formula.text })
    }

    @Test
    fun `unmatched dollar does not suppress independent bracket math`() {
        val blocks = MarkdownLite.parse("$$\n\n\\[\nx^2\n\\]")
        assertTrue(blocks.last() is MarkdownBlock.DisplayMath)
    }

    @Test
    fun `partial output stays plain until the closing delimiter is complete`() {
        val source = "\\[\nx_1\n\\]"
        for (end in 1 until source.length) {
            assertTrue(MarkdownLite.parse(source.take(end)).none { it is MarkdownBlock.DisplayMath })
        }
        assertTrue(MarkdownLite.parse(source).single() is MarkdownBlock.DisplayMath)
        assertTrue(MarkdownLite.parse("  $$\r\nx^2\r\n  $$").single() is MarkdownBlock.DisplayMath)
        assertEquals(MarkdownBlock.CodeBlock(source), MarkdownLite.parse("```\n$source\n```").single())
    }

    @Test
    fun `unmatched delimiters do not consume adjacent markdown`() {
        // A table cannot begin inside a list item without a blank line before it, so there is one.
        val blocks = MarkdownLite.parse("\\[\n# Heading\n- x_1\n\n| a | b |\n| --- | --- |\n| 1 | 2 |\n\n\\]")
        assertTrue(blocks[1] is MarkdownBlock.Heading)
        assertTrue(blocks[2] is MarkdownBlock.BulletList)
        assertTrue(blocks[3] is MarkdownBlock.Table)
        assertTrue(blocks.last() is MarkdownBlock.Paragraph)
        assertTrue(MarkdownLite.parse("$$\n- x_1\n$$")[1] is MarkdownBlock.BulletList)
        assertTrue(MarkdownLite.parse("$$\n> x_1\n$$")[1] is MarkdownBlock.Blockquote)
        assertTrue(MarkdownLite.parse("$$\n1. x_1\n$$")[1] is MarkdownBlock.OrderedList)
    }

    @Test
    fun `a formula indented as code stays code`() {
        assertTrue(MarkdownLite.parse("    \\[\n    x^2\n    \\]").single() is MarkdownBlock.CodeBlock)
    }

    @Test
    fun `a formula inside a list item stays in the item, and the list is not split`() {
        val source = "- The equation:\n  $$\n  x^2\n  $$\n  where x is the input\n- next"

        val list = MarkdownLite.parse(source).single() as MarkdownBlock.BulletList

        assertEquals(2, list.items.size)
        val children = list.items.first().children
        assertEquals("x2", (children.first() as MarkdownBlock.DisplayMath).formula.text)
        assertTrue(children.last() is MarkdownBlock.Paragraph)
    }

    @Test
    fun `a link reference and a footnote defined across a formula still count`() {
        val link = MarkdownLite.parse("[ref]: http://example.com\n\n$$\nG_t\n$$\n\nSee [ref]")
        assertTrue(link.first() is MarkdownBlock.DisplayMath)
        val resolved = (link.last() as MarkdownBlock.Paragraph).inlines.last()
        assertEquals(MarkdownInline.Link("ref", "http://example.com"), resolved)

        val note = MarkdownLite.parse("Text[^1]\n\n$$\nG_t\n$$\n\n[^1]: The note")
        assertEquals("Text[1]", (note.first() as MarkdownBlock.Paragraph).inlines.single().text)
        assertEquals("Gt", (note[1] as MarkdownBlock.DisplayMath).formula.text)
        assertTrue(note.last() is MarkdownBlock.Footnote)
    }

    @Test
    fun `a dollar delimiter in code is not remembered as an opener`() {
        val blocks = MarkdownLite.parse("text\n\n    $$\n    x^2\n\n$$\ny_1\n$$")

        assertTrue(blocks[1] is MarkdownBlock.CodeBlock)
        assertEquals("y1", (blocks.last() as MarkdownBlock.DisplayMath).formula.text)
    }

    @Test
    fun `a fence indented inside a list item still keeps its content out`() {
        val list = MarkdownLite.parse("- e:\n\n    ```\n  $$\n  x^2\n  $$\n    ```").single() as MarkdownBlock.BulletList

        assertEquals("$$\nx^2\n$$", (list.items.single().children.single() as MarkdownBlock.CodeBlock).code)
    }

    @Test
    fun `a stand-in the parser did not keep as a block of its own is put back as the lines it replaced`() {
        // An HTML block open above the formula takes the stand-in line in.
        val insideHtml = "<div>\n$$\nx^2\n$$\n</div>"
        val html = MarkdownLite.parse(insideHtml).single() as MarkdownBlock.Paragraph
        assertEquals(insideHtml, html.inlines.single().text)

        // A fence that opens on a list item's own line is a fence for the parser, and holds the line as code.
        val fenceOnTheMarker = "- ```\n  $$\n  x^2\n  $$\n  ```"
        val item = MarkdownLite.parse(fenceOnTheMarker).single() as MarkdownBlock.BulletList
        assertEquals("$$\nx^2\n$$", (item.items.single().children.single() as MarkdownBlock.CodeBlock).code)

        // The same inside an item, where the parser takes the item's own indentation away.
        val htmlInItem = "- <div>\n  $$\n  x^2\n  $$"
        val inItem = (MarkdownLite.parse(htmlInItem).single() as MarkdownBlock.BulletList).items.single().children
        assertEquals("<div>\n$$\nx^2\n$$", (inItem.single() as MarkdownBlock.Paragraph).inlines.single().text)

        // A fence line indented as code closes the fence for the look over the lines, and not for the parser.
        val closedEarlySource = "```\ncode\n    ```\n$$\nx^2\n$$\n```"
        val closedEarly = MarkdownLite.parse(closedEarlySource).single() as MarkdownBlock.CodeBlock
        assertEquals("code\n    ```\n$$\nx^2\n$$", closedEarly.code)
        val openedInCodeSource = "    ```\n```\n$$\ny_1\n$$"
        val openedInCode = MarkdownLite.parse(openedInCodeSource).last() as MarkdownBlock.CodeBlock
        assertEquals("$$\ny_1\n$$", openedInCode.code)

        for (source in listOf(insideHtml, fenceOnTheMarker, htmlInItem, closedEarlySource, openedInCodeSource)) {
            assertFalse("nothing of the mechanism shows", textOf(MarkdownLite.parse(source)).contains("andcode-display-math"))
        }
    }

    /** Every character a copy of [blocks] would carry, at every depth. */
    private fun textOf(blocks: List<MarkdownBlock>): String =
        blocks.joinToString("\n") { block ->
            when (block) {
                is MarkdownBlock.Paragraph -> block.inlines.joinToString("") { it.text }
                is MarkdownBlock.CodeBlock -> block.code
                is MarkdownBlock.BulletList ->
                    block.items.joinToString("\n") { it.inlines.joinToString("") { inline -> inline.text } + "\n" + textOf(it.children) }
                else -> ""
            }
        }
}
