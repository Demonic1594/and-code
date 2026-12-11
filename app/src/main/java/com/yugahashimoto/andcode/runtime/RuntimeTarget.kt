package com.yugahashimoto.andcode.runtime

import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeProject
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.feature.workspace.ChatWorktreePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeoutOrNull

enum class RuntimeType {
    LOCAL,
    REMOTE,
}

/** How much a session asks the user before using a tool; see [RuntimeTarget.sessionApproval]. */
enum class SessionApproval {
    /** Whatever the mode does not already forbid reaches the app's approval prompt. */
    ASKS,

    /** File edits and shell commands run without asking (accept edits); other tools may still ask. */
    EDITS_AND_COMMANDS_PREAPPROVED,

    /** Nothing asks (full access, bypass, or every request answered automatically). */
    NEVER_ASKS,
}

sealed interface RuntimeState {
    data object Disconnected : RuntimeState

    data object Connecting : RuntimeState

    data class Connected(val version: String) : RuntimeState

    data class Unavailable(val reason: String) : RuntimeState

    data class Failed(val message: String) : RuntimeState
}

data class WorkspaceRef(
    val id: String,
    val name: String,
    val path: String,
)

internal fun mergeWorkspaceRefs(
    currentDirectory: String?,
    sessions: List<OpenCodeSession>,
    projects: List<OpenCodeProject>,
): List<WorkspaceRef> {
    val workspaces = linkedMapOf<String, WorkspaceRef>()

    fun add(
        path: String?,
        preferredName: String? = null,
    ) {
        val normalized = path?.trim()?.takeIf { it.isNotEmpty() && it != "/" } ?: return
        val fallbackName =
            normalized
                .trimEnd('/', '\\')
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .ifBlank { normalized }
        val existing = workspaces[normalized]
        val name =
            preferredName?.trim()?.takeIf(String::isNotEmpty)
                ?: existing?.name
                ?: fallbackName
        workspaces[normalized] =
            WorkspaceRef(
                id = normalized,
                name = name,
                path = normalized,
            )
    }

    // A chat in its own worktree is listed under its project, not as a project of its own, however
    // the folder reaches this list: OpenCode may report a worktree it has worked in as a project.
    add(currentDirectory?.let(ChatWorktreePaths::projectOrSelf))
    sessions.forEach { add(it.directory?.let(ChatWorktreePaths::projectOrSelf)) }
    projects
        .asSequence()
        .filterNot { it.id == "global" }
        .forEach { project ->
            val chatWorktreeOf = ChatWorktreePaths.projectOf(project.worktree)
            if (chatWorktreeOf != null) add(chatWorktreeOf) else add(project.worktree, project.name)
        }

    return workspaces.values.toList()
}

internal fun mergeSessionLists(sessionLists: List<List<OpenCodeSession>>): List<OpenCodeSession> {
    val byId = linkedMapOf<String, OpenCodeSession>()
    sessionLists.flatten().forEach { session ->
        val existing = byId[session.id]
        val sessionUpdatedAt = session.time.updated ?: session.time.created
        val existingUpdatedAt = existing?.let { it.time.updated ?: it.time.created } ?: Long.MIN_VALUE
        if (existing == null || sessionUpdatedAt >= existingUpdatedAt) {
            byId[session.id] = session
        }
    }
    return byId.values.sortedByDescending { it.time.updated ?: it.time.created }
}

/**
 * The directories a read across a whole OpenCode runtime asks, since sessions and their state are
 * scoped to one: the server's own (null) and each known project's worktree.
 */
internal suspend fun projectDirectories(listProjects: suspend () -> List<OpenCodeProject>): List<String?> {
    val projects =
        try {
            listProjects()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Without the project list, the server's own directory is still worth asking.
            emptyList()
        }
    return buildList {
        add(null)
        projects
            .asSequence()
            .filterNot { it.id == "global" }
            .map { it.worktree }
            .filter { it.isNotBlank() && it != "/" }
            .forEach(::add)
    }.distinct()
}

/**
 * Records, for [ChatWorktreePaths], the worktrees a server made for each of [projects] through its
 * worktree API: they live outside the project's folder, so only this tells a chat in one apart from
 * a project of its own. Asked of every project at once; one that fails or is slow
 * ([BUSY_READ_TIMEOUT_MILLIS]) adds nothing.
 */
internal suspend fun rememberServerWorktrees(
    projects: List<OpenCodeProject>,
    worktreesOf: suspend (OpenCodeProject) -> List<String>,
) {
    coroutineScope {
        projects
            .filter { it.id != "global" && it.worktree.isNotBlank() && it.worktree != "/" }
            .map { project ->
                async {
                    val folders =
                        try {
                            withTimeoutOrNull(BUSY_READ_TIMEOUT_MILLIS) { worktreesOf(project) }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            null
                        }
                    folders.orEmpty().forEach { ChatWorktreePaths.rememberServerWorktree(it, project.worktree) }
                }
            }.awaitAll()
    }
}

/** How long a read across projects waits for any one of them before going on without it. */
internal const val BUSY_READ_TIMEOUT_MILLIS = 3_000L

/**
 * What [busy] reports as running across [directories], asked all at once. Null when none of them
 * could say. A project that fails, or takes longer than [BUSY_READ_TIMEOUT_MILLIS], adds nothing,
 * and the others' answers still count.
 */
internal suspend fun busyAcrossDirectories(
    directories: List<String?>,
    busy: suspend (String?) -> Set<String>?,
): Set<String>? {
    val answers =
        coroutineScope {
            directories
                .map { directory ->
                    async {
                        try {
                            withTimeoutOrNull(BUSY_READ_TIMEOUT_MILLIS) { busy(directory) }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            // A project whose instance cannot answer just has nothing to add.
                            null
                        }
                    }
                }.awaitAll()
                .filterNotNull()
        }
    return if (answers.isEmpty()) null else answers.flatten().toSet()
}

interface RuntimeTarget : OpenCodeBackend {
    val type: RuntimeType
    val state: StateFlow<RuntimeState>

    /**
     * Which Android-local agent this target drives, or null for remote targets.
     *
     * The UI branches on this rather than on [id] so that adding an agent never means hunting for
     * hardcoded id comparisons.
     */
    val agent: LocalAgent?
        get() = null

    val capabilities: RuntimeCapabilities
        get() = RuntimeCapabilities()

    /**
     * What a session [createSession] opens now would ask the user before using tools, from the
     * runtime's default permission mode.
     *
     * Kept next to each target's createSession, which picks that mode, so the two cannot drift: a
     * scheduled run opens its session through createSession, and the schedules feature reads this
     * to warn the user when a schedule an agent set up will not ask.
     */
    val sessionApproval: SessionApproval
        get() = SessionApproval.ASKS

    /**
     * Fires when this target's model catalog changed without anything reloading it, so the app
     * reloads the providers. Claude Code learns from a turn whether the account has Workflow, which
     * decides whether its models offer Ultracode.
     */
    val providerCatalogChanges: Flow<Unit>
        get() = emptyFlow()

    /** Latest known subscription rate-limit snapshot for this target, or null when unsupported/unknown. */
    val rateLimits: StateFlow<SubscriptionRateLimit?>
        get() = emptyRateLimits

    /** True when this target can report subscription rate limits (actively or passively). */
    val supportsRateLimits: Boolean
        get() = false

    /** True when [refreshRateLimits] can actively fetch updated rate limits on demand. */
    val canRefreshRateLimits: Boolean
        get() = false

    /** Refreshes [rateLimits] on demand when supported; no-op otherwise. */
    suspend fun refreshRateLimits() {}

    /**
     * Applies changes written to the target's local configuration store when the server cannot
     * take general config patches over HTTP (e.g. an on-device OpenCode V2 runtime).
     * Targets that apply changes over [updateConfig] do nothing here.
     */
    suspend fun applyLocalConfigChange() {}

    suspend fun connect(): Result<OpenCodeHealth>

    fun disconnect()

    suspend fun listWorkspaces(): List<WorkspaceRef>

    /**
     * [listMessages] for a background scan over chats the user has not opened. A target whose
     * [listMessages] fetches and stores history overrides this to read only what it already holds.
     * Null when it holds nothing for the chat yet, so the caller can look again later.
     */
    suspend fun listMessagesForScan(sessionId: String): List<OpenCodeMessage>? = listMessages(sessionId)
}

private val emptyRateLimits: StateFlow<SubscriptionRateLimit?> = MutableStateFlow<SubscriptionRateLimit?>(null).asStateFlow()

interface RuntimeConnectionStore {
    var selectedRuntimeId: String?

    fun connections(): List<com.yugahashimoto.andcode.data.connection.ConnectionProfile>

    fun upsertConnection(profile: com.yugahashimoto.andcode.data.connection.ConnectionProfile)

    fun deleteConnection(id: String)
}
