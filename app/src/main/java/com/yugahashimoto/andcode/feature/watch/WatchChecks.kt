package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.feature.access.AccessCheck
import com.yugahashimoto.andcode.feature.access.NativeAccessGate
import com.yugahashimoto.andcode.feature.access.NativeTool
import com.yugahashimoto.andcode.runtime.local.GuestFiles
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** What one check of a watch found. [memo] replaces the watch's memo either way. */
sealed interface CheckResult {
    val memo: Map<String, String>

    /** The condition is met. */
    data class Fired(
        val summary: String,
        val outcome: String,
        val url: String? = null,
        override val memo: Map<String, String> = emptyMap(),
    ) : CheckResult

    /** Not yet. [note] says where things stand, for `watch_wait` and `watch_list`. */
    data class Waiting(
        val note: String,
        override val memo: Map<String, String> = emptyMap(),
        /** The source asked not to be asked again before this many milliseconds (GitHub's X-Poll-Interval). */
        val retryAfterMillis: Long? = null,
    ) : CheckResult

    /** The check did not work. [permanent] ends the watch; otherwise it is tried again later. */
    data class Failed(
        val message: String,
        val permanent: Boolean,
        override val memo: Map<String, String> = emptyMap(),
        val retryAfterMillis: Long? = null,
    ) : CheckResult
}

/** How a watch reaches a file outside `/workspace`. */
class OutsideFiles(
    /** Whether the file may be watched: the user's rules, or an approval card. */
    val access: NativeAccessGate = NativeAccessGate.WORKSPACE_ONLY,
    /** The file on this phone behind a guest path, or null when none can be reached. */
    val hostFile: (String) -> File? = { null },
)

/** An `andcode-run` process as a watch sees it. */
data class WatchedProcess(
    val name: String,
    val active: Boolean,
    val status: String,
    val exitCode: Int?,
)

/**
 * Runs one check of a watch. Every check is a single, bounded look - one to three HTTP requests, a
 * file read, a look at the process list - so the engine decides how often, never this.
 */
class WatchChecker(
    private val http: WatchHttp,
    githubToken: () -> String?,
    private val workspaceDir: File,
    private val processes: () -> List<WatchedProcess>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Files outside `/workspace`: whether one may be watched, and where it is on this phone. */
    private val outside: OutsideFiles = OutsideFiles(),
) {
    private val access: NativeAccessGate get() = outside.access
    private val hostFile: (String) -> File? get() = outside.hostFile

    private val github = GitHubWatchChecks(http, githubToken, clock)

    fun check(watch: AgentWatch): CheckResult =
        try {
            when (watch.kind) {
                WatchKind.GITHUB_PR -> github.pullRequest(watch)
                WatchKind.GITHUB_RUN -> github.workflowRun(watch)
                WatchKind.GITHUB_NOTIFICATIONS -> github.notifications(watch)
                WatchKind.URL -> url(watch)
                WatchKind.FILE -> file(watch)
                WatchKind.PROCESS -> process(watch)
            }
        } catch (failure: IOException) {
            CheckResult.Failed(failure.message ?: failure::class.java.simpleName, permanent = false, memo = watch.memo)
        }

    private fun url(watch: AgentWatch): CheckResult {
        val url = watch.target.getValue("url")
        val memo = watch.memo.toMutableMap()
        val headers = mutableMapOf("User-Agent" to USER_AGENT)
        if (watch.condition == "changes") {
            memo["etag"]?.let { headers["If-None-Match"] = it }
            memo["lastModified"]?.let { headers["If-Modified-Since"] = it }
        }
        val reply =
            try {
                http.get(url, headers)
            } catch (failure: IOException) {
                // A dev server that is not up yet refuses the connection: that is "not yet" for a
                // status watch, which is what one usually waits for, not a failure.
                if (watch.condition == "status") {
                    return CheckResult.Waiting("no answer yet (${failure.message ?: "connection failed"})", memo)
                }
                throw failure
            }
        return when (watch.condition) {
            "status" -> {
                val expected = watch.target["expect"]?.toIntOrNull() ?: DEFAULT_EXPECTED_STATUS
                if (reply.code == expected) {
                    CheckResult.Fired("$url answered HTTP ${reply.code}", outcome = "status_${reply.code}", url = url, memo = memo)
                } else {
                    CheckResult.Waiting("HTTP ${reply.code}, waiting for $expected", memo)
                }
            }
            "contains" -> {
                val text = watch.target.getValue("text")
                if (reply.code in 200..299 && reply.body.contains(text)) {
                    CheckResult.Fired("$url now contains the text it was watched for", outcome = "contains", url = url, memo = memo)
                } else {
                    CheckResult.Waiting("HTTP ${reply.code}, text not there yet", memo)
                }
            }
            else -> changes(url, reply, memo)
        }
    }

    private fun changes(
        url: String,
        reply: HttpReply,
        memo: MutableMap<String, String>,
    ): CheckResult {
        if (reply.code == HTTP_NOT_MODIFIED) return CheckResult.Waiting("unchanged", memo)
        if (reply.code !in 200..299) return CheckResult.Waiting("HTTP ${reply.code}", memo)
        reply.headers["etag"]?.let { memo["etag"] = it }
        reply.headers["last-modified"]?.let { memo["lastModified"] = it }
        val hash = sha256(reply.body)
        val baseline = memo["hash"]
        memo["hash"] = hash
        return when {
            baseline == null -> CheckResult.Waiting("watching for a change", memo)
            baseline != hash -> CheckResult.Fired("$url changed", outcome = "changed", url = url, memo = memo)
            else -> CheckResult.Waiting("unchanged", memo)
        }
    }

    private fun file(watch: AgentWatch): CheckResult {
        val path = watch.target.getValue("path")
        val memo = watch.memo.toMutableMap()
        accessFailure(watch, path, memo)?.let { return it }
        val content =
            try {
                read(path)
            } catch (refused: IOException) {
                return CheckResult.Failed("cannot read $path: ${refused.message}", permanent = false, memo = memo)
            }
        return when (watch.condition) {
            "exists" ->
                if (content != null) {
                    CheckResult.Fired(
                        "$path exists",
                        "exists",
                        memo = memo,
                    )
                } else {
                    CheckResult.Waiting("not there yet", memo)
                }
            "gone" ->
                if (content == null) CheckResult.Fired("$path is gone", "gone", memo = memo) else CheckResult.Waiting("still there", memo)
            "contains" -> {
                val text = watch.target.getValue("text")
                if (content?.contains(text) == true) {
                    CheckResult.Fired("$path now contains the text it was watched for", "contains", memo = memo)
                } else {
                    CheckResult.Waiting(if (content == null) "not there yet" else "text not there yet", memo)
                }
            }
            else -> {
                val hash = content?.let(::sha256) ?: MISSING
                val baseline = memo["hash"]
                memo["hash"] = hash
                when {
                    baseline == null -> CheckResult.Waiting("watching for a change", memo)
                    baseline != hash ->
                        CheckResult.Fired(
                            if (content == null) "$path was deleted" else "$path changed",
                            "changed",
                            memo = memo,
                        )
                    else -> CheckResult.Waiting("unchanged", memo)
                }
            }
        }
    }

    /**
     * Null when [path] may be read now. A watch keeps the access it was first given (Allow once or
     * an Allow rule) for its whole life ([ACCESS_MEMO] in its memo), so removing that rule later does not
     * stop it; a Deny rule saved later still does.
     */
    private fun accessFailure(
        watch: AgentWatch,
        path: String,
        memo: MutableMap<String, String>,
    ): CheckResult? {
        val allowedBefore = memo[ACCESS_MEMO] == ACCESS_ALLOWED
        return when (val allowed = access.check(NativeTool.WATCH_FILE, path, watch.session?.sessionId, ask = !allowedBefore)) {
            AccessCheck.Allowed -> {
                if (workspaceRelative(path) == null) memo[ACCESS_MEMO] = ACCESS_ALLOWED
                null
            }
            is AccessCheck.Denied -> CheckResult.Failed(allowed.message, permanent = true, memo = memo)
            is AccessCheck.Pending -> if (allowedBefore) null else CheckResult.Waiting("waiting for the user to allow $path", memo)
        }
    }

    /** The text of the file at guest [path], or null when there is none. */
    private fun read(path: String): String? {
        workspaceRelative(path)?.let { return GuestFiles.readText(workspaceDir, it, MAX_FILE_BYTES) }
        val file = hostFile(path) ?: throw IOException("AndCode cannot reach $path from the app")
        val folder = file.parentFile ?: throw IOException("AndCode cannot reach $path from the app")
        return GuestFiles.readText(folder, file.name, MAX_FILE_BYTES)
    }

    private fun process(watch: AgentWatch): CheckResult {
        val name = watch.target.getValue("name")
        val process =
            processes().firstOrNull { it.name == name }
                ?: return CheckResult.Failed("no andcode-run process is named $name", permanent = true)
        if (process.active) return CheckResult.Waiting("still running", watch.memo)
        val exit = process.exitCode?.let { " with exit code $it" }.orEmpty()
        val outcome = if (process.exitCode == 0) "success" else process.status.lowercase()
        return CheckResult.Fired("andcode-run process $name ended (${process.status.lowercase()})$exit", outcome, memo = watch.memo)
    }

    companion object {
        const val USER_AGENT = "AndCode"
        const val HTTP_NOT_MODIFIED = 304
        private const val DEFAULT_EXPECTED_STATUS = 200
        private const val MAX_FILE_BYTES = 4L * 1024 * 1024
        private const val MISSING = "missing"
        private const val ACCESS_MEMO = "access"
        private const val ACCESS_ALLOWED = "allowed"
        private val INVALID_PARTS = setOf("", ".", "..")

        /** `/workspace/a/b` as `a/b`, or null for anything outside the workspace or with `..` in it. */
        fun workspaceRelative(path: String): String? {
            val trimmed = path.trim()
            if (!trimmed.startsWith("/workspace/")) return null
            val relative = trimmed.removePrefix("/workspace/").trim('/')
            val badPart = relative.split('/').any { it in INVALID_PARTS }
            return relative.takeUnless { it.isEmpty() || badPart }
        }

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
