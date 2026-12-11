package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingLevelMemoryTest {
    @Test
    fun `codec round-trips the levels`() {
        val levels = mapOf("claude-code/sonnet" to "high", "openai/gpt-6-astra" to "xhigh")
        assertEquals(levels, ThinkingLevelMemory.decode(ThinkingLevelMemory.encode(levels)))
    }

    @Test
    fun `corrupt or missing storage decodes to no levels`() {
        assertTrue(ThinkingLevelMemory.decode(null).isEmpty())
        assertTrue(ThinkingLevelMemory.decode("").isEmpty())
        assertTrue(ThinkingLevelMemory.decode("not json").isEmpty())
    }

    @Test
    fun `setting a level replaces the model's entry and null removes it`() {
        val key = ThinkingLevelMemory.key("claude-code", "sonnet")
        val high = ThinkingLevelMemory.with(emptyMap(), key, "high")
        assertEquals(mapOf("claude-code/sonnet" to "high"), high)
        assertEquals(mapOf("claude-code/sonnet" to "low"), ThinkingLevelMemory.with(high, key, "low"))
        assertTrue(ThinkingLevelMemory.with(high, key, null).isEmpty())
    }
}
