package com.yugahashimoto.andcode.feature.workspace

import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.feature.workspace.WorkspaceShell.Companion.quote
import com.yugahashimoto.andcode.runtime.local.LocalRuntimeCommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** The git worktree one chat works in: its folder, and the branch checked out there. */
data class ChatWorktree(
    val path: String,
    val branch: String,
)

/** What deleting a chat did to its worktree. */
enum class ChatWorktreeRemoval {
    /** The folder is gone. Its branch went too if it was merged; otherwise the branch keeps the commits. */
    REMOVED,

    /** The folder had uncommitted changes or untracked files, so it was left as it is. */
    KEPT_CHANGES,

    /** Not one of the app's chat worktrees, or git refused; nothing was touched. */
    NOT_REMOVED,

    /**
     * Another chat still works in the folder (a fork works in its parent's), or which chats do could
     * not be found out; nothing was touched.
     */
    IN_USE,
}

/**
 * Where the app puts the worktree of a chat that asked for its own, and how it names one.
 *
 * The layout follows Claude Code's own `--worktree` (`.claude/worktrees/<name>` on a
 * `worktree-<name>` branch): inside the repository, so the chat's folder sits under its project and
 * lists with it, and hidden from the main checkout through `.git/info/exclude`, so nothing tracked
 * changes. Pure functions of the path, so the lists and labels can recognise a worktree chat by its
 * folder, with one exception: a remote OpenCode server makes a chat's worktree through its own API
 * and puts it where it likes, outside the project ([rememberServerWorktree]), so those folders are
 * recognised from a record of what the server reported instead.
 */
object ChatWorktreePaths {
    /** The folder under a repository's root that holds the chats' worktrees. */
    const val FOLDER = ".andcode/worktrees"

    /** Every chat worktree's branch starts with this, so they are easy to find in `git branch`. */
    const val BRANCH_PREFIX = "andcode/"

    private const val SLUG_WORDS = 4
    private const val SLUG_MAX_LENGTH = 32
    private const val SUFFIX_LENGTH = 4
    private const val SUFFIX_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
    private val nonSlugCharacters = Regex("[^a-z0-9]+")

    /** Worktree folder on a remote server to its project's folder there; see [rememberServerWorktree]. */
    private val serverWorktrees = ConcurrentHashMap<String, String>()

    /**
     * The project whose chat worktree [path] is, or null when [path] is not one: exactly one folder
     * directly under the project's [FOLDER], or a worktree a server reported
     * ([rememberServerWorktree]).
     */
    fun projectOf(path: String): String? = layoutProjectOf(path) ?: serverProjectOf(path)

    /**
     * Records that the remote server's [path] is a worktree it made of [project], from the
     * worktree it just made for a chat or the list it keeps of them. Kept for the life of the
     * process, keyed by folder alone: two servers giving the very same folder to different projects
     * is not a case worth a key per server.
     */
    fun rememberServerWorktree(
        path: String,
        project: String,
    ) {
        if (path.isBlank() || project.isBlank()) return
        val folder = WorkspaceFolders.normalize(path)
        val root = WorkspaceFolders.normalize(project)
        if (folder == root) return
        serverWorktrees[folder] = root
    }

    /** The project of [path] when it is a worktree a server made ([rememberServerWorktree]); null otherwise. */
    fun serverProjectOf(path: String): String? = serverWorktrees[WorkspaceFolders.normalize(path)]

    /** Forgets [path] as a server's worktree, once it is gone. */
    fun forgetServerWorktree(path: String) {
        serverWorktrees.remove(WorkspaceFolders.normalize(path))
    }

    /** For tests: forgets every server worktree. */
    internal fun clearServerWorktrees() = serverWorktrees.clear()

    /**
     * The project whose chat worktree [path] is by the app's own layout alone: what [ChatWorktrees]
     * made on this device, the only ones it may ever touch.
     */
    fun layoutProjectOf(path: String): String? {
        val normalized = WorkspaceFolders.normalize(path)
        val marker = "/$FOLDER/"
        val index = normalized.lastIndexOf(marker)
        if (index < 0) return null
        val name = normalized.substring(index + marker.length)
        if (name.isEmpty() || '/' in name) return null
        return normalized.substring(0, index).ifEmpty { WorkspaceFolders.GUEST_ROOT }
    }

    /** The worktree's own name (its folder), or null when [path] is not a chat worktree. */
    fun nameOf(path: String): String? = projectOf(path)?.let { WorkspaceFolders.normalize(path).substringAfterLast('/') }

    /** [path], or the project it is a chat worktree of, so a project is listed once, not once per chat. */
    fun projectOrSelf(path: String): String = projectOf(path) ?: path

    /**
     * A folder and branch name from the first words of [hint] (the chat's first message), plus
     * [suffix] so two chats that start alike still get their own. Text with no ASCII letters or
     * digits, Japanese say, falls back to `chat`.
     */
    fun slug(
        hint: String,
        suffix: String,
    ): String {
        val words =
            hint
                .lowercase(Locale.ROOT)
                .split(nonSlugCharacters)
                .filter { it.isNotEmpty() }
                .take(SLUG_WORDS)
        val base = words.joinToString("-").take(SLUG_MAX_LENGTH).trimEnd('-').ifEmpty { "chat" }
        return "$base-$suffix"
    }

    fun randomSuffix(random: Random = Random.Default): String =
        buildString { repeat(SUFFIX_LENGTH) { append(SUFFIX_ALPHABET[random.nextInt(SUFFIX_ALPHABET.length)]) } }
}

/**
 * What a new chat's "own worktree" switch needs from wherever its worktree is made: on this device
 * with git ([ChatWorktrees]), or on a remote OpenCode server through its worktree API
 * ([ServerChatWorktrees]).
 */
interface ChatWorktreeMaker {
    /** True when the server picks the folder and branch, so the switch describes it that way. */
    val onServer: Boolean
        get() = false

    /** Whether a chat starting in [directory] can have its own worktree there. */
    suspend fun isRepository(directory: String): Boolean

    /** Makes the worktree of the project [directory] is in, named after [slug] where it can be. */
    suspend fun create(
        directory: String,
        slug: String,
    ): Result<ChatWorktree>
}

/**
 * Makes and removes chat worktrees with git, run through the on-device runtime's shell like
 * [WorkspaceShell]. Remote runtimes have no such shell; a chat on a remote OpenCode server gets
 * its worktree from the server instead ([ServerChatWorktrees]).
 *
 * [run] executes one shell command (`/bin/sh`) with a timeout; it is blocking and is always called
 * on IO.
 */
class ChatWorktrees(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val run: (command: String, timeoutSeconds: Long) -> LocalRuntimeCommandResult,
) : ChatWorktreeMaker {
    /**
     * Whether [directory] is in a git repository with at least one commit: a worktree branches from
     * a commit, so a repository with none cannot have one yet.
     */
    override suspend fun isRepository(directory: String): Boolean =
        withContext(ioDispatcher) {
            runCatching { run("git -C ${quote(directory)} rev-parse --verify -q HEAD", CHECK_TIMEOUT_SECONDS) }
                .getOrNull()
                ?.exitCode == 0
        }

    /**
     * Adds a worktree for the repository [directory] is in, at `<root>/.andcode/worktrees/<slug>`
     * on a new `andcode/<slug>` branch from the checkout's current commit. The root is the main
     * checkout's even when [directory] is itself a worktree, so worktrees never nest.
     *
     * The folder is added to `.git/info/exclude` first, so the main checkout's `git status` and the
     * agents' searches there skip it. Gitignored files the project lists in `.worktreeinclude`
     * (Claude Code's file, same meaning: `.env` and the like) are copied in, since a fresh checkout
     * has none and the project may not build without them.
     */
    override suspend fun create(
        directory: String,
        slug: String,
    ): Result<ChatWorktree> =
        withContext(ioDispatcher) {
            val branch = ChatWorktreePaths.BRANCH_PREFIX + slug
            val result =
                runCatching { run(createScript(directory, slug, branch), CREATE_TIMEOUT_SECONDS) }
                    .getOrElse { return@withContext Result.failure(it) }
            val path =
                result.output
                    .lineSequence()
                    .map(String::trim)
                    .firstOrNull { it.startsWith(PATH_MARKER) }
                    ?.removePrefix(PATH_MARKER)
            if (result.exitCode == 0 && !path.isNullOrBlank()) {
                copyIncludedFiles(path)
                Result.success(ChatWorktree(path = path, branch = branch))
            } else {
                Result.failure(WorkspaceShellException(result.output.trim().ifEmpty { "exit code ${result.exitCode}" }))
            }
        }

    /**
     * Best effort, with its own time limit: a missing `.env` is the project's to fix, not a reason
     * to refuse the chat the worktree git has already made.
     */
    private fun copyIncludedFiles(path: String) {
        val root = ChatWorktreePaths.layoutProjectOf(path) ?: return
        runCatching { run(includeScript(root, path), INCLUDE_TIMEOUT_SECONDS) }
    }

    /**
     * Removes the chat worktree at [path] when it has nothing uncommitted, the way Claude Code
     * cleans up a worktree session that made no changes. Attachments the app copied in for the
     * agent do not count as changes; they go with the folder. Its branch is deleted only when merged
     * (`git branch -d`), so commits nobody merged stay reachable. Anything that is not a chat
     * worktree of the app's ([ChatWorktreePaths.layoutProjectOf]) is never touched, and neither is one
     * whose repository turns out to be somewhere else.
     */
    suspend fun removeIfClean(path: String): ChatWorktreeRemoval {
        val project = ChatWorktreePaths.layoutProjectOf(path) ?: return ChatWorktreeRemoval.NOT_REMOVED
        return withContext(ioDispatcher) {
            val result =
                runCatching { run(removeScript(WorkspaceFolders.normalize(path), project), REMOVE_TIMEOUT_SECONDS) }
                    .getOrNull()
            val output = result?.output.orEmpty()
            when {
                result == null || result.exitCode != 0 -> ChatWorktreeRemoval.NOT_REMOVED
                KEPT_MARKER in output -> ChatWorktreeRemoval.KEPT_CHANGES
                REMOVED_MARKER in output -> ChatWorktreeRemoval.REMOVED
                else -> ChatWorktreeRemoval.NOT_REMOVED
            }
        }
    }

    /**
     * Removes [path], the worktree of the deleted chat [sessionId], as [removeIfClean] does, unless
     * another chat still works there: [chatsOfOwner] lists the chats of the runtime that owned the
     * deleted one, archived ones included, as that runtime has them now. Only that runtime is asked,
     * because only its forks can share the folder, and one that is not installed elsewhere then holds
     * nothing up. When the list cannot be had the worktree stays: removing one a chat still uses is
     * the worse mistake.
     */
    suspend fun removeUnlessShared(
        sessionId: String,
        path: String,
        chatsOfOwner: suspend () -> List<OpenCodeSession>,
    ): ChatWorktreeRemoval {
        if (ChatWorktreePaths.layoutProjectOf(path) == null) return ChatWorktreeRemoval.NOT_REMOVED
        val chats =
            runCatching { chatsOfOwner() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: return ChatWorktreeRemoval.IN_USE
        val folder = WorkspaceFolders.normalize(path)
        val shared = chats.any { it.id != sessionId && it.directory?.let(WorkspaceFolders::normalize) == folder }
        return if (shared) ChatWorktreeRemoval.IN_USE else removeIfClean(path)
    }

    internal companion object {
        const val CHECK_TIMEOUT_SECONDS = 15L

        /** A checkout of a large project is slow on a phone. */
        const val CREATE_TIMEOUT_SECONDS = 120L

        /** Copying `.worktreeinclude` files walks the untracked tree, which is slow too. */
        const val INCLUDE_TIMEOUT_SECONDS = 120L
        const val REMOVE_TIMEOUT_SECONDS = 60L
        const val PATH_MARKER = "ANDCODE_WORKTREE="
        const val KEPT_MARKER = "ANDCODE_WORKTREE_KEPT"
        const val REMOVED_MARKER = "ANDCODE_WORKTREE_REMOVED"
        private const val EXCLUDE_LINE = "/${ChatWorktreePaths.FOLDER}/"

        /** Other chats' worktrees hold their own copies of the included files; those are never copied. */
        private val INCLUDE_SKIP_PATTERN = "^" + ChatWorktreePaths.FOLDER.replace(".", "\\.") + "/"

        /** The main checkout's root: the first entry `git worktree list` gives, from any worktree. */
        private fun mainRoot(directory: String): String = "git -C $directory worktree list --porcelain | sed -n '1s/^worktree //p'"

        /**
         * POSIX sh, since the guest runs `/bin/sh` (dash), and only what BusyBox has too: the guest
         * is Alpine, with no GNU tools. `set -e` stops at the first failure.
         */
        fun createScript(
            directory: String,
            slug: String,
            branch: String,
        ): String =
            listOf(
                "set -e",
                "root=\$(${mainRoot(quote(directory))})",
                "test -n \"\$root\"",
                "path=\"\$root\"/${quote("${ChatWorktreePaths.FOLDER}/$slug")}",
                "exclude=\$(git -C \"\$root\" rev-parse --path-format=absolute --git-path info/exclude)",
                "mkdir -p \"\$(dirname \"\$exclude\")\"",
                "if ! grep -qxF ${quote(EXCLUDE_LINE)} \"\$exclude\" 2>/dev/null; then " +
                    "{ if [ -s \"\$exclude\" ] && [ -n \"\$(tail -c 1 \"\$exclude\")\" ]; then echo; fi; " +
                    "echo ${quote(EXCLUDE_LINE)}; } >> \"\$exclude\"; fi",
                "git -C \"\$root\" worktree add -q -b ${quote(branch)} \"\$path\" HEAD",
                "echo \"$PATH_MARKER\$path\"",
            ).joinToString("\n")

        /**
         * Copies into the worktree at [path] the files of [root] that `.worktreeinclude` lists and git
         * ignores. Paths go one per line, as BusyBox's grep and cp take no NUL-separated lists; a name
         * git has to quote (a newline or a quote in it) is simply not found and left out.
         */
        fun includeScript(
            root: String,
            path: String,
        ): String =
            listOf(
                "cd ${quote(root)} && test -f .worktreeinclude || exit 0",
                "git -c core.quotePath=false ls-files --others --ignored --exclude-from=.worktreeinclude " +
                    "| grep -v ${quote(INCLUDE_SKIP_PATTERN)} " +
                    "| git -c core.quotePath=false check-ignore --stdin " +
                    "| while IFS= read -r file; do " +
                    "mkdir -p ${quote(path)}/\"\$(dirname \"./\$file\")\" && cp -p \"./\$file\" ${quote(path)}/\"\$file\" || true; done",
            ).joinToString("\n")

        /**
         * Refuses unless git puts the worktree's main checkout exactly at [project], then keeps a
         * worktree with anything `git status` reports (untracked files included) apart from the
         * files AndCode itself drops there ([WorkspaceShell.isAndCodeArtifact]), and otherwise
         * removes it and tries the safe branch delete.
         */
        fun removeScript(
            path: String,
            project: String,
        ): String =
            listOf(
                "set -e",
                "path=${quote(path)}",
                "if [ ! -d \"\$path\" ]; then echo $REMOVED_MARKER; exit 0; fi",
                "root=\$(${mainRoot("\"\$path\"")})",
                "test \"\$root\" = ${quote(project)}",
                "branch=\$(git -C \"\$path\" branch --show-current)",
                "changes=\$(git -C \"\$path\" status --porcelain -uall -- ${WorkspaceShell.COMMIT_PATHSPEC})",
                "if [ -n \"\$changes\" ]; then echo $KEPT_MARKER; exit 0; fi",
                // Clean but for AndCode's own files, which git counts as untracked: --force takes them too.
                "git -C \"\$root\" worktree remove --force \"\$path\"",
                "if [ -n \"\$branch\" ]; then git -C \"\$root\" branch -d \"\$branch\" >/dev/null 2>&1 || true; fi",
                "echo $REMOVED_MARKER",
            ).joinToString("\n")
    }
}

/** The new chat's worktree could not be made; [message] is already worded for the user. */
class ChatWorktreeException(
    message: String,
) : Exception(message)
