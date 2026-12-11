package com.yugahashimoto.andcode.ui

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PullRequestRef
import com.yugahashimoto.andcode.core.api.PullRequestState
import com.yugahashimoto.andcode.core.api.PullRequestStatus
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.ui.components.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DrawerModelTest {
    private fun ref(
        id: String,
        title: String = "",
        slug: String? = null,
        parentId: String? = null,
        created: Long = 1L,
        updated: Long? = null,
        runtimeId: String = "local-claude",
    ) = RuntimeSessionRef(
        runtimeId = runtimeId,
        agent = null,
        session =
            OpenCodeSession(
                id = id,
                slug = slug,
                parentId = parentId,
                title = title,
                time = OpenCodeTime(created = created, updated = updated),
            ),
    )

    private fun recent(
        sessions: List<RuntimeSessionRef>,
        active: Set<String> = emptySet(),
        completed: Set<String> = emptySet(),
        pendingDeletion: Set<String> = emptySet(),
    ) = drawerRecentSessions(sessions, active, completed, pendingDeletion) { "t$it" }

    @Test
    fun `builder attaches the newest pull request state to its chat`() {
        val merged = PullRequestStatus(PullRequestRef("o", "r", 443), PullRequestState.MERGED)
        val built =
            drawerRecentSessions(
                allSessions = listOf(ref("with-pr"), ref("plain")),
                activeSessionIds = emptySet(),
                completedSessionIds = emptySet(),
                pendingDeletion = emptySet(),
                pullRequestStatuses = mapOf("with-pr" to listOf(merged)),
                timeLabel = { it.toString() },
            )

        assertEquals(merged, built.first { it.id == "with-pr" }.pullRequest)
        assertNull(built.first { it.id == "plain" }.pullRequest)
    }

    @Test
    fun `subagent chats and chats waiting to be deleted are left out`() {
        val rows = recent(listOf(ref("a"), ref("child", parentId = "a"), ref("gone")), pendingDeletion = setOf("gone"))

        assertEquals(listOf("a"), rows.map { it.id })
    }

    @Test
    fun `the list stops at twenty five chats`() {
        val rows = recent((1..30).map { ref("s$it") })

        assertEquals(25, rows.size)
        assertEquals("s1", rows.first().id)
    }

    @Test
    fun `a blank title falls back to the slug, then the id`() {
        val rows = recent(listOf(ref("a", title = "Fix login"), ref("b", slug = "brave-otter"), ref("c")))

        assertEquals(listOf("Fix login", "brave-otter", "c"), rows.map { it.title })
    }

    @Test
    fun `the time shown is the last update, else the creation`() {
        val rows = recent(listOf(ref("a", created = 5L, updated = 9L), ref("b", created = 7L)))

        assertEquals(listOf("t9", "t7"), rows.map { it.relativeTime })
    }

    @Test
    fun `running wins over unread`() {
        val rows = recent(listOf(ref("a"), ref("b"), ref("c")), active = setOf("a"), completed = setOf("a", "b"))

        assertEquals(listOf(SessionStatus.RUNNING, SessionStatus.COMPLETED_UNREAD, SessionStatus.IDLE), rows.map { it.status })
        assertEquals(listOf(true, false, false), rows.map { it.isRunning })
        assertEquals(listOf(true, true, false), rows.map { it.hasUnread })
    }

    @Test
    fun `each row keeps the runtime that owns it`() {
        val rows = recent(listOf(ref("a", runtimeId = "local-codex")))

        assertEquals("local-codex", rows.single().runtimeId)
    }

    @Test
    fun `only pinned chats become shortcuts`() {
        val rows = recent(listOf(ref("a", title = "One"), ref("b", title = "Two")))

        val shortcuts = pinnedChatShortcuts(rows, setOf("b", "not-listed"))

        assertEquals(listOf(PinnedChatShortcut("b", "Two", "local-claude")), shortcuts)
    }

    @Test
    fun `toggling a section flips it`() {
        assertEquals(setOf("recent", "projects"), toggledSection(setOf("recent"), "projects"))
        assertEquals(emptySet<String>(), toggledSection(setOf("recent"), "recent"))
    }

    @Test
    fun `the open chat is the current one on the chat screen`() {
        assertEquals("a", drawerCurrentSessionId(onChatScreen = true, openingSessionId = null, openSessionId = "a", parentSessionId = null))
    }

    @Test
    fun `away from the chat screen no chat is current`() {
        assertNull(drawerCurrentSessionId(onChatScreen = false, openingSessionId = "b", openSessionId = "a", parentSessionId = null))
    }

    @Test
    fun `a chat still being opened is current before the old one is replaced`() {
        assertEquals("b", drawerCurrentSessionId(onChatScreen = true, openingSessionId = "b", openSessionId = "a", parentSessionId = null))
    }

    @Test
    fun `a subagent transcript highlights its parent chat`() {
        val current =
            drawerCurrentSessionId(onChatScreen = true, openingSessionId = null, openSessionId = "child", parentSessionId = "parent")

        assertEquals("parent", current)
    }

    @Test
    fun `a new chat without a session has no current row`() {
        assertNull(drawerCurrentSessionId(onChatScreen = true, openingSessionId = null, openSessionId = null, parentSessionId = null))
    }

    @Test
    fun `a running chat is not marked as the open one`() {
        val rows = recent(listOf(ref("a"), ref("b")), active = setOf("b"))
        val current = drawerCurrentSessionId(onChatScreen = true, openingSessionId = null, openSessionId = "a", parentSessionId = null)

        assertEquals(listOf("a"), rows.filter { it.id == current }.map { it.id })
        assertEquals(listOf(false, true), rows.map { it.isRunning })
    }
}
