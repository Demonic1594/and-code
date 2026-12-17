package com.yugahashimoto.andcode.feature.chat

/**
 * Groups a transcript into timeline rows the way [groupConversationTimeline] does, but keeps each
 * turn's rows between calls, so a streamed token regroups only the turn it lands in instead of the
 * whole chat. A long chat (hundreds of turns) otherwise regrouped every message on every token.
 *
 * A turn's rows are reused while each of its messages is the same instance as on the last call and
 * it is still followed (or not) by another prompt: the view model replaces only the message a change
 * touches and keeps the others as they were. The rows of every turn but the last are kept with their
 * ids already made unique, so only the last turn's ids are checked against them on a call that
 * changes nothing earlier.
 *
 * One per open chat; not thread-safe (it is used from composition only).
 */
internal class TimelineGrouper {
    private class Turn(
        val messages: List<ChatMessage>,
        val closed: Boolean,
        val running: Boolean,
        val rows: List<TimelineEntry>,
    ) {
        fun holds(
            transcript: List<ChatMessage>,
            from: Int,
            to: Int,
            running: Boolean,
        ): Boolean {
            if (messages.size != to - from || closed != to < transcript.size || this.running != running) return false
            for (index in messages.indices) {
                if (messages[index] !== transcript[from + index]) return false
            }
            return true
        }
    }

    private var turns: List<Turn> = emptyList()

    /** Rows of the first [settledTurns] turns, ids already unique, and how often each id appeared. */
    private val settledRows = ArrayList<TimelineEntry>()
    private val settledCounts = HashMap<String, Int>()
    private var settledTurns = 0

    /** How many turns the last call grouped again; read by tests. */
    var regroupedTurns: Int = 0
        private set

    /** [running]: whether the chat's last turn is still running, so its changes card waits. */
    fun group(
        messages: List<ChatMessage>,
        running: Boolean = false,
    ): List<TimelineEntry> {
        val ranges = transcriptTurns(messages)
        val previous = turns
        val next = ArrayList<Turn>(ranges.size)
        var firstChanged = ranges.size
        regroupedTurns = 0
        ranges.forEachIndexed { index, (from, to) ->
            val old = previous.getOrNull(index)
            val turnRunning = running && index == ranges.lastIndex
            val turn =
                if (old != null && old.holds(messages, from, to, turnRunning)) {
                    old
                } else {
                    if (firstChanged == ranges.size) firstChanged = index
                    regroupedTurns++
                    val slice = ArrayList(messages.subList(from, to))
                    val closed = to < messages.size
                    Turn(slice, closed, turnRunning, groupTurn(slice, closed, turnRunning))
                }
            next += turn
        }
        turns = next
        val lastTurn = (next.size - 1).coerceAtLeast(0)
        if (firstChanged < settledTurns || settledTurns > lastTurn) {
            settledRows.clear()
            settledCounts.clear()
            settledTurns = 0
        }
        while (settledTurns < lastTurn) {
            settledRows.addAll(next[settledTurns].rows.withUniqueIds(settledCounts))
            settledTurns++
        }
        val tail = next.getOrNull(lastTurn)?.rows.orEmpty()
        val tailCounts = HashMap<String, Int>()
        val result = ArrayList<TimelineEntry>(settledRows.size + tail.size)
        result.addAll(settledRows)
        tail.forEach { entry ->
            val inTail = tailCounts[entry.id] ?: 0
            tailCounts[entry.id] = inTail + 1
            val occurrence = (settledCounts[entry.id] ?: 0) + inTail
            result += if (occurrence == 0) entry else entry.repeated(occurrence)
        }
        return result
    }
}
