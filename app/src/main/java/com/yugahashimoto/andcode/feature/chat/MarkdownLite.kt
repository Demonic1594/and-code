package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.text.AnnotatedString
import org.commonmark.ext.footnotes.FootnotesExtension
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.parser.Parser

sealed interface MarkdownInline {
    val text: String

    data class Plain(override val text: String) : MarkdownInline

    /**
     * Emphasis carries its own parsed children rather than a flat string so a link (or code) nested
     * inside it - e.g. `**http://localhost:4200**` - is still recognized, and rendered clickable,
     * instead of being swallowed as opaque bold text.
     */
    data class Bold(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Italic(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Strikethrough(val inlines: List<MarkdownInline>) : MarkdownInline {
        override val text: String get() = inlines.joinToString("") { it.text }
    }

    data class Code(override val text: String) : MarkdownInline

    data class Link(override val text: String, val url: String) : MarkdownInline

    data class Image(override val text: String, val url: String) : MarkdownInline
}

/** A list item: its first paragraph, a task box when it has one, and any blocks nested under it. */
data class MarkdownListItem(
    val inlines: List<MarkdownInline>,
    val checked: Boolean? = null,
    val children: List<MarkdownBlock> = emptyList(),
)

enum class MarkdownAlign { LEFT, CENTER, RIGHT }

sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock

    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock

    /** A display formula that stood between its own delimiter lines, drawn by [renderDisplayMath]. */
    data class DisplayMath(val formula: AnnotatedString) : MarkdownBlock

    data class CodeBlock(val code: String, val language: String? = null) : MarkdownBlock

    data class BulletList(val items: List<MarkdownListItem>) : MarkdownBlock

    /** [start] is the first item's number: what the source gave, or later for a long list split into pieces. */
    data class OrderedList(val items: List<MarkdownListItem>, val start: Int = 1) : MarkdownBlock

    data class Blockquote(val blocks: List<MarkdownBlock>) : MarkdownBlock

    /** [alignments] has one entry per column; null where the separator row set none. */
    data class Table(
        val headers: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>,
        val alignments: List<MarkdownAlign?> = emptyList(),
    ) : MarkdownBlock

    /** A footnote's text, shown where the source defines it (usually the end). */
    data class Footnote(val label: String, val blocks: List<MarkdownBlock>) : MarkdownBlock

    data object HorizontalRule : MarkdownBlock
}

object MarkdownLite {
    /**
     * The whole-document parser, for what an agent writes and for Markdown files: CommonMark with
     * GitHub's tables, strikethrough and task lists, and footnotes. Built once; a commonmark-java
     * parser is safe to share between threads. Bare URLs are linked by [linkBareUrls], not by the
     * parser's autolink extension, which reads on to the next space and so swallows the Japanese or
     * Chinese text that follows a URL with no space between.
     */
    private val documentParser: Parser =
        Parser
            .builder()
            .extensions(
                listOf(
                    TablesExtension.create(),
                    // Two tildes only, as before: "PROGRA~1 and PROGRA~2" is not struck through.
                    StrikethroughExtension.builder().requireTwoTildes(true).build(),
                    TaskListItemsExtension.create(),
                    FootnotesExtension.create(),
                ),
            ).build()

    private val bareUrlRegex = Regex("(?<![\\w@])(https?://[A-Za-z0-9][A-Za-z0-9._~:/?#\\[\\]@!&'()*+,;=%-]*)")

    /**
     * [text] with each bare http(s) URL in it as a link, trimmed of trailing punctuation (a sentence's
     * full stop, a closing bracket the URL did not open). Only ASCII URL characters count, so a URL
     * ends where text in another script starts.
     */
    internal fun linkBareUrls(text: String): List<MarkdownInline> {
        val result = mutableListOf<MarkdownInline>()
        var lastIndex = 0
        // One Matcher for the whole string rather than Regex.findAll, which allocates a new Matcher
        // for every match. On Android each Matcher construction copies the input into ICU, so a long
        // message with many URLs became O(length x matches) on the main thread.
        val matcher = bareUrlRegex.toPattern().matcher(text)
        while (matcher.find()) {
            val url = trimUrlTail(matcher.group())
            if (url.isEmpty()) continue
            val start = matcher.start()
            if (start > lastIndex) result += MarkdownInline.Plain(text.substring(lastIndex, start))
            result += MarkdownInline.Link(url, url)
            lastIndex = start + url.length
        }
        if (lastIndex < text.length) result += MarkdownInline.Plain(text.substring(lastIndex))
        return result
    }

    fun parse(source: String): List<MarkdownBlock> =
        try {
            withDisplayMath(source)
        } catch (e: IllegalArgumentException) {
            // The parser refuses some extreme input (a table of over a million cells); show it as text
            // rather than let the exception escape composition, in pieces a lazy list can lay out.
            source.lines().chunked(LAZY_CODE_LINES).map { MarkdownBlock.Paragraph(listOf(MarkdownInline.Plain(it.joinToString("\n")))) }
        }

    private val orderedItemRegex = Regex("^\\d+\\.\\s+")

    /** What a line put in place of a display formula starts and ends with; between them, a tag and the formula's number. */
    private const val MARKER_START = "<!--andcode-display-math:"
    private const val MARKER_END = "-->"

    /**
     * [source] parsed, with each display formula as a block of its own. CommonMark has no math, so a
     * formula that stood between its own delimiter lines would come out of it as a paragraph. Each
     * such block is replaced, before the parser sees the source, by one line that stands for it. The
     * parser then sees one whole document, which matters: a link reference or a footnote defined
     * across a formula still counts, and a formula inside a list item stays in the item. The line is
     * swapped for the formula afterwards, wherever the parser put it.
     *
     * A block is a `$$` or a `\[` line, one line of formula, and the matching `$$` or `\]` two lines
     * below, which [renderDisplayMath] can draw. The opening delimiter may be indented by up to three
     * spaces; further in, it is code. Anything else is left to the parser as text: in a coding chat a
     * `$$` is as likely to be a shell prompt, and a `\[` a regex bracket.
     *
     * The `$$` that opened a block the renderer could not draw is remembered, so the `$$` that closed
     * it never opens the next one. A `$$` that stands where no formula could start is not remembered.
     * Nothing from a code fence to its close is looked at, at any indentation.
     *
     * The parser keeps a stand-in as a block of its own nearly always, and only then is it swapped for
     * the formula. Where it does not (an HTML block open above it takes the line in; a code fence the
     * look over the lines did not see holds it), the stand-in is put back as the three lines it
     * replaced, which is what the parser made of them before there were formulas. So nothing of this
     * can show.
     */
    private fun withDisplayMath(source: String): List<MarkdownBlock> {
        val lines = source.split("\n")
        val formulas = mutableListOf<AnnotatedString>()
        val originals = mutableListOf<List<String>>()
        val marked = ArrayList<String>(lines.size)
        // The tag ties a stand-in line to this source, so nothing a user types can stand in for a formula.
        val tag = source.hashCode()
        var pendingDollars = false
        var fence: Pair<Char, Int>? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val open = fence
            val run = line.trim().takeWhile { it == '`' || it == '~' }
            var step = 1
            when {
                open != null -> if (closesFence(run, open, line.trim())) fence = null
                opensFence(run, line.trim().drop(run.length)) -> fence = run[0] to run.length
                else -> {
                    val closingDollar = pendingDollars && line.trim() == "$$"
                    val math = if (closingDollar) null else displayMath(lines, i)
                    if (closingDollar) {
                        pendingDollars = false
                    } else if (math != null) {
                        formulas += math
                        originals += lines.subList(i, i + 3)
                        marked += line.takeWhile { it == ' ' } + MARKER_START + tag + ":" + formulas.lastIndex + MARKER_END
                        step = 3
                    } else if (closingDelimiterFor(line) == "$$") {
                        pendingDollars = true
                    }
                }
            }
            if (step == 1) marked += line
            i += step
        }
        val parsed = CommonMarkMapper.blocks(documentParser.parse(marked.joinToString("\n")))
        return withFormulas(parsed, StandIns(tag, formulas, originals))
    }

    /** Whether [run], followed by [rest], opens a fence: three or more of one character, and for backticks no backtick after them. */
    private fun opensFence(
        run: String,
        rest: String,
    ): Boolean = run.length >= 3 && (run[0] != '`' || rest.none { it == '`' })

    /** Whether [run], the whole of a trimmed line, closes the fence [open] opened: the same character, at least as long. */
    private fun closesFence(
        run: String,
        open: Pair<Char, Int>,
        trimmed: String,
    ): Boolean = run.length >= open.second && run[0] == open.first && run == trimmed

    /**
     * The formula between the delimiter line at [start] and the one two lines below it, or null. A
     * line that would start a list is no formula.
     */
    private fun displayMath(
        lines: List<String>,
        start: Int,
    ): AnnotatedString? {
        val close = closingDelimiterFor(lines[start]) ?: return null
        val body = lines.getOrNull(start + 1)?.trim() ?: return null
        if (lines.getOrNull(start + 2)?.trim() != close) return null
        val aFormula = !body.startsWith("- ") && !body.startsWith(">") && !orderedItemRegex.containsMatchIn(body)
        return if (aFormula) renderDisplayMath(body) else null
    }

    /**
     * The line that closes a formula the [line] opens, or null when it opens none. The opening line
     * may be indented by up to three spaces, which CommonMark does not hold against a paragraph
     * either; further in, or after a tab, it is code.
     */
    private fun closingDelimiterFor(line: String): String? {
        val before = line.takeWhile { it == ' ' || it == '\t' }
        val codeIndented = before.length != before.count { it == ' ' } || before.length > 3
        if (codeIndented) return null
        return when (line.trim()) {
            "\\[" -> "\\]"
            "$$" -> "$$"
            else -> null
        }
    }

    /** [blocks] with each paragraph that stands for a formula replaced by it, and any stand-in left in text put back. */
    private fun withFormulas(
        blocks: List<MarkdownBlock>,
        standIns: StandIns,
    ): List<MarkdownBlock> =
        blocks.map { block ->
            when (block) {
                is MarkdownBlock.Paragraph ->
                    standIns.formulaFor(block)
                        ?: block.takeIf { !it.holdsStandIn() }
                        ?: block.copy(inlines = standIns.restoredInlines(block.inlines))
                is MarkdownBlock.CodeBlock ->
                    if (block.code.contains(MARKER_START)) block.copy(code = standIns.restoredText(block.code)) else block
                is MarkdownBlock.Blockquote -> block.copy(blocks = withFormulas(block.blocks, standIns))
                is MarkdownBlock.BulletList -> block.copy(items = itemsWithFormulas(block.items, standIns))
                is MarkdownBlock.OrderedList -> block.copy(items = itemsWithFormulas(block.items, standIns))
                is MarkdownBlock.Footnote -> block.copy(blocks = withFormulas(block.blocks, standIns))
                else -> block
            }
        }

    /** List items with the formulas put back under each item. Not an overload of the one above: the two erase alike. */
    private fun itemsWithFormulas(
        items: List<MarkdownListItem>,
        standIns: StandIns,
    ): List<MarkdownListItem> = items.map { it.copy(children = withFormulas(it.children, standIns)) }

    /** Whether any text of [inlines] holds a stand-in line, at any depth of emphasis. */
    private fun MarkdownBlock.Paragraph.holdsStandIn(): Boolean = inlines.any { it.holdsStandIn() }

    private fun MarkdownInline.holdsStandIn(): Boolean =
        when (this) {
            is MarkdownInline.Plain -> text.contains(MARKER_START)
            is MarkdownInline.Bold -> inlines.any { it.holdsStandIn() }
            is MarkdownInline.Italic -> inlines.any { it.holdsStandIn() }
            is MarkdownInline.Strikethrough -> inlines.any { it.holdsStandIn() }
            else -> false
        }

    /**
     * The stand-in lines put in place of one source's display formulas, and what puts the formulas
     * back once the parser is done.
     */
    private class StandIns(
        /** The source's hash, in every stand-in: nothing a user types can be one. */
        val tag: Int,
        val formulas: List<AnnotatedString>,
        /** For each formula, the three lines it replaced. */
        val originals: List<List<String>>,
    ) {
        /** A stand-in that is a whole trimmed text. */
        private val alone = Regex(Regex.escape(MARKER_START + tag + ":") + "(\\d+)" + Regex.escape(MARKER_END))

        /**
         * A stand-in on a line of its own, and the blanks before it: what the parser left of the
         * formula's indentation once it had taken the container's own away.
         */
        private val onALine = Regex("([ \\t]*)" + alone.pattern + "[ \\t]*")

        /** The formula [paragraph] stands for, or null when it is none of these stand-ins. */
        fun formulaFor(paragraph: MarkdownBlock.Paragraph): MarkdownBlock.DisplayMath? {
            val text = (paragraph.inlines.singleOrNull() as? MarkdownInline.Plain)?.text?.trim() ?: return null
            val number = alone.matchEntire(text)?.groupValues?.get(1)?.toIntOrNull()
            return number?.let { formulas.getOrNull(it) }?.let { MarkdownBlock.DisplayMath(it) }
        }

        /** [inlines] with each stand-in in their text put back as the lines it replaced. */
        fun restoredInlines(inlines: List<MarkdownInline>): List<MarkdownInline> =
            inlines.map { inline ->
                when (inline) {
                    is MarkdownInline.Plain -> inline.copy(text = restoredText(inline.text))
                    is MarkdownInline.Bold -> inline.copy(inlines = restoredInlines(inline.inlines))
                    is MarkdownInline.Italic -> inline.copy(inlines = restoredInlines(inline.inlines))
                    is MarkdownInline.Strikethrough -> inline.copy(inlines = restoredInlines(inline.inlines))
                    else -> inline
                }
            }

        /**
         * [text] with each stand-in line in it replaced by the formula's own three lines, put at the
         * indentation the parser left and without a carriage return's end, as the parser would have
         * read them. One that is not this source's, by its number, is left alone.
         */
        fun restoredText(text: String): String =
            onALine.replace(text) { found ->
                val indent = found.groupValues[1]
                val lines = originals.getOrNull(found.groupValues[2].toIntOrNull() ?: -1)
                lines?.joinToString("\n") { indent + it.trimStart().trimEnd('\r') } ?: found.value
            }
    }

    private fun trimUrlTail(raw: String): String {
        var s = raw
        while (s.isNotEmpty()) {
            when {
                s.last() in ".,!?;:]}" -> s = s.dropLast(1)
                s.last() == ')' && s.count { it == '(' } < s.count { it == ')' } -> s = s.dropLast(1)
                else -> break
            }
        }
        return s
    }
}

private const val LAZY_CODE_LINES = 150
private const val LAZY_LIST_ITEMS = 40
private const val LAZY_TABLE_ROWS = 60

/**
 * [blocks] with any block too long to lay out as one piece split into consecutive pieces, for a lazy
 * list: one layout taller than Compose can measure is cut off, and a single fence, list or table
 * can be that long on its own (an unclosed fence swallows the rest of the document). Code splits on
 * line boundaries, lists keep their numbering, and every table piece repeats the header row.
 */
fun lazyMarkdownBlocks(blocks: List<MarkdownBlock>): List<MarkdownBlock> =
    blocks.flatMap { block ->
        when (block) {
            is MarkdownBlock.CodeBlock -> {
                val lines = block.code.lines()
                if (lines.size <= LAZY_CODE_LINES) {
                    listOf(block)
                } else {
                    lines.chunked(LAZY_CODE_LINES).map { MarkdownBlock.CodeBlock(it.joinToString("\n"), block.language) }
                }
            }
            is MarkdownBlock.BulletList -> block.items.chunked(LAZY_LIST_ITEMS).map { MarkdownBlock.BulletList(it) }
            is MarkdownBlock.OrderedList ->
                block.items.chunked(LAZY_LIST_ITEMS).mapIndexed { index, items ->
                    MarkdownBlock.OrderedList(items, block.start + index * LAZY_LIST_ITEMS)
                }
            is MarkdownBlock.Table ->
                if (block.rows.size <= LAZY_TABLE_ROWS) {
                    listOf(block)
                } else {
                    block.rows.chunked(LAZY_TABLE_ROWS).map { block.copy(rows = it) }
                }
            else -> listOf(block)
        }
    }
