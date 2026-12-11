package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatLifecycleRepositoryTest {
    @Test
    fun `scheduled delete hides the chat at once and deletes it after the undo window`() =
        runTest {
            val target = FakeTarget("claude", active = mutableListOf(session("a")))
            val forgotten = mutableListOf<String>()
            val lifecycle = lifecycle(this, listOf(target), forgotten = forgotten)

            lifecycle.scheduleDelete(setOf("a"))
            runCurrent()

            assertEquals(setOf("a"), lifecycle.pendingDeletion.value)
            assertTrue(target.deletedIds.isEmpty())

            advanceTimeBy(ChatLifecycleRepository.UNDO_WINDOW_MILLIS + 1)
            runCurrent()

            assertEquals(listOf("a"), target.deletedIds)
            assertEquals(listOf("a"), forgotten)
            assertTrue(lifecycle.pendingDeletion.value.isEmpty())
        }

    @Test
    fun `undo inside the window keeps the chat`() =
        runTest {
            val target = FakeTarget("claude", active = mutableListOf(session("a")))
            val lifecycle = lifecycle(this, listOf(target))

            lifecycle.scheduleDelete(setOf("a"))
            advanceTimeBy(1_000)
            lifecycle.undoDelete(setOf("a"))
            advanceUntilIdle()

            assertTrue(target.deletedIds.isEmpty())
            assertTrue(lifecycle.pendingDeletion.value.isEmpty())
        }

    @Test
    fun `a failed delete is reported with its reason and keeps local state`() =
        runTest {
            val target = FakeTarget("codex", active = mutableListOf(session("a"))).apply { deleteError = "thread/delete not supported" }
            val forgotten = mutableListOf<String>()
            val lifecycle = lifecycle(this, listOf(target), forgotten = forgotten)
            val reports = mutableListOf<ChatActionReport>()
            val collector = launch { lifecycle.reports.collect { reports += it } }
            runCurrent()

            val result = lifecycle.deleteNow(mapOf("a" to "codex"))

            assertEquals(mapOf("a" to "thread/delete not supported"), result.failed)
            assertTrue(forgotten.isEmpty())
            runCurrent()
            assertEquals(ChatAction.DELETE, reports.single().action)
            collector.cancel()
        }

    @Test
    fun `a deleted chat's folder is read before the delete and handed on after it`() =
        runTest {
            val target =
                FakeTarget(
                    "claude",
                    active =
                        mutableListOf(
                            session("a").copy(directory = "/workspace/app/.andcode/worktrees/fix-ab12"),
                            session("b").copy(directory = "/workspace/app"),
                        ),
                )
            val deleted = mutableListOf<Pair<String, String?>>()
            val owners = mutableSetOf<String?>()
            val lifecycle =
                ChatLifecycleRepository(
                    targets = { listOf(target) },
                    ownerOf = { "claude" },
                    scope = backgroundScope,
                    forgetLocally = { id, folder ->
                        deleted += id to folder?.directory
                        owners += folder?.owner?.id
                    },
                    // Read from the runtime's own list, which the delete empties, as the chat lists may.
                    directoryOf = { id -> target.active.firstOrNull { it.id == id }?.directory },
                )

            lifecycle.deleteNow(mapOf("a" to null, "b" to null))

            assertTrue(target.active.isEmpty())
            assertEquals(
                setOf("a" to "/workspace/app/.andcode/worktrees/fix-ab12", "b" to "/workspace/app"),
                deleted.toSet(),
            )
            // The runtime that owned them comes with the folders: the one to ask who still uses one.
            assertEquals(setOf<String?>("claude"), owners)
        }

    @Test
    fun `an archived chat deleted for good hands on the folder the archive gave`() =
        runTest {
            val target = FakeTarget("claude", archived = mutableListOf(session("a", archivedAt = 5)))
            val deleted = mutableListOf<Pair<String, String?>>()
            val lifecycle =
                ChatLifecycleRepository(
                    targets = { listOf(target) },
                    ownerOf = { null },
                    scope = backgroundScope,
                    forgetLocally = { id, folder -> deleted += id to folder?.directory },
                    // An archived chat is in no chat list.
                    directoryOf = { null },
                )

            lifecycle.deleteNow(mapOf("a" to "claude"), folders = mapOf("a" to "/workspace/app/.andcode/worktrees/fix-ab12"))

            assertEquals(listOf("a" to "/workspace/app/.andcode/worktrees/fix-ab12"), deleted)
        }

    @Test
    fun `a chat on a remote server hands on no folder, since its paths are not this device's`() =
        runTest {
            val target = FakeTarget("server", active = mutableListOf(session("a")), type = RuntimeType.REMOTE)
            val deleted = mutableListOf<Pair<String, String?>>()
            val lifecycle =
                ChatLifecycleRepository(
                    targets = { listOf(target) },
                    ownerOf = { "server" },
                    scope = backgroundScope,
                    forgetLocally = { id, folder -> deleted += id to folder?.directory },
                    directoryOf = { "/workspace/app/.andcode/worktrees/fix-ab12" },
                )

            lifecycle.deleteNow(mapOf("a" to null), folders = mapOf("a" to "/workspace/app/.andcode/worktrees/fix-ab12"))

            assertEquals(listOf("a" to null), deleted)
        }

    @Test
    fun `a chat in a worktree the remote server made hands on that folder`() =
        runTest {
            val worktree = "/home/me/.local/share/opencode/worktree/p1/fix-ab12"
            ChatWorktreePaths.rememberServerWorktree(worktree, "/srv/app")
            try {
                val target = FakeTarget("server", active = mutableListOf(session("a")), type = RuntimeType.REMOTE)
                val deleted = mutableListOf<Pair<String, String?>>()
                val lifecycle =
                    ChatLifecycleRepository(
                        targets = { listOf(target) },
                        ownerOf = { "server" },
                        scope = backgroundScope,
                        forgetLocally = { id, folder -> deleted += id to folder?.directory },
                        directoryOf = { worktree },
                    )

                lifecycle.deleteNow(mapOf("a" to null))

                assertEquals(listOf("a" to worktree), deleted)
            } finally {
                ChatWorktreePaths.clearServerWorktrees()
            }
        }

    @Test
    fun `a chat whose delete failed is not handed on`() =
        runTest {
            val target = FakeTarget("codex", active = mutableListOf(session("a"))).apply { deleteError = "nope" }
            val deleted = mutableListOf<String>()
            val lifecycle =
                ChatLifecycleRepository(
                    targets = { listOf(target) },
                    ownerOf = { "codex" },
                    scope = backgroundScope,
                    forgetLocally = { id, _ -> deleted += id },
                    directoryOf = { "/workspace/app/.andcode/worktrees/x-ab12" },
                )

            lifecycle.deleteNow(mapOf("a" to null))

            assertTrue(deleted.isEmpty())
        }

    @Test
    fun `actions go only to the owning runtime when it is known`() =
        runTest {
            val owner = FakeTarget("opencode", active = mutableListOf(session("a")))
            val other = FakeTarget("claude", active = mutableListOf(session("a")))
            val lifecycle = lifecycle(this, listOf(owner, other), owners = mapOf("a" to "opencode"))

            lifecycle.archive(mapOf("a" to null))

            assertEquals(listOf("a"), owner.archivedIds)
            assertTrue(other.archivedIds.isEmpty())
        }

    @Test
    fun `restore that a backend cannot do is reported as unsupported`() =
        runTest {
            val target = FakeTarget("opencode", archived = mutableListOf(session("a"))).apply { canRestore = false }
            val restored = mutableListOf<String>()
            val lifecycle = lifecycle(this, listOf(target), restored = restored)

            val result = lifecycle.restore(mapOf("a" to "opencode"))

            assertEquals(mapOf("a" to ChatLifecycleRepository.UNSUPPORTED), result.failed)
            assertTrue(restored.isEmpty())
        }

    @Test
    fun `restore records the chat so auto-archive leaves it alone`() =
        runTest {
            val target = FakeTarget("claude", archived = mutableListOf(session("a")))
            val restored = mutableListOf<String>()
            val lifecycle = lifecycle(this, listOf(target), restored = restored)

            val result = lifecycle.restore(mapOf("a" to "claude"))

            assertEquals(setOf("a"), result.succeeded)
            assertEquals(listOf("a"), restored)
            assertTrue(target.archived.isEmpty())
        }

    @Test
    fun `archived chats from every runtime are listed newest archive first`() =
        runTest {
            val first = FakeTarget("claude", archived = mutableListOf(session("old", archivedAt = 10)))
            val second = FakeTarget("codex", archived = mutableListOf(session("new", archivedAt = 20)))
            val broken = FakeTarget("remote").apply { listError = true }
            val lifecycle = lifecycle(this, listOf(first, second, broken))

            val chats = lifecycle.listArchived()

            assertEquals(listOf("new", "old"), chats.map { it.session.id })
            assertEquals(listOf("codex", "claude"), chats.map { it.runtimeId })
        }

    @Test
    fun `rename goes to the owning runtime with the name trimmed`() =
        runTest {
            val owner = FakeTarget("claude", active = mutableListOf(session("a")))
            val other = FakeTarget("codex", active = mutableListOf(session("a")))
            val lifecycle = lifecycle(this, listOf(owner, other))

            val result = lifecycle.rename("a", "claude", "  Login bug  ")

            assertEquals(setOf("a"), result.succeeded)
            assertEquals("Login bug", owner.active.single().title)
            assertEquals("a", other.active.single().title)
        }

    @Test
    fun `a blank name renames nothing and reports nothing`() =
        runTest {
            val target = FakeTarget("claude", active = mutableListOf(session("a")))
            val lifecycle = lifecycle(this, listOf(target))
            val reports = mutableListOf<ChatActionReport>()
            val collector = launch { lifecycle.reports.collect { reports += it } }
            runCurrent()

            val result = lifecycle.rename("a", "claude", "   ")

            assertEquals(ChatActionResult(), result)
            assertEquals("a", target.active.single().title)
            runCurrent()
            assertTrue(reports.isEmpty())
            collector.cancel()
        }

    @Test
    fun `a rename the runtime cannot do is reported as unsupported`() =
        runTest {
            val target = FakeTarget("remote", active = mutableListOf(session("a"))).apply { canRename = false }
            val lifecycle = lifecycle(this, listOf(target))
            val reports = mutableListOf<ChatActionReport>()
            val collector = launch { lifecycle.reports.collect { reports += it } }
            runCurrent()

            val result = lifecycle.rename("a", "remote", "Login bug")

            assertEquals(mapOf("a" to ChatLifecycleRepository.UNSUPPORTED), result.failed)
            runCurrent()
            assertEquals(ChatAction.RENAME, reports.single().action)
            collector.cancel()
        }

    private fun lifecycle(
        scope: TestScope,
        targets: List<RuntimeTarget>,
        owners: Map<String, String> = emptyMap(),
        forgotten: MutableList<String> = mutableListOf(),
        restored: MutableList<String> = mutableListOf(),
    ) = ChatLifecycleRepository(
        targets = { targets },
        ownerOf = owners::get,
        scope = scope.backgroundScope,
        forgetLocally = { id, _ -> forgotten += id },
        onRestored = { restored += it },
    )

    private fun session(
        id: String,
        archivedAt: Long? = null,
    ) = OpenCodeSession(id = id, title = id, time = OpenCodeTime(created = 1, updated = 1, archived = archivedAt))

    private class FakeTarget(
        override val id: String,
        val active: MutableList<OpenCodeSession> = mutableListOf(),
        val archived: MutableList<OpenCodeSession> = mutableListOf(),
        override val type: RuntimeType = RuntimeType.LOCAL,
    ) : RuntimeTarget {
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Disconnected)

        val deletedIds = mutableListOf<String>()
        val archivedIds = mutableListOf<String>()
        var deleteError: String? = null
        var canRestore = true
        var canRename = true
        var listError = false

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = active

        override suspend fun listArchivedSessions(directory: String?): List<OpenCodeSession> {
            if (listError) error("unreachable")
            return archived
        }

        override suspend fun deleteSession(sessionId: String): Boolean {
            deleteError?.let { error(it) }
            val removed = active.removeAll { it.id == sessionId } or archived.removeAll { it.id == sessionId }
            if (removed) deletedIds += sessionId
            return removed
        }

        override suspend fun archiveSession(sessionId: String): OpenCodeSession {
            val session = active.first { it.id == sessionId }
            active.remove(session)
            archived += session
            archivedIds += sessionId
            return session
        }

        override suspend fun unarchiveSession(sessionId: String): OpenCodeSession {
            if (!canRestore) throw UnsupportedOperationException("no restore")
            val session = archived.first { it.id == sessionId }
            archived.remove(session)
            active += session
            return session
        }

        override suspend fun renameSession(
            sessionId: String,
            title: String,
        ): OpenCodeSession {
            if (!canRename) throw UnsupportedOperationException("no rename")
            val index = active.indexOfFirst { it.id == sessionId }
            if (index < 0) error("not found")
            return active[index].copy(title = title).also { active[index] = it }
        }

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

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
}
