package com.yugahashimoto.andcode.feature.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.yugahashimoto.andcode.R

/** Rows the chat shows when it opens, and about how many more each step back in time adds. */
internal const val TRANSCRIPT_PAGE_ROWS = 60

/** Older rows load once the list's first visible item is this close to the top of what is shown. */
internal const val TRANSCRIPT_PREFETCH_ROWS = 5

/** The `LazyColumn` key of the Show earlier row above the oldest row shown. */
internal const val EARLIER_ROWS_KEY = "transcript-show-earlier"

/**
 * The index of the first of [entries] the chat shows when it shows at least [rows] of the newest:
 * the latest prompt at or before the point [rows] back from the end, so a turn is never cut in
 * half (its first rows would otherwise be missing above the rows that answer them). Zero, the whole
 * transcript, when it is short enough or no prompt comes early enough.
 */
internal fun transcriptWindowStart(
    entries: List<TimelineEntry>,
    rows: Int,
): Int = if (entries.size <= rows) 0 else transcriptWindowStartShowing(entries, entries.size - rows)

/**
 * Where the chat starts showing [entries]: at the row [pinnedId] names, once the user has scrolled up
 * and the window holds still for them, or else at the newest [TRANSCRIPT_PAGE_ROWS] rows. A pinned
 * row that is gone (a rewind took it) falls back to the newest rows.
 */
internal fun transcriptWindowStart(
    entries: List<TimelineEntry>,
    pinnedId: String?,
): Int {
    if (pinnedId != null) {
        val pinned = entries.indexOfFirst { it.id == pinnedId }
        if (pinned >= 0) return pinned
    }
    return transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)
}

/** The start one page earlier than [start]: [TRANSCRIPT_PAGE_ROWS] rows back, at a prompt. */
internal fun earlierWindowStart(
    entries: List<TimelineEntry>,
    start: Int,
): Int = if (start <= 0) 0 else transcriptWindowStartShowing(entries, (start - TRANSCRIPT_PAGE_ROWS).coerceAtLeast(0))

/**
 * The `(index, scrollOffset)` to request on `LazyListState` when widening the window from
 * [windowStart] to [newStart] while keeping the visible anchor item in view. `scrollOffset` is
 * clamped to at least 0 because `LazyListState.requestScrollToItem` rejects negative offsets
 * (which otherwise occur when the Show earlier row is visible above the anchor).
 */
internal fun earlierWindowScrollTarget(
    windowStart: Int,
    newStart: Int,
    rowsOffset: Int,
    anchorIndex: Int,
    anchorOffset: Int,
    totalEntries: Int,
): Pair<Int, Int>? {
    val anchorEntry = windowStart + anchorIndex - rowsOffset
    if (anchorEntry !in 0 until totalEntries) return null
    val newIndex = anchorEntry - newStart + (if (newStart > 0) 1 else 0)
    return newIndex to (-anchorOffset).coerceAtLeast(0)
}

/**
 * The latest prompt at or before [row], where a window that shows [row] starts; zero when no prompt
 * comes before it. Used for an older find match, or a row a search opened the chat on.
 */
internal fun transcriptWindowStartShowing(
    entries: List<TimelineEntry>,
    row: Int,
): Int {
    for (index in row.coerceAtMost(entries.size - 1) downTo 0) {
        if (entries[index] is TimelineEntry.UserMessage) return index
    }
    return 0
}

/** The parts of the activity group [groupId] among [entries], or none when it is gone. */
internal fun activityParts(
    entries: List<TimelineEntry>,
    groupId: String,
): List<ChatPart> = (entries.firstOrNull { it.id == groupId } as? TimelineEntry.Activity)?.parts.orEmpty()

/** The row above the oldest row shown, while there are older ones: loads the next page of them. */
@Composable
internal fun ShowEarlierRows(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.chat_show_earlier_messages))
    }
}
