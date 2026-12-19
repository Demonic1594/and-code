package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerCollapseTest {
    private companion object {
        // Named once: DeepSource reports a string literal that occurs three times in a file.
        const val OPENAI = "openai"
        const val ANTHROPIC = "anthropic"
    }

    @Test
    fun `toggling a provider id adds it when expanded and removes it when collapsed`() {
        val collapsed = emptyList<String>().toggleCollapsedProvider(OPENAI)
        assertEquals(listOf(OPENAI), collapsed)

        val bothCollapsed = collapsed.toggleCollapsedProvider(ANTHROPIC)
        assertEquals(listOf(OPENAI, ANTHROPIC), bothCollapsed)

        val reopened = bothCollapsed.toggleCollapsedProvider(OPENAI)
        assertEquals(listOf(ANTHROPIC), reopened)
    }

    @Test
    fun `provider group is collapsed only when its id is in the collapsed list and query is blank`() {
        val collapsed = listOf(OPENAI)

        assertTrue(isProviderGroupCollapsed(OPENAI, collapsed, query = ""))
        assertTrue(isProviderGroupCollapsed(OPENAI, collapsed, query = "   "))
        assertFalse(isProviderGroupCollapsed(ANTHROPIC, collapsed, query = ""))
    }

    @Test
    fun `active search query expands collapsed provider groups so matches remain visible`() {
        val collapsed = listOf(OPENAI, ANTHROPIC)

        assertFalse(isProviderGroupCollapsed(OPENAI, collapsed, query = "gpt"))
        assertFalse(isProviderGroupCollapsed(ANTHROPIC, collapsed, query = "claude"))
    }
}
