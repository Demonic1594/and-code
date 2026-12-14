package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.R
import org.junit.Assert.assertEquals
import org.junit.Test

class SendBehaviorRowTest {
    @Test
    fun `the row cycles through interrupt, queue and steer`() {
        assertEquals("queue", nextSendBehavior("interrupt"))
        assertEquals("steer", nextSendBehavior("queue"))
        assertEquals("interrupt", nextSendBehavior("steer"))
        // A value an older version or an agent wrote starts the cycle again.
        assertEquals("queue", nextSendBehavior("auto"))
    }

    @Test
    fun `each behaviour shows its own label and anything else reads as interrupt`() {
        assertEquals(R.string.send_behavior_steer, sendBehaviorLabel("steer"))
        assertEquals(R.string.send_behavior_queue, sendBehaviorLabel("queue"))
        assertEquals(R.string.send_behavior_interrupt, sendBehaviorLabel("interrupt"))
        assertEquals(R.string.send_behavior_interrupt, sendBehaviorLabel("auto"))
    }
}
