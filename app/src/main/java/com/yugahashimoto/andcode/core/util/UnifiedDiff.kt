package com.yugahashimoto.andcode.core.util

/**
 * A unified diff of one file, built from its text before and after a change, for an agent that
 * reports an edit as the two texts (OpenCode 2.x's ACP `diff` content) rather than as a patch.
 * Lets the review screen show the change where no git repository or snapshot holds it.
 *
 * Lines common to both ends are trimmed first; the rest is aligned by a longest common
 * subsequence, unless that would take more than [MAX_ALIGNED_CELLS] steps, in which case the
 * middle is shown as replaced whole. Returns null when nothing changed.
 */
object UnifiedDiff {
    private const val CONTEXT_LINES = 3
    private const val MAX_ALIGNED_CELLS = 1_000_000L

    private enum class Op { KEEP, ADD, REMOVE }

    private data class Line(
        val op: Op,
        val text: String,
        /** Line number in the old text (1-based) for KEEP and REMOVE, else the next old line. */
        val oldLine: Int,
        /** Line number in the new text (1-based) for KEEP and ADD, else the next new line. */
        val newLine: Int,
    )

    fun of(
        path: String,
        before: String?,
        after: String,
    ): String? {
        val oldLines = before?.let(::splitLines).orEmpty()
        val newLines = splitLines(after)
        if (before != null && oldLines == newLines) return null
        val lines = align(oldLines, newLines)
        val hunks = hunks(lines)
        if (hunks.isEmpty()) return null
        return buildString {
            append("--- ").append(if (before == null) "/dev/null" else "a/$path").append('\n')
            append("+++ b/").append(path).append('\n')
            hunks.forEach { hunk -> append(hunk) }
        }
    }

    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n')
        // A final newline ends the last line rather than starting an empty one.
        return if (text.endsWith('\n')) lines.dropLast(1) else lines
    }

    private fun align(
        old: List<String>,
        new: List<String>,
    ): List<Line> {
        var prefix = 0
        while (prefix < old.size && prefix < new.size && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        while (suffix < old.size - prefix && suffix < new.size - prefix && old[old.size - 1 - suffix] == new[new.size - 1 - suffix]) {
            suffix++
        }
        val oldMiddle = old.subList(prefix, old.size - suffix)
        val newMiddle = new.subList(prefix, new.size - suffix)
        val ops = mutableListOf<Pair<Op, String>>()
        old.subList(0, prefix).forEach { ops += Op.KEEP to it }
        ops += middleOps(oldMiddle, newMiddle)
        old.subList(old.size - suffix, old.size).forEach { ops += Op.KEEP to it }
        var oldLine = 1
        var newLine = 1
        return ops.map { (op, text) ->
            val line = Line(op, text, oldLine, newLine)
            if (op != Op.ADD) oldLine++
            if (op != Op.REMOVE) newLine++
            line
        }
    }

    private fun middleOps(
        old: List<String>,
        new: List<String>,
    ): List<Pair<Op, String>> {
        if (old.isEmpty() || new.isEmpty() || old.size.toLong() * new.size > MAX_ALIGNED_CELLS) {
            return old.map { Op.REMOVE to it } + new.map { Op.ADD to it }
        }
        // lengths[i][j]: the longest common subsequence of old[i..] and new[j..].
        val lengths = Array(old.size + 1) { IntArray(new.size + 1) }
        for (i in old.size - 1 downTo 0) {
            for (j in new.size - 1 downTo 0) {
                lengths[i][j] =
                    if (old[i] == new[j]) lengths[i + 1][j + 1] + 1 else maxOf(lengths[i + 1][j], lengths[i][j + 1])
            }
        }
        val ops = mutableListOf<Pair<Op, String>>()
        var i = 0
        var j = 0
        while (i < old.size && j < new.size) {
            when {
                old[i] == new[j] -> {
                    ops += Op.KEEP to old[i]
                    i++
                    j++
                }
                lengths[i + 1][j] >= lengths[i][j + 1] -> ops += Op.REMOVE to old[i++]
                else -> ops += Op.ADD to new[j++]
            }
        }
        while (i < old.size) ops += Op.REMOVE to old[i++]
        while (j < new.size) ops += Op.ADD to new[j++]
        return ops
    }

    private fun hunks(lines: List<Line>): List<String> {
        val changed = lines.indices.filter { lines[it].op != Op.KEEP }
        if (changed.isEmpty()) return emptyList()
        // Changes closer than twice the context share one hunk.
        val ranges = mutableListOf<IntRange>()
        var start = changed.first()
        var end = start
        changed.drop(1).forEach { index ->
            if (index - end > 2 * CONTEXT_LINES) {
                ranges += start..end
                start = index
            }
            end = index
        }
        ranges += start..end
        return ranges.map { range ->
            val from = (range.first - CONTEXT_LINES).coerceAtLeast(0)
            val to = (range.last + CONTEXT_LINES).coerceAtMost(lines.lastIndex)
            val slice = lines.subList(from, to + 1)
            val oldCount = slice.count { it.op != Op.ADD }
            val newCount = slice.count { it.op != Op.REMOVE }
            // An empty side is numbered by the line before it, as `diff -u` does.
            val oldStart = if (oldCount == 0) slice.first().oldLine - 1 else slice.first { it.op != Op.ADD }.oldLine
            val newStart = if (newCount == 0) slice.first().newLine - 1 else slice.first { it.op != Op.REMOVE }.newLine
            buildString {
                append("@@ -").append(oldStart).append(',').append(oldCount)
                append(" +").append(newStart).append(',').append(newCount).append(" @@\n")
                slice.forEach { line ->
                    append(
                        when (line.op) {
                            Op.KEEP -> ' '
                            Op.ADD -> '+'
                            Op.REMOVE -> '-'
                        },
                    ).append(line.text).append('\n')
                }
            }
        }
    }
}
