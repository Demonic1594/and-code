package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** A chat transcript of [turns] turns, about 2 KB of text each, as a long agent chat builds up. */
internal fun syntheticTranscript(
    turns: Int,
    seed: String = "s",
): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    var clock = 1_000L
    // A body shaped like an agent's reply: prose with a code block.
    val prose = "The function reads the config, then walks the tree and collects every match. ".repeat(10)
    val output = "line of command output\n".repeat(30)
    repeat(turns) { turn ->
        clock += 1_000
        val prompt = ChatPart.Text("$seed-ut$turn", "Please fix item $turn")
        messages += ChatMessage(id = "$seed-u$turn", isUser = true, parts = listOf(prompt), timestamp = clock)
        repeat(3) { step ->
            clock += 100
            val parts =
                buildList {
                    add(ChatPart.Reasoning("$seed-r$turn-$step", "Thinking about step $step"))
                    add(ChatPart.Tool("$seed-t$turn-$step", if (step == 1) "edit" else "bash", ToolStatus.COMPLETED, output = output))
                    // Claude Code reuses tool ids across retries; every tenth turn repeats one.
                    if (turn % 10 == 0 && step == 0) add(ChatPart.Tool("$seed-retry", "read", ToolStatus.COMPLETED))
                    if (step == 1 && turn % 4 == 0) add(ChatPart.Patch("$seed-p$turn", listOf("src/File$turn.kt"), "$seed-a$turn-$step"))
                    if (step == 1 && turn % 7 == 0) {
                        val todos = listOf(TodoItem("Fix $turn", "pending", "high"))
                        add(ChatPart.Tool("$seed-todo", "todowrite", ToolStatus.COMPLETED, todos = todos))
                    }
                    if (step == 2) add(ChatPart.Text("$seed-x$turn", prose))
                }
            messages += ChatMessage(id = "$seed-a$turn-$step", isUser = false, parts = parts, timestamp = clock, completedAt = clock + 50)
        }
    }
    return messages
}

/** About how many bytes of text [messages] carry, the size a long chat's history reads as. */
internal fun transcriptTextBytes(messages: List<ChatMessage>): Int =
    messages.sumOf { message ->
        message.parts.sumOf { part ->
            when (part) {
                is ChatPart.Text -> part.text.length
                is ChatPart.Reasoning -> part.text.length
                is ChatPart.Tool -> (part.output?.length ?: 0) + (part.input?.length ?: 0)
                else -> 0
            }
        }
    }

class ChatTimelineWindowTest {
    private fun user(
        id: String,
        text: String = "go",
    ) = ChatMessage(id = id, isUser = true, parts = listOf(ChatPart.Text("$id-t", text)))

    private fun reply(
        id: String,
        vararg parts: ChatPart,
        done: Boolean = true,
    ) = ChatMessage(id = id, isUser = false, parts = parts.toList(), completedAt = if (done) 5L else null)

    /** Replaces the message at [index] with a copy whose last text part has grown, as a token does. */
    private fun List<ChatMessage>.streamInto(
        index: Int,
        token: String,
    ): List<ChatMessage> {
        val message = this[index]
        val parts = message.parts.toMutableList()
        val last = parts.indexOfLast { it is ChatPart.Text }
        if (last >= 0) {
            parts[last] = ChatPart.Text(parts[last].id, (parts[last] as ChatPart.Text).text + token)
        } else {
            parts += ChatPart.Text("${message.id}-stream", token)
        }
        return toMutableList().apply { this[index] = message.copy(parts = parts) }
    }

    @Test
    fun `the grouper gives the same rows as grouping the whole transcript`() {
        val transcript = syntheticTranscript(40)
        assertEquals(groupConversationTimeline(transcript), TimelineGrouper().group(transcript))
    }

    @Test
    fun `the grouper stays equal to a full regroup through streaming, new turns, edits and rewinds`() {
        val grouper = TimelineGrouper()
        var transcript = syntheticTranscript(12)

        fun check() = assertEquals(groupConversationTimeline(transcript), grouper.group(transcript))
        check()
        // Tokens into the last reply.
        repeat(5) {
            transcript = transcript.streamInto(transcript.lastIndex, " more")
            check()
        }
        // A new turn starts, then streams.
        transcript = transcript + user("n-u") + reply("n-a", ChatPart.Tool("s-retry", "read", ToolStatus.RUNNING), done = false)
        check()
        // A running turn with edits shows its changes card only once the next prompt cuts it short.
        transcript = transcript + reply("n-e", ChatPart.Patch("n-p", listOf("a.kt"), "n-e"), done = false)
        check()
        transcript = transcript + user("cut") + reply("cut-a", ChatPart.Text("cut-x", "ok"), done = false)
        check()
        assertTrue(grouper.group(transcript).any { it.id == "changes:n-e" })
        transcript = transcript.streamInto(transcript.lastIndex, "answer")
        check()
        // An earlier message changes (a reload replacing one message).
        transcript = transcript.streamInto(3, " edited")
        check()
        // A rewind drops the last turns.
        transcript = transcript.take(transcript.size - 9)
        check()
        // A reload replaces every message with an equal copy.
        transcript = transcript.map { it.copy() }
        check()
        transcript = emptyList()
        check()
    }

    @Test
    fun `a streamed token regroups only the turn it lands in`() {
        val grouper = TimelineGrouper()
        var transcript = syntheticTranscript(100)
        grouper.group(transcript)
        assertEquals(100, grouper.regroupedTurns)
        transcript = transcript.streamInto(transcript.lastIndex, " token")
        grouper.group(transcript)
        assertEquals(1, grouper.regroupedTurns)
        // A new prompt also closes the turn before it, which may now show its changes card.
        transcript = transcript + user("next")
        grouper.group(transcript)
        assertEquals(2, grouper.regroupedTurns)
        transcript = transcript + reply("next-a", ChatPart.Text("next-x", "on it"), done = false)
        grouper.group(transcript)
        assertEquals(1, grouper.regroupedTurns)
    }

    @Test
    fun `repeated ids stay unique across turns, the same way as before`() {
        val transcript =
            listOf(
                user("u1"),
                reply("a1", ChatPart.Tool("toolu_retry", "read", ToolStatus.COMPLETED)),
                user("u2"),
                reply("a2", ChatPart.Tool("toolu_retry", "read", ToolStatus.COMPLETED)),
                user("u2"),
                reply("a3", ChatPart.Tool("todo", "todowrite", ToolStatus.COMPLETED, todos = listOf(TodoItem("x", "pending", "high")))),
                user("u4"),
                reply("a4", ChatPart.Tool("todo", "todowrite", ToolStatus.COMPLETED, todos = listOf(TodoItem("y", "pending", "high")))),
            )
        val ids = TimelineGrouper().group(transcript).map { it.id }
        assertTrue("activity:toolu_retry" in ids && "activity:toolu_retry:1" in ids)
        assertTrue("user:u2" in ids && "user:u2:1" in ids)
        assertTrue("todo:todo" in ids && "todo:todo:1" in ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `the window starts at a prompt and holds at least a page of rows`() {
        val entries = groupConversationTimeline(syntheticTranscript(60))
        val start = transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)
        assertTrue(entries[start] is TimelineEntry.UserMessage)
        assertTrue(entries.size - start >= TRANSCRIPT_PAGE_ROWS)
        // The turn before it would already make a page.
        val previousPrompt = (start - 1 downTo 0).first { entries[it] is TimelineEntry.UserMessage }
        assertTrue(entries.size - previousPrompt > TRANSCRIPT_PAGE_ROWS)
    }

    @Test
    fun `a short chat shows everything`() {
        val entries = groupConversationTimeline(syntheticTranscript(3))
        assertEquals(0, transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS))
        assertEquals(0, transcriptWindowStart(entries, null as String?))
    }

    @Test
    fun `a turn longer than a page is shown whole`() {
        val parts =
            (0 until 200).flatMap { listOf(ChatPart.Tool("t$it", "bash", ToolStatus.COMPLETED), ChatPart.Text("x$it", "step $it")) }
        val entries = groupConversationTimeline(syntheticTranscript(5) + user("long") + reply("long-a", *parts.toTypedArray()))
        val start = transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)
        assertEquals("user:long", entries[start].id)
    }

    @Test
    fun `a pinned window holds its first row while newer rows arrive`() {
        var transcript = syntheticTranscript(60)
        val grouper = TimelineGrouper()
        var entries = grouper.group(transcript)
        val pinned = entries[transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)].id
        repeat(10) { transcript = transcript + user("more$it") + reply("more-a$it", ChatPart.Text("more-x$it", "answer")) }
        entries = grouper.group(transcript)
        assertEquals(pinned, entries[transcriptWindowStart(entries, pinned)].id)
        // Unpinned, the window follows the newest rows instead.
        assertTrue(transcriptWindowStart(entries, null as String?) > transcriptWindowStart(entries, pinned))
        // A pinned row a rewind took away falls back to the newest rows.
        assertEquals(transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS), transcriptWindowStart(entries, "gone"))
    }

    @Test
    fun `each step back shows about a page more, down to the first row`() {
        val entries = groupConversationTimeline(syntheticTranscript(60))
        var start = transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)
        var steps = 0
        while (start > 0) {
            val earlier = earlierWindowStart(entries, start)
            assertTrue(earlier < start)
            assertTrue(earlier == 0 || entries[earlier] is TimelineEntry.UserMessage)
            assertTrue(earlier == 0 || start - earlier >= TRANSCRIPT_PAGE_ROWS)
            start = earlier
            steps++
        }
        assertTrue(steps > 2)
        assertEquals(0, earlierWindowStart(entries, 0))
    }

    @Test
    fun `an older row is shown from its own prompt on`() {
        val entries = groupConversationTimeline(syntheticTranscript(60))
        val row = entries.indexOfFirst { it is TimelineEntry.Body && it.id == "body:s-x5" }
        val start = transcriptWindowStartShowing(entries, row)
        assertEquals("user:s-u5", entries[start].id)
        assertEquals(0, transcriptWindowStartShowing(listOf(TimelineEntry.Body("body:b", "m", ChatPart.Text("b", "x"))), 0))
    }

    @Test
    fun `earlier window scroll target clamps negative scroll offsets when anchor is below the Show earlier row`() {
        // Tapping "Show earlier messages": anchor is the first real row below the button, so its offset is positive.
        assertEquals(
            61 to 0,
            earlierWindowScrollTarget(
                windowStart = 120,
                newStart = 60,
                rowsOffset = 1,
                anchorIndex = 1,
                anchorOffset = 140,
                totalEntries = 200,
            ),
        )
        // Prefetching while scrolled partly past an anchor: negative item offset translates to a positive scrollOffset.
        assertEquals(
            64 to 45,
            earlierWindowScrollTarget(
                windowStart = 120,
                newStart = 60,
                rowsOffset = 1,
                anchorIndex = 4,
                anchorOffset = -45,
                totalEntries = 200,
            ),
        )
        // An anchor that no longer names a row of the transcript asks for no scroll.
        assertEquals(
            null,
            earlierWindowScrollTarget(
                windowStart = 120,
                newStart = 60,
                rowsOffset = 1,
                anchorIndex = 900,
                anchorOffset = 0,
                totalEntries = 200,
            ),
        )
        // Reaching the very beginning drops the Show earlier row (no +1 offset).
        assertEquals(
            60 to 0,
            earlierWindowScrollTarget(
                windowStart = 60,
                newStart = 0,
                rowsOffset = 1,
                anchorIndex = 1,
                anchorOffset = 120,
                totalEntries = 200,
            ),
        )
    }

    @Test
    fun `activity parts come from the rows already grouped`() {
        val tools = arrayOf<ChatPart>(ChatPart.Tool("t1", "read", ToolStatus.COMPLETED), ChatPart.Tool("t2", "bash", ToolStatus.COMPLETED))
        val entries = groupConversationTimeline(listOf(user("u"), reply("a", *tools)))
        assertEquals(listOf("t1", "t2"), activityParts(entries, "activity:t1").map { it.id })
        assertTrue(activityParts(entries, "activity:none").isEmpty())
        assertTrue(activityParts(entries, "user:u").isEmpty())
    }

    @Test
    fun `a reload that changes nothing keeps the messages on screen`() {
        val onScreen = syntheticTranscript(5)
        val merged = mergeReloadedMessages(onScreen.map { it.copy() }, onScreen)
        assertEquals(onScreen, merged)
        merged.indices.forEach { assertSame(onScreen[it], merged[it]) }
    }

    @Test
    fun `a reload matches repeated prompts by text in order`() {
        // Bubbles drawn before the runtime recorded them carry ids of their own.
        val onScreen = listOf(user("local-1", "continue"), reply("a1", ChatPart.Text("x1", "one")), user("local-2", "continue"))
        val reloaded = listOf(user("r1", "continue"), reply("a1", ChatPart.Text("x1", "one")), user("r2", "continue"))
        val merged = mergeReloadedMessages(reloaded, onScreen)
        assertEquals(listOf("r1", "a1", "r2"), merged.map { it.id })
    }

    /**
     * Times what a long chat costs per streamed token, before and after: grouping every row again,
     * against regrouping only the turn that changed. Run with ANDCODE_BENCH=1; it prints and asserts
     * nothing about speed, which differs from machine to machine.
     */
    @Test
    fun `benchmark a long chat`() {
        assumeTrue(System.getenv("ANDCODE_BENCH") != null)
        val transcript = syntheticTranscript(150)
        val bytes = transcriptTextBytes(transcript)
        val tokens = 400
        // The same token stream for both.
        val frames = ArrayList<List<ChatMessage>>(tokens)
        var current = transcript
        repeat(tokens) {
            current = current.streamInto(current.lastIndex, " tok")
            frames += current
        }

        fun time(block: () -> Unit): Double {
            repeat(3) { block() }
            val runs = 5
            val start = System.nanoTime()
            repeat(runs) { block() }
            return (System.nanoTime() - start) / 1e6 / runs
        }
        val full = time { frames.forEach { groupConversationTimeline(it) } }
        val cached =
            time {
                val grouper = TimelineGrouper()
                frames.forEach { grouper.group(it) }
            }
        val reloaded = transcript.map { it.copy() }
        val merge = time { repeat(20) { mergeReloadedMessages(reloaded, transcript) } } / 20
        val entries = groupConversationTimeline(transcript)
        println(
            "BENCH messages=${transcript.size} rows=${entries.size} textKB=${bytes / 1024} " +
                "fullRegroupPerToken=${"%.3f".format(full / tokens)}ms cachedPerToken=${"%.3f".format(cached / tokens)}ms " +
                "mergeReload=${"%.3f".format(merge)}ms windowRows=${entries.size - transcriptWindowStart(entries, TRANSCRIPT_PAGE_ROWS)}",
        )
    }
}
