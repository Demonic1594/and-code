package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.cancellation.CancellationException

/** A transcript as the runtime holds it ([server]) and as the chat shows it, message for message: see [TranscriptBubbles]. */
internal data class TranscriptRead(
    val server: List<OpenCodeMessage>,
    /** One entry per message of [server]; null for a message with nothing to show. */
    val bubbles: List<ChatMessage?>,
)

/**
 * Turns the runtime's transcript into the chat's bubbles, off the main thread, and keeps a bubble
 * that did not change the same instance it was.
 *
 * A chat reads its whole transcript when it is opened, at each poll of a running turn, at a turn's
 * end and when the stream reconnects. Converting a message is not small (a writing tool's patch is
 * built again each time), and on the main thread that froze the app on a long chat: the Android
 * system offers to close it after five seconds. So [ChatStreamCache.readTranscript] converts here,
 * on a dispatcher beside the main thread.
 *
 * Each conversion holds on to what the runtime's messages were, and a message equal to the one
 * with its id in the last conversion gives back the bubble it gave then, without being converted
 * again. That keeps a poll of a long chat from converting it all again every few seconds. The
 * messages are let go of once the transcript holds more text than [holdLimitChars]: one that
 * large is converted again on each read, on that dispatcher, and a bubble is kept when the new one
 * equals it. Either way the timeline regroups only turns whose messages are new instances
 * ([TimelineGrouper]), so a read that changes nothing regroups nothing.
 *
 * A conversion may be under way on another thread when the chat is left, and [forget] is called on
 * the main thread: it never waits for it. It marks the conversion dropped instead, and that
 * conversion stops at its next look and throws, so the thread it runs on is free for the chat
 * opened next. Its callers treat that as any other cancelled read. A reader that was cancelled
 * itself (a poll replaced by a newer one) has its conversion stop the same way, at the look
 * `convert` makes for its `abandoned` argument.
 */
internal class TranscriptBubbles(
    /** The most message text whose runtime form is held on to between two reads, in characters. */
    private val holdLimitChars: Int = HOLD_LIMIT_CHARS,
    /** Last, so that a test can give its own conversion as a trailing lambda. */
    private val toBubble: (OpenCodeMessage) -> ChatMessage? = ::toChatMessage,
) {
    private data class Kept(
        /** Null once the transcript proved too large to hold. */
        val source: OpenCodeMessage?,
        val bubble: ChatMessage?,
    )

    /** Guards [kept]: held to read or replace the map, never while a transcript is converted. */
    private val lock = Any()
    private var kept: Map<String, Kept> = emptyMap()

    /** Bumped by [forget]. A conversion that began under another value is dropped. */
    @Volatile
    private var generation = 0L

    /**
     * [messages] as bubbles, in their order and one for each: the bubble of the last conversion for
     * a message that is still the same, else one converted now, which is the last conversion's
     * bubble again when it came out equal. A message the transcript no longer holds is forgotten.
     *
     * @param abandoned whether the reader stopped waiting for this conversion, which is looked at
     *   where [forget] is: at its next look the conversion is dropped as it is for a chat that was
     *   left. A reader that gives up in the last stretch is not seen: the conversion completes, and
     *   what it made is kept, being new and right for the next read.
     * @throws CancellationException when the chat was forgotten while this ran or just after, or
     *   when the reader abandoned it and the conversion saw it: the readers take that as they take
     *   any cancelled read, and nothing is kept.
     */
    fun convert(
        messages: List<OpenCodeMessage>,
        abandoned: () -> Boolean = { false },
    ): List<ChatMessage?> {
        val began = generation
        val before = synchronized(lock) { kept }
        var heldText = 0
        val after = HashMap<String, Kept>(messages.size)
        val bubbles = ArrayList<ChatMessage?>(messages.size)
        for ((index, message) in messages.withIndex()) {
            if ((index and CHECK_MASK) == 0 && (generation != began || abandoned())) {
                throw CancellationException(DROPPED)
            }
            val previous = before[message.info.id]
            val bubble =
                if (previous != null && previous.source == message) {
                    previous.bubble
                } else {
                    val fresh = toBubble(message)
                    previous?.bubble?.takeIf { it == fresh } ?: fresh
                }
            heldText += message.textLength()
            after[message.info.id] = Kept(message, bubble)
            bubbles += bubble
        }
        // Made before the lock is taken, so that forgetting the chat never waits for this.
        val toKeep = if (heldText <= holdLimitChars) after else after.mapValues { Kept(null, it.value.bubble) }
        synchronized(lock) {
            // The chat was left meanwhile, and whatever it holds now is its own: drop this.
            if (generation != began) throw CancellationException(DROPPED)
            kept = toKeep
        }
        return bubbles
    }

    /** Forgets every message and drops any conversion under way; never waits for one. */
    fun forget() {
        synchronized(lock) {
            generation++
            kept = emptyMap()
        }
    }

    private companion object {
        /** Two million characters: a transcript that holds more is converted again on each read instead. */
        const val HOLD_LIMIT_CHARS = 2_000_000

        /** The conversion looks whether its chat was left or its reader gone once so many messages. */
        const val CHECK_MASK = 63
        const val DROPPED = "the read that wanted this transcript did not wait for its conversion"
    }
}

/** How much text [this] carries, as the hold limit counts it: the parts' text and every string value in their state. */
private fun OpenCodeMessage.textLength(): Int =
    parts.sumOf { part ->
        part.text.orEmpty().length + part.state.orEmpty().values.sumOf { it.textLength() }
    }

/** The characters of the string values in [this], at any depth. */
private fun JsonElement.textLength(): Int =
    when (this) {
        is JsonPrimitive -> content.length
        is JsonArray -> sumOf { it.textLength() }
        is JsonObject -> values.sumOf { it.textLength() }
    }
