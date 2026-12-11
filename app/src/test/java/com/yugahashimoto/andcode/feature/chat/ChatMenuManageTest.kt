package com.yugahashimoto.andcode.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMenuManageTest {
    @Test
    fun `the open chat can be managed from its menu`() {
        assertEquals("s1", ChatUiState(sessionId = "s1").manageableChatId)
    }

    @Test
    fun `a chat that does not exist yet cannot be managed`() {
        assertNull(ChatUiState().manageableChatId)
    }

    @Test
    fun `a subagent's view cannot rename, archive or delete`() {
        val state = ChatUiState(sessionId = "child", parentSession = ParentSessionRef(id = "parent"))
        assertNull(state.manageableChatId)
    }

    @Test
    fun `a read-only transcript cannot rename, archive or delete`() {
        assertNull(ChatUiState(sessionId = "thread", isReadOnly = true).manageableChatId)
    }
}
