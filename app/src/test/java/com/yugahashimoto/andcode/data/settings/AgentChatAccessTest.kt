package com.yugahashimoto.andcode.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatAccessTest {
    @Test
    fun `a chat with nothing stored asks for everything`() {
        val grants = AgentChatGrantCodec.decode(emptySet())["local-android/ses_1"]?.let { AgentChatGrants.of(it) } ?: AgentChatGrants.ASKING

        assertEquals(AgentChatAccess.ASK, grants.access)
        assertFalse(grants.allows(AgentChatGrant.READ))
        assertFalse(grants.allows(AgentChatGrant.SEND))
    }

    @Test
    fun `always allow on one approval grants that favour alone`() {
        val read = AgentChatGrants(read = true)

        assertTrue(read.allows(AgentChatGrant.READ))
        assertFalse(read.allows(AgentChatGrant.SEND))
        // Reading is allowed, so the chat is not plainly asking any more; the panel says which half is.
        assertEquals(AgentChatAccess.ASK, read.access)
        assertEquals(AgentChatAccess.ALLOW, read.copy(send = true).access)
    }

    @Test
    fun `blocked wins over whatever was allowed`() {
        val blocked = AgentChatGrants(blocked = true, read = true, send = true)

        assertEquals(AgentChatAccess.BLOCK, blocked.access)
        assertFalse(blocked.allows(AgentChatGrant.READ))
        assertFalse(blocked.allows(AgentChatGrant.SEND))
    }

    @Test
    fun `grants survive their stored form and come back as the same state`() {
        val grants =
            mapOf(
                "claude-code-local/aaa" to setOf(AgentChatGrant.READ),
                "local-android/ses_1" to setOf(AgentChatGrant.READ, AgentChatGrant.SEND),
                "codex-local/ccc" to setOf(AgentChatGrant.BLOCK),
            )

        val decoded =
            AgentChatGrantCodec.decode(
                AgentChatGrantCodec.encode(grants) +
                    setOf("junk", "run/chat:fly", ":read"),
            )

        assertEquals(grants, decoded)
        assertEquals("local-android/ses_1", AgentChatGrantCodec.chatKey("local-android", "ses_1"))
    }

    @Test
    fun `each of the three states the panel offers round-trips`() {
        AgentChatAccess.entries.forEach { access ->
            val stored = AgentChatGrants.of(access).encode()

            assertEquals(access, AgentChatGrants.of(stored).access)
        }
        assertTrue(AgentChatGrants.of(AgentChatAccess.ASK).encode().isEmpty())
    }
}
