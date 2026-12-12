package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeWorktree
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerChatWorktreesTest {
    @After
    fun forgetWorktrees() = ChatWorktreePaths.clearServerWorktrees()

    @Test
    fun `a folder in a server project is a repository, one outside any is not`() =
        runTest {
            val backend = FakeBackend()
            val worktrees = ServerChatWorktrees(backend)

            assertTrue(worktrees.onServer)
            assertTrue(worktrees.isRepository("/srv/app"))
            backend.project = OpenCodeProject(id = "global", worktree = "/")
            assertFalse(worktrees.isRepository("/srv/notes"))
            backend.projectError = true
            assertFalse(worktrees.isRepository("/srv/app"))
        }

    @Test
    fun `a new worktree is filed under its project`() =
        runTest {
            val backend = FakeBackend()

            val worktree = ServerChatWorktrees(backend).create("/srv/app", "fix-login-ab12").getOrThrow()

            assertEquals(listOf("/srv/app" to "fix-login-ab12"), backend.created)
            assertEquals(ChatWorktree(path = WORKTREE, branch = "opencode/fix-login-ab12"), worktree)
            assertEquals("/srv/app", ChatWorktreePaths.projectOf(WORKTREE))
            assertEquals("/srv/app", ChatWorktreePaths.projectOrSelf(WORKTREE))
            assertEquals("fix-login-ab12", ChatWorktreePaths.nameOf(WORKTREE))
            // A server worktree is never one the on-device cleanup may touch.
            assertNull(ChatWorktreePaths.layoutProjectOf(WORKTREE))
        }

    @Test
    fun `a server that cannot make worktrees fails the create`() =
        runTest {
            val backend = FakeBackend().apply { createError = true }

            val result = ServerChatWorktrees(backend).create("/srv/app", "fix-ab12")

            assertTrue(result.isFailure)
            assertNull(ChatWorktreePaths.projectOf(WORKTREE))
        }

    @Test
    fun `a clean worktree no other chat uses is removed and forgotten`() =
        runTest {
            val backend = FakeBackend()
            ChatWorktreePaths.rememberServerWorktree(WORKTREE, "/srv/app")

            val removal = ServerChatWorktrees(backend).removeUnlessShared("a", WORKTREE) { listOf(session("a", WORKTREE)) }

            assertEquals(ChatWorktreeRemoval.REMOVED, removal)
            assertEquals(listOf("/srv/app" to WORKTREE), backend.removed)
            assertNull(ChatWorktreePaths.projectOf(WORKTREE))
        }

    @Test
    fun `a worktree another chat uses stays`() =
        runTest {
            val backend = FakeBackend()
            ChatWorktreePaths.rememberServerWorktree(WORKTREE, "/srv/app")

            val removal =
                ServerChatWorktrees(backend).removeUnlessShared("a", WORKTREE) {
                    listOf(session("a", WORKTREE), session("b", "$WORKTREE/"))
                }

            assertEquals(ChatWorktreeRemoval.IN_USE, removal)
            assertTrue(backend.removed.isEmpty())
        }

    @Test
    fun `uncommitted or unmerged work keeps the worktree`() =
        runTest {
            ChatWorktreePaths.rememberServerWorktree(WORKTREE, "/srv/app")
            val uncommitted = FakeBackend().apply { status = listOf(OpenCodeFileChange(file = "a.kt")) }
            val unmerged = FakeBackend().apply { branchDiff = listOf(OpenCodeFileChange(file = "b.kt")) }

            assertEquals(
                ChatWorktreeRemoval.KEPT_CHANGES,
                ServerChatWorktrees(uncommitted).removeUnlessShared("a", WORKTREE) { emptyList() },
            )
            assertEquals(
                ChatWorktreeRemoval.KEPT_CHANGES,
                ServerChatWorktrees(unmerged).removeUnlessShared("a", WORKTREE) { emptyList() },
            )
            assertEquals(listOf("branch"), unmerged.diffModes)
            assertTrue(uncommitted.removed.isEmpty() && unmerged.removed.isEmpty())
            assertEquals("/srv/app", ChatWorktreePaths.projectOf(WORKTREE))
        }

    @Test
    fun `a worktree stays whenever an answer cannot be had`() =
        runTest {
            ChatWorktreePaths.rememberServerWorktree(WORKTREE, "/srv/app")
            val noStatus = FakeBackend().apply { statusError = true }
            val refused = FakeBackend().apply { removeError = true }

            assertEquals(
                ChatWorktreeRemoval.IN_USE,
                ServerChatWorktrees(FakeBackend()).removeUnlessShared("a", WORKTREE) { error("offline") },
            )
            assertEquals(
                ChatWorktreeRemoval.NOT_REMOVED,
                ServerChatWorktrees(noStatus).removeUnlessShared("a", WORKTREE) { emptyList() },
            )
            assertEquals(
                ChatWorktreeRemoval.NOT_REMOVED,
                ServerChatWorktrees(refused).removeUnlessShared("a", WORKTREE) { emptyList() },
            )
            assertEquals("/srv/app", ChatWorktreePaths.projectOf(WORKTREE))
        }

    @Test
    fun `a folder the server never reported making is not touched`() =
        runTest {
            val backend = FakeBackend()

            val removal = ServerChatWorktrees(backend).removeUnlessShared("a", "/srv/app") { emptyList() }

            assertEquals(ChatWorktreeRemoval.NOT_REMOVED, removal)
            assertTrue(backend.removed.isEmpty())
        }

    private fun session(
        id: String,
        directory: String,
    ) = OpenCodeSession(id = id, title = id, directory = directory, time = OpenCodeTime(created = 1, updated = 1))

    private class FakeBackend : OpenCodeBackend {
        override val id: String = "server"
        override val displayName: String = "Server"
        override val kind: BackendKind = BackendKind.REMOTE

        var project = OpenCodeProject(id = "p1", worktree = "/srv/app")
        var projectError = false
        var createError = false
        var removeError = false
        var statusError = false
        var status = emptyList<OpenCodeFileChange>()
        var branchDiff = emptyList<OpenCodeFileChange>()
        val created = mutableListOf<Pair<String, String>>()
        val removed = mutableListOf<Pair<String, String>>()
        val diffModes = mutableListOf<String>()

        override suspend fun currentProject(directory: String?): OpenCodeProject {
            check(!projectError) { "offline" }
            return project
        }

        override suspend fun createWorktree(
            directory: String,
            name: String,
        ): OpenCodeWorktree {
            check(!createError) { "worktrees not supported" }
            created += directory to name
            return OpenCodeWorktree(directory = WORKTREE, name = name, branch = "opencode/$name")
        }

        override suspend fun removeWorktree(
            directory: String,
            worktree: String,
        ) {
            check(!removeError) { "refused" }
            removed += directory to worktree
        }

        override suspend fun vcsStatus(directory: String): List<OpenCodeFileChange> {
            check(!statusError) { "offline" }
            return status
        }

        override suspend fun vcsDiff(
            directory: String,
            mode: String,
            context: Int?,
        ): List<OpenCodeFileChange> {
            diffModes += mode
            return branchDiff
        }

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.19.6")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }

    private companion object {
        const val WORKTREE = "/home/me/.local/share/opencode/worktree/p1/fix-login-ab12"
    }
}
