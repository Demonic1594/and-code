package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** [TranscriptBubbles]: a transcript converted once per change, off the main thread. */
class TranscriptBubblesTest {
    /** Bubbles that convert as the chat does and name each message they convert; the names come first. */
    private fun converting(): Pair<MutableList<String>, TranscriptBubbles> {
        val converted = mutableListOf<String>()
        return converted to
            TranscriptBubbles {
                converted += it.info.id
                toChatMessage(it)
            }
    }

    @Test
    fun `a message the transcript holds again, unchanged, keeps the bubble it was given`() {
        val (converted, bubbles) = converting()
        val first = bubbles.convert(listOf(one(), two()))

        // Equal messages, not the same objects: a transcript read gives new ones every time.
        val again = bubbles.convert(listOf(one(), two()))

        assertEquals(listOf("a", "b"), converted)
        assertEquals(2, again.size)
        assertSame(first[0], again[0])
        assertSame(first[1], again[1])
    }

    @Test
    fun `a message that changed is converted again, and only it`() {
        val (converted, bubbles) = converting()
        bubbles.convert(listOf(one(), two()))

        val second = bubbles.convert(listOf(one(), too()))

        assertEquals(listOf("a", "b", "b"), converted)
        assertEquals("too", second[1]?.text)
    }

    @Test
    fun `a message with nothing to show is converted once and stays nothing`() {
        val (converted, bubbles) = converting()
        // No parts: the chat has no bubble for it.
        val bare = one().copy(parts = emptyList())

        val first = bubbles.convert(listOf(bare))
        val again = bubbles.convert(listOf(bare.copy()))

        assertNull(first.single())
        assertNull(again.single())
        assertEquals(listOf("a"), converted)
    }

    @Test
    fun `a message the transcript dropped is forgotten, so one that comes back is converted again`() {
        val (converted, bubbles) = converting()
        bubbles.convert(listOf(one(), two()))
        bubbles.convert(listOf(one()))

        bubbles.convert(listOf(one(), two()))

        assertEquals(listOf("a", "b", "b"), converted)
    }

    @Test
    fun `forgetting a chat drops what it converted`() {
        val (converted, bubbles) = converting()
        bubbles.convert(listOf(one()))

        bubbles.forget()
        bubbles.convert(listOf(one()))

        assertEquals(listOf("a", "a"), converted)
    }

    @Test
    fun `the runtime's messages are held only while the transcript stays within the limit`() {
        val converted = mutableListOf<String>()
        // "one" and "two" are six characters together; a third message takes the transcript past that.
        val bubbles =
            TranscriptBubbles(holdLimitChars = 6) {
                converted += it.info.id
                toChatMessage(it)
            }
        bubbles.convert(listOf(one(), two()))

        bubbles.convert(listOf(one(), two()))
        assertEquals("held: nothing is converted again", listOf("a", "b"), converted)

        bubbles.convert(listOf(one(), two(), six()))
        assertEquals("past the limit, only what is new is converted, and the rest is let go of", listOf("a", "b", "c"), converted)

        bubbles.convert(listOf(one(), two()))
        assertEquals("nothing is held after that, so the next read converts again", listOf("a", "b", "c", "a", "b"), converted)
    }

    @Test
    fun `a transcript too large to hold is converted on each read, and a bubble that did not change is kept`() {
        val converted = mutableListOf<String>()
        val bubbles =
            TranscriptBubbles(holdLimitChars = 0) {
                converted += it.info.id
                toChatMessage(it)
            }
        val first = bubbles.convert(listOf(one(), two()))

        val again = bubbles.convert(listOf(one(), two()))
        val changed = bubbles.convert(listOf(one(), too()))

        assertEquals(listOf("a", "b", "a", "b", "a", "b"), converted)
        assertSame(first[0], again[0])
        assertSame(first[1], again[1])
        assertSame(again[0], changed[0])
        assertNotSame(again[1], changed[1])
        assertEquals("too", changed[1]?.text)
    }

    @Test
    fun `a reader that stopped waiting has its conversion dropped at the next look, which keeps nothing`() {
        val (converted, bubbles) = converting()
        bubbles.convert(listOf(one()))

        val failure = runCatching { bubbles.convert(listOf(too()), abandoned = { true }) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertEquals("nothing was converted for it", listOf("a"), converted)
        bubbles.convert(listOf(one()))
        assertEquals("and what was kept before is kept still", listOf("a"), converted)
    }

    @Test
    fun `forgetting a chat does not wait for a conversion under way, which is then dropped`() {
        val converting = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val bubbles =
            TranscriptBubbles {
                converting.countDown()
                goOn.await(5, TimeUnit.SECONDS)
                toChatMessage(it)
            }
        val thread = Executors.newSingleThreadExecutor()
        try {
            val conversion = thread.submit<List<ChatMessage?>> { bubbles.convert(listOf(one(), two())) }
            assertTrue("the conversion began", converting.await(5, TimeUnit.SECONDS))

            val forgottenAt = System.nanoTime()
            bubbles.forget()
            goOn.countDown()

            assertTrue(
                "forgetting did not wait for the conversion",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - forgottenAt) < 1_000,
            )
            val failure = runCatching { conversion.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
            val dropped = failure is ExecutionException && failure.cause is CancellationException
            assertTrue("the conversion of the chat that was left is dropped", dropped)
        } finally {
            goOn.countDown()
            thread.shutdownNow()
        }
    }

    @Test
    fun `with the chat's own conversion, a tool call becomes a tool card`() {
        val call =
            OpenCodePart(
                id = "m1-t",
                sessionId = "s1",
                messageId = "m1",
                type = "tool",
                tool = "bash",
                state =
                    buildJsonObject {
                        put("status", "completed")
                        put("input", buildJsonObject { put("command", "ls") })
                        put("output", "file")
                    },
            )

        val shown = TranscriptBubbles().convert(listOf(looking(call))).single()
        val part = shown?.parts?.single() as? ChatPart.Tool

        assertEquals("bash", part?.name)
        assertEquals(ToolStatus.COMPLETED, part?.status)
    }

    private fun message(
        id: String,
        text: String,
    ): OpenCodeMessage =
        OpenCodeMessage(
            info = OpenCodeMessageInfo(id = id, sessionId = "s1", role = "assistant", time = OpenCodeTime(created = 1)),
            parts = listOf(OpenCodePart(id = "$id-p", sessionId = "s1", messageId = id, type = "text", text = text)),
        )

    // Each call makes its message anew, as a transcript read does: equal to the last one, not the same object.
    private fun one() = message("a", "one")

    private fun two() = message("b", "two")

    private fun too() = message("b", "too")

    private fun six() = message("c", "six")

    private fun looking(call: OpenCodePart) = message("m1", "looking").copy(parts = listOf(call))
}
