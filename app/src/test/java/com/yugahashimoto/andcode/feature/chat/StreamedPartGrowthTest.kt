package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamedPartGrowthTest {
    @Test
    fun `only text added since the last sighting counts`() {
        val growth = StreamedPartGrowth()
        // A part first seen whole (a reopened chat) did not stream now.
        assertEquals("", growth.grown("p1", "Hello"))
        assertEquals(" world", growth.grown("p1", "Hello world"))
        assertEquals("", growth.grown("p1", "Hello world"))
        // Shorter is a rewrite, not growth.
        assertEquals("", growth.grown("p1", "Hi"))
        assertEquals("!", growth.grown("p1", "Hi!"))
    }

    @Test
    fun `old parts are forgotten past the limit`() {
        val growth = StreamedPartGrowth(maxParts = 1)
        growth.grown("a", "x")
        growth.grown("b", "y")
        // "a" was forgotten, so it counts as first seen again.
        assertEquals("", growth.grown("a", "xx"))
    }
}
