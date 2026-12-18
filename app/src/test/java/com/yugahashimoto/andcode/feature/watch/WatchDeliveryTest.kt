package com.yugahashimoto.andcode.feature.watch

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchDeliveryTest {
    private val busy = mutableSetOf<String>()
    private val woken = mutableListOf<String>()

    /** Answers for a chat the way the app does: nothing while it is working, a message once it is free. */
    private val waker =
        WatchWaker { session, _ ->
            if (session.sessionId in busy) {
                WakeResult.BUSY
            } else {
                woken += session.sessionId
                WakeResult.SENT
            }
        }

    /** A watch that has ended and still has to tell its chat. */
    private fun held(
        id: String,
        chat: String,
    ): AgentWatch =
        watch(
            WatchKind.URL,
            target = mapOf("url" to "https://$id.example"),
            wake = true,
            session = WatchSession(chat, "local"),
            id = id,
        ).copy(
            status = WatchStatus.FIRED,
            event = WatchEvent(summary = "$id is done", outcome = "ok", atMillis = 1_800_000_000_000L),
        )

    @Test
    fun `what was held for a chat that has just finished a turn is sent at once, and only that chat's`() =
        runBlocking {
            val store = MemoryWatchStore(listOf(held("w_a", CHAT_A), held("w_b", CHAT_B)))
            val delivery = WatchDelivery(store, waker)
            busy += CHAT_A

            assertTrue(delivery.deliverPending(CHAT_A).isEmpty())
            assertEquals(listOf("w_b"), delivery.deliverPending(CHAT_B).map { it.id })
            assertEquals(listOf(CHAT_B), woken)

            busy -= CHAT_A
            assertEquals(listOf("w_a"), delivery.deliverPending(CHAT_A).map { it.id })
            assertEquals(listOf(CHAT_B, CHAT_A), woken)
            // Sent once: the next round finds nothing left for anyone.
            assertTrue(delivery.deliverPending().isEmpty())
            assertTrue(store.all().all { it.delivered })
        }

    @Test
    fun `an outcome no round manages to deliver is given up after six hours`() =
        runBlocking {
            val store = MemoryWatchStore(listOf(held("w_a", CHAT_A)))
            val clock = FakeClock()
            val delivery = WatchDelivery(store, waker, clock = clock::read)
            busy += CHAT_A

            assertTrue(delivery.deliverPending().isEmpty())
            assertFalse(store.all().single().delivered)
            clock.advance(WatchDelivery.GIVE_UP_AFTER_MILLIS + 1)
            assertTrue(delivery.deliverPending().isEmpty())
            assertTrue(store.all().single().delivered)
        }

    private companion object {
        /** Two chats, each with a watch that ended while it was working. */
        const val CHAT_A = "ses_a"
        const val CHAT_B = "ses_b"
    }
}
