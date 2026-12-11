package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException

/**
 * Chat worktrees on a remote OpenCode server, made and removed through the server's own worktree
 * API: the app has no shell there to run git with ([ChatWorktrees] is the on-device version).
 *
 * The server picks the folder, outside the project, so every folder made here is recorded
 * ([ChatWorktreePaths.rememberServerWorktree]) for the lists and labels to file the chat under its
 * project as they do a worktree chat on this device.
 */
class ServerChatWorktrees(
    private val backend: OpenCodeBackend,
) : ChatWorktreeMaker {
    override val onServer: Boolean = true

    /**
     * Whether [directory] is in one of the server's projects, which only a git repository is: a
     * folder outside any has OpenCode's `global` project.
     */
    override suspend fun isRepository(directory: String): Boolean =
        catching { backend.currentProject(directory) }
            ?.let { it.id != GLOBAL_PROJECT && it.worktree.isNotBlank() && it.worktree != "/" }
            ?: false

    /**
     * Asks the server for a worktree of [directory]'s project named [slug]. The server names the
     * branch and runs the project's start command in the new folder, which stands in for the
     * on-device version's `.worktreeinclude` copy.
     */
    override suspend fun create(
        directory: String,
        slug: String,
    ): Result<ChatWorktree> =
        runCatching {
            val project = backend.currentProject(directory)
            val worktree = backend.createWorktree(directory, slug)
            ChatWorktreePaths.rememberServerWorktree(worktree.directory, project.worktree)
            ChatWorktree(path = worktree.directory, branch = worktree.branch.orEmpty())
        }.onFailure { if (it is CancellationException) throw it }

    /**
     * Removes [path], the server worktree of the deleted chat [sessionId], when nothing in it would
     * be lost: no other chat of the server works there ([chatsOfOwner], archived ones included), it
     * has no uncommitted changes, and its branch has no changes against the default branch. On this
     * device `git branch -d` keeps a branch nobody merged; the V1 server's remove deletes the branch
     * either way, so that check is made here, before asking. Whenever one of the answers cannot be
     * had, the worktree stays: removing work is the worse mistake.
     */
    suspend fun removeUnlessShared(
        sessionId: String,
        path: String,
        chatsOfOwner: suspend () -> List<OpenCodeSession>,
    ): ChatWorktreeRemoval {
        val project = ChatWorktreePaths.serverProjectOf(path) ?: return ChatWorktreeRemoval.NOT_REMOVED
        val folder = WorkspaceFolders.normalize(path)
        val chats = catching { chatsOfOwner() }
        val removal =
            when {
                chats == null -> ChatWorktreeRemoval.IN_USE
                chats.any { it.id != sessionId && it.directory?.let(WorkspaceFolders::normalize) == folder } ->
                    ChatWorktreeRemoval.IN_USE
                else -> removeIfNothingLost(project, path)
            }
        if (removal == ChatWorktreeRemoval.REMOVED) ChatWorktreePaths.forgetServerWorktree(path)
        return removal
    }

    /** Removes [path] when it has no uncommitted changes and no changes against the default branch. */
    private suspend fun removeIfNothingLost(
        project: String,
        path: String,
    ): ChatWorktreeRemoval {
        val uncommitted = catching { backend.vcsStatus(path) }
        val unmerged = uncommitted?.takeIf { it.isEmpty() }?.let { catching { backend.vcsDiff(path, BRANCH_DIFF_MODE) } }
        return when {
            uncommitted == null -> ChatWorktreeRemoval.NOT_REMOVED
            uncommitted.isNotEmpty() -> ChatWorktreeRemoval.KEPT_CHANGES
            unmerged == null -> ChatWorktreeRemoval.NOT_REMOVED
            unmerged.isNotEmpty() -> ChatWorktreeRemoval.KEPT_CHANGES
            catching { backend.removeWorktree(project, path) } == null -> ChatWorktreeRemoval.NOT_REMOVED
            else -> ChatWorktreeRemoval.REMOVED
        }
    }

    /** [block]'s result, or null when it failed; a cancellation still cancels. */
    private suspend fun <T> catching(block: suspend () -> T): T? =
        try {
            block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }

    private companion object {
        const val GLOBAL_PROJECT = "global"

        /** OpenCode's diff of the checkout against the default branch, commits included. */
        const val BRANCH_DIFF_MODE = "branch"
    }
}
