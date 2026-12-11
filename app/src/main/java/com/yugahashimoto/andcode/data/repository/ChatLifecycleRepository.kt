package com.yugahashimoto.andcode.data.repository

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/** An archived chat and the runtime that owns it. */
data class ArchivedChat(
    val runtimeId: String,
    val agent: LocalAgent?,
    val session: OpenCodeSession,
)

/**
 * What happened to each chat an action was asked for. [failed] maps a chat id to the reason the
 * runtime gave, so the UI can say why a chat is still there instead of letting it quietly reappear.
 */
data class ChatActionResult(
    val succeeded: Set<String> = emptySet(),
    val failed: Map<String, String> = emptyMap(),
)

/**
 * The folder a deleted chat worked in, and the runtime that owned the chat, for what the app made
 * there and may have to clean up (the chat's own worktree): on this device, or a worktree the app
 * had a remote OpenCode server make.
 */
data class ChatFolder(
    val directory: String,
    val owner: RuntimeTarget,
)

/** Which action a [ChatActionResult] reports, for the message shown afterwards. */
enum class ChatAction { DELETE, ARCHIVE, RESTORE, RENAME }

data class ChatActionReport(
    val action: ChatAction,
    val result: ChatActionResult,
)

/**
 * The one place chats are deleted, archived, restored and renamed.
 *
 * Each call goes to the runtime that owns the chat (from [ownerOf], or every runtime when that is
 * unknown), reports per chat whether it worked, and on a delete also clears what the app itself
 * kept about the chat ([forgetLocally]: pin, draft, unread mark, the chat's own worktree), so
 * nothing of a deleted chat is left behind.
 *
 * A delete from the drawer is not sent at once: [scheduleDelete] hides the chats ([pendingDeletion])
 * for [undoWindowMillis] first, so the snackbar's Undo can take it back. Only after that does the
 * delete reach the runtime, and its outcome arrives on [reports]. If the process dies inside the
 * window the delete never happens and the chat comes back, which is the safe way to fail.
 */
class ChatLifecycleRepository(
    private val targets: () -> List<RuntimeTarget>,
    private val ownerOf: (String) -> String?,
    private val scope: CoroutineScope,
    /**
     * Given each deleted chat and, for one whose folder the app may have made (see
     * [cleanableFolder]), its folder and runtime; must not block.
     */
    private val forgetLocally: (sessionId: String, folder: ChatFolder?) -> Unit,
    private val onRestored: (String) -> Unit = {},
    private val onArchived: (String) -> Unit = {},
    private val onChatsChanged: () -> Unit = {},
    private val undoWindowMillis: Long = UNDO_WINDOW_MILLIS,
    /**
     * The folder a chat in the chat lists works in, for what the app made there and may have to
     * clean up (a chat's own worktree). Read before the delete is sent: the lists can drop the chat
     * as soon as its runtime reports it gone, and the folder with it.
     */
    private val directoryOf: (String) -> String? = { null },
) {
    private val mutablePendingDeletion = MutableStateFlow<Set<String>>(emptySet())

    /** Chats waiting out the undo window. Lists hide them as if they were already gone. */
    val pendingDeletion: StateFlow<Set<String>> = mutablePendingDeletion.asStateFlow()

    private val mutableReports = MutableSharedFlow<ChatActionReport>(extraBufferCapacity = 16)

    /** The outcome of every delete, archive, restore and rename, for the snackbar. */
    val reports: SharedFlow<ChatActionReport> = mutableReports.asSharedFlow()

    private val pendingJobs = mutableMapOf<Set<String>, Job>()

    /**
     * Hides [requested] now and deletes them once the undo window passes without [undoDelete].
     * Returns the chats actually scheduled, which is what Undo has to pass back: any already waiting
     * from an earlier delete keep their own window.
     */
    fun scheduleDelete(requested: Set<String>): Set<String> {
        var sessionIds = emptySet<String>()
        mutablePendingDeletion.update { pending ->
            sessionIds = requested - pending
            pending + sessionIds
        }
        if (sessionIds.isEmpty()) return emptySet()
        val job =
            scope.launch {
                delay(undoWindowMillis)
                synchronized(pendingJobs) { pendingJobs.remove(sessionIds) }
                try {
                    deleteNow(sessionIds.associateWith { null })
                } finally {
                    mutablePendingDeletion.update { it - sessionIds }
                }
            }
        synchronized(pendingJobs) { pendingJobs[sessionIds] = job }
        return sessionIds
    }

    /** Cancels a [scheduleDelete] that has not run yet; the chats show again. */
    fun undoDelete(sessionIds: Set<String>) {
        val job = synchronized(pendingJobs) { pendingJobs.remove(sessionIds) } ?: return
        job.cancel()
        mutablePendingDeletion.update { it - sessionIds }
    }

    /**
     * Deletes each chat on its runtime right away. The map's values name the owning runtime when the
     * caller knows it (the Archive screen does); null looks it up via [ownerOf]. [folders] gives the
     * folder of a chat the caller already has, which an archived chat needs: it is in no chat list,
     * so [directoryOf] cannot find it.
     */
    suspend fun deleteNow(
        chats: Map<String, String?>,
        folders: Map<String, String?> = emptyMap(),
    ): ChatActionResult {
        val cleanable = chats.mapValues { (id, runtimeId) -> cleanableFolder(id, runtimeId, folders[id]) }
        val result = runOnOwners(chats) { target, id -> target.deleteSession(id) }
        result.succeeded.forEach { id -> forgetLocally(id, cleanable[id]) }
        return report(ChatAction.DELETE, result)
    }

    /**
     * The folder of a chat the app may have made something in: any folder of a chat on this device,
     * and on a remote server only a worktree the server reported making
     * ([ChatWorktreePaths.serverProjectOf]). Any other remote path names a folder on that machine,
     * which a cleanup must never mistake for one of this device's.
     */
    private fun cleanableFolder(
        sessionId: String,
        runtimeId: String?,
        known: String?,
    ): ChatFolder? {
        val ownerId = runtimeId ?: ownerOf(sessionId)
        val owner = targets().firstOrNull { it.id == ownerId } ?: return null
        val directory = (known ?: directoryOf(sessionId))?.takeIf(String::isNotBlank) ?: return null
        return when (owner.type) {
            RuntimeType.LOCAL -> ChatFolder(directory, owner)
            RuntimeType.REMOTE -> ChatWorktreePaths.serverProjectOf(directory)?.let { ChatFolder(directory, owner) }
        }
    }

    suspend fun archive(chats: Map<String, String?>): ChatActionResult {
        val result = runOnOwners(chats) { target, id -> target.archiveSession(id) }
        result.succeeded.forEach(onArchived)
        return report(ChatAction.ARCHIVE, result)
    }

    suspend fun restore(chats: Map<String, String?>): ChatActionResult {
        val result = runOnOwners(chats) { target, id -> target.unarchiveSession(id) }
        result.succeeded.forEach(onRestored)
        return report(ChatAction.RESTORE, result)
    }

    /**
     * Gives a chat the name the user typed, on the runtime that owns it ([runtimeId], or a lookup via
     * [ownerOf] when null). A blank name changes nothing: no runtime takes an empty title back as
     * "name it for me", so it is refused here rather than saved as an empty row in the drawer.
     */
    suspend fun rename(
        sessionId: String,
        runtimeId: String?,
        title: String,
    ): ChatActionResult {
        val name = title.trim()
        if (name.isEmpty()) return ChatActionResult()
        val result = runOnOwners(mapOf(sessionId to runtimeId)) { target, id -> target.renameSession(id, name) }
        return report(ChatAction.RENAME, result)
    }

    /** Every runtime's archived chats, newest first. A runtime that cannot be reached adds none. */
    suspend fun listArchived(): List<ArchivedChat> =
        supervisorScope {
            targets()
                .map { target ->
                    async {
                        runCatching { target.listArchivedSessions() }.getOrDefault(emptyList())
                            .map { ArchivedChat(target.id, target.agent, it) }
                    }
                }.awaitAll()
                .flatten()
                .distinctBy { it.runtimeId to it.session.id }
                .sortedByDescending { it.session.time.archived ?: it.session.time.updated ?: it.session.time.created }
        }

    private suspend fun report(
        action: ChatAction,
        result: ChatActionResult,
    ): ChatActionResult {
        onChatsChanged()
        mutableReports.emit(ChatActionReport(action, result))
        return result
    }

    /**
     * Runs [action] for every chat on its owning runtime, or on every runtime when the owner is not
     * known, in parallel. A chat counts as done when any runtime it was sent to succeeded; otherwise
     * the owner's error (or the first one, when the owner is unknown) is its reason.
     */
    private suspend fun runOnOwners(
        chats: Map<String, String?>,
        action: suspend (RuntimeTarget, String) -> Any,
    ): ChatActionResult {
        if (chats.isEmpty()) return ChatActionResult()
        val available = targets()
        val outcomes =
            supervisorScope {
                chats.map { (id, runtimeId) ->
                    async {
                        val owner = (runtimeId ?: ownerOf(id))?.let { owner -> available.filter { it.id == owner } }
                        val candidates = owner?.takeIf { it.isNotEmpty() } ?: available
                        val attempts = candidates.map { target -> runCatching { action(target, id) } }
                        val ok = attempts.any { attempt -> attempt.getOrNull().let { it != null && it != false } }
                        id to if (ok) null else failureReason(attempts)
                    }
                }.awaitAll()
            }
        return ChatActionResult(
            succeeded = outcomes.filter { it.second == null }.map { it.first }.toSet(),
            failed = outcomes.mapNotNull { (id, reason) -> reason?.let { id to it } }.toMap(),
        )
    }

    private fun failureReason(attempts: List<Result<Any>>): String =
        attempts.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { error ->
            when (error) {
                is UnsupportedOperationException -> UNSUPPORTED
                else -> error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
            }
        } ?: NOT_FOUND

    companion object {
        const val UNDO_WINDOW_MILLIS = 5_000L

        /** Reasons the UI replaces with its own localized text. */
        const val UNSUPPORTED = "unsupported"
        const val NOT_FOUND = "not-found"
    }
}
