package com.yugahashimoto.andcode.feature.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveSessionResolverTest {
    private var active = setOf<String>()
    private val parents = mutableMapOf<String, String>()
    private val runtimes = mapOf("a" to CLAUDE, "b" to CODEX, "g1" to ANTIGRAVITY, "g2" to ANTIGRAVITY)
    private val resolver = ActiveSessionResolver({ active }, { runtimes[it] }, { parents[it] })

    @Test
    fun `a claimed chat counts only while it is working, on its own runtime`() {
        active = setOf("a", "b")
        assertEquals(WatchSession("a", CLAUDE), resolver.resolve(" a ", null).session)
        assertEquals(WatchSession("b", CODEX), resolver.resolve("b", null).session)
        // A chat the app cannot place on a runtime still counts, with none recorded for it.
        active = setOf("a", "c")
        assertEquals(WatchSession("c", null), resolver.resolve("c", null).session)
    }

    @Test
    fun `a claim that names a chat which is not working owns nothing, and says which chat it named`() {
        active = setOf("a", "b")
        val stranger = resolver.resolve("z", null)
        assertNull(stranger.session)
        assertEquals(notWorkingNote("z"), stranger.note)
    }

    @Test
    fun `a subagent's watch belongs to the chat that started the subagent`() {
        parents["sub"] = "sub of sub"
        parents["sub of sub"] = "a"
        active = setOf("b", "sub")
        assertEquals(WatchSession("a", CLAUDE), resolver.resolve("sub", null).session)
        // It counts as that chat's only while a session of that chat is working.
        active = setOf("b")
        val orphan = resolver.resolve("sub", null)
        assertNull(orphan.session)
        assertEquals(notWorkingNote("a"), orphan.note)
    }

    @Test
    fun `an agent whose calls name no chat is taken to be asked for by the one chat of it that is working`() {
        active = setOf("a", "g1")
        assertEquals(WatchSession("g1", ANTIGRAVITY), resolver.resolve(null, " antigravity-local ").session)

        active = setOf("a", "g1", "g2")
        val several = resolver.resolve(null, ANTIGRAVITY)
        assertNull(several.session)
        assertEquals(
            "Several chats of this agent are working, so AndCode cannot tell which one set up this watch and will not send a " +
                "chat a message; use watch_wait or watch_list instead",
            several.note,
        )

        active = setOf("a")
        val none = resolver.resolve(null, ANTIGRAVITY)
        assertNull(none.session)
        assertEquals(
            "AndCode sees no chat of this agent working right now, so it will not send a chat a message when the watch ends",
            none.note,
        )

        // A chat the call names comes first, and the agent's word does not rescue a chat that is not working.
        active = setOf("a", "g1")
        assertEquals(WatchSession("a", CLAUDE), resolver.resolve("a", ANTIGRAVITY).session)
        assertNull(resolver.resolve("z", ANTIGRAVITY).session)
    }

    @Test
    fun `with neither a chat nor an agent no chat is taken, however many are working`() {
        active = setOf("a")
        val one = resolver.resolve(null, null)
        assertNull(one.session)
        assertEquals(NO_CHAT_NOTE, one.note)
        active = setOf("a", "b")
        assertNull(resolver.resolve(" ", null).session)
        assertEquals(NO_CHAT_NOTE, resolver.resolve("", null).note)
        active = emptySet()
        val none = resolver.resolve(null, null)
        assertNull(none.session)
        assertEquals(
            "AndCode sees no chat working right now, so it will not send a chat a message when the watch ends",
            none.note,
        )
    }

    /** The note for a chat the call names that is not working: it says which chat it named. */
    private fun notWorkingNote(chat: String): String =
        "The chat this call names, $chat, is not working right now, so AndCode will not send it a message when the watch " +
            "ends; use watch_wait or watch_list instead"

    private companion object {
        const val CLAUDE = "claude-code-local"
        const val CODEX = "codex-local"
        const val ANTIGRAVITY = "antigravity-local"

        /** What a call that names neither a chat nor an agent is told while chats are working. */
        const val NO_CHAT_NOTE =
            "AndCode could not tell which chat set up this watch, so it will not send a chat a message when the watch " +
                "ends; use watch_wait or watch_list instead"
    }
}
