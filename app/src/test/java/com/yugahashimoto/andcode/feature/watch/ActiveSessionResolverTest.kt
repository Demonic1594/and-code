package com.yugahashimoto.andcode.feature.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveSessionResolverTest {
    private var active = setOf<String>()
    private val resolver = ActiveSessionResolver({ active }, { "proot" })

    @Test
    fun `a claimed chat counts only while it is working`() {
        active = setOf("a", "b")
        assertEquals(WatchSession("a", "proot"), resolver.resolve(" a ").session)
        assertNull(resolver.resolve("z").session)
    }

    @Test
    fun `without a claim, only a single working chat is taken`() {
        active = setOf("a")
        assertEquals(WatchSession("a", "proot"), resolver.resolve(null).session)
        assertEquals("a", resolver.resolve("someone-else").session!!.sessionId)

        active = setOf("a", "b")
        val several = resolver.resolve(null)
        assertNull(several.session)
        assertEquals(true, several.note!!.startsWith("Several chats are working"))

        active = emptySet()
        assertNull(resolver.resolve(null).session)
    }
}
