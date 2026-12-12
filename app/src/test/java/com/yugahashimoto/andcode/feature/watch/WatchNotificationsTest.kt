package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.R
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchNotificationsTest {
    private fun watch(
        kind: WatchKind,
        status: WatchStatus,
    ) = AgentWatch(
        id = "w1",
        kind = kind,
        condition = kind.conditions.first(),
        target = emptyMap(),
        label = "label",
        createdAtMillis = 0,
        expiresAtMillis = 1,
        intervalMillis = 1,
        notify = true,
        wake = false,
        status = status,
        event = WatchEvent(summary = "English summary for the agent", outcome = "x", atMillis = 1),
    )

    @Test
    fun `the body is a translated line by what fired, never the agent's English summary`() {
        val bodies = WatchKind.entries.map { WatchNotifications.bodyRes(watch(it, WatchStatus.FIRED)) }
        assertEquals(WatchKind.entries.size, bodies.toSet().size)
        assertEquals(R.string.notification_watch_body_github_pr, bodies.first())
    }

    @Test
    fun `an expired or failed watch says so whatever it watched`() {
        WatchKind.entries.forEach { kind ->
            assertEquals(R.string.notification_watch_body_expired, WatchNotifications.bodyRes(watch(kind, WatchStatus.EXPIRED)))
            assertEquals(R.string.notification_watch_body_failed, WatchNotifications.bodyRes(watch(kind, WatchStatus.FAILED)))
        }
    }
}
