package com.yugahashimoto.andcode.feature.agentchat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatLimitsTest {
    @Test
    fun `the rate limit follows the hop limit, so a full exchange fits in one window`() {
        assertEquals(8, AgentChatLimits.rateLimitFor(AgentChatLimits.DEFAULT_MAX_HOPS))
        assertEquals(15, AgentChatLimits.rateLimitFor(AgentChatLimits.MAX_HOPS_CEILING))
        assertEquals(6, AgentChatLimits.rateLimitFor(12))
        assertEquals(5, AgentChatLimits.rateLimitFor(9))
    }

    @Test
    fun `a low hop limit still leaves the rate limit its floor`() {
        assertEquals(AgentChatLimits.RATE_LIMIT_FLOOR, AgentChatLimits.rateLimitFor(1))
        assertEquals(AgentChatLimits.RATE_LIMIT_FLOOR, AgentChatLimits.rateLimitFor(7))
    }

    @Test
    fun `every hop limit the user can set gets a rate limit that lets a full exchange through`() {
        for (maxHops in 1..AgentChatLimits.MAX_HOPS_CEILING) {
            // Two agents answering each other put every other message into the same chat.
            val needed = (maxHops + 1) / 2
            val rateLimit = AgentChatLimits.rateLimitFor(maxHops)
            assertTrue("hop limit $maxHops needs $needed, got $rateLimit", rateLimit >= needed)
        }
    }
}
