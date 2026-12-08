package com.yugahashimoto.andcode.feature.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class ChatWorktreePathsTest {
    @Test
    fun `a folder directly under a project's chat worktrees belongs to that project`() {
        assertEquals("/workspace/app", ChatWorktreePaths.projectOf("/workspace/app/.andcode/worktrees/fix-login-ab12"))
        assertEquals("/workspace/app", ChatWorktreePaths.projectOf("/workspace/app/.andcode/worktrees/fix-login-ab12/"))
        assertEquals("fix-login-ab12", ChatWorktreePaths.nameOf("/workspace/app/.andcode/worktrees/fix-login-ab12"))
    }

    @Test
    fun `anything else is not a chat worktree`() {
        assertNull(ChatWorktreePaths.projectOf("/workspace/app"))
        assertNull(ChatWorktreePaths.projectOf("/workspace/app/.andcode/worktrees"))
        assertNull(ChatWorktreePaths.projectOf("/workspace/app/.andcode/worktrees/"))
        // A folder inside a worktree is not the worktree: its chat runs in a subfolder of it.
        assertNull(ChatWorktreePaths.projectOf("/workspace/app/.andcode/worktrees/fix/src"))
        assertNull(ChatWorktreePaths.projectOf("/workspace/app/andcode/worktrees/fix"))
        assertNull(ChatWorktreePaths.nameOf("/workspace/app"))
    }

    @Test
    fun `lists see a worktree chat's folder as its project`() {
        assertEquals("/workspace/app", ChatWorktreePaths.projectOrSelf("/workspace/app/.andcode/worktrees/x-1a2b"))
        assertEquals("/workspace/other", ChatWorktreePaths.projectOrSelf("/workspace/other"))
    }

    @Test
    fun `the name is the first words of the message plus the suffix`() {
        assertEquals("fix-the-login-screen-k3x9", ChatWorktreePaths.slug("Fix the login screen's crash on rotate", "k3x9"))
        assertEquals("add-oauth2-k3x9", ChatWorktreePaths.slug("  Add OAuth2!! ", "k3x9"))
    }

    @Test
    fun `a message with no ascii words is named chat`() {
        assertEquals("chat-k3x9", ChatWorktreePaths.slug("ログイン画面を直して", "k3x9"))
        assertEquals("chat-k3x9", ChatWorktreePaths.slug("", "k3x9"))
    }

    @Test
    fun `a long first word is cut without leaving a trailing dash`() {
        val slug = ChatWorktreePaths.slug("a".repeat(31) + " b", "k3x9")
        assertEquals("a".repeat(31) + "-k3x9", slug)
    }

    @Test
    fun `the suffix is four lowercase letters or digits`() {
        val suffix = ChatWorktreePaths.randomSuffix(Random(7))
        assertEquals(4, suffix.length)
        assert(suffix.all { it in 'a'..'z' || it in '0'..'9' }) { suffix }
    }
}
