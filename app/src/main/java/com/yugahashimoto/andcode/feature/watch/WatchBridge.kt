package com.yugahashimoto.andcode.feature.watch

import com.yugahashimoto.andcode.core.util.pollWhileActive
import com.yugahashimoto.andcode.feature.access.NativeAccessPolicy
import com.yugahashimoto.andcode.runtime.local.GuestFiles
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID

/** Which chat a new watch belongs to, and why none when it has none. */
data class SessionResolution(
    val session: WatchSession?,
    val note: String? = null,
)

/**
 * Finds the chat that asked for a watch. [claimedSessionId] is what the agent's tools say their
 * chat is, when they can tell: OpenCode and Codex put it in each call, Claude Code in the
 * environment of the process it starts. It is a claim, so the app only takes it for a chat that
 * is working right now. [fromRuntime] is the agent whose tools made the request, for an agent
 * whose tools cannot tell their chats apart (Antigravity): AndCode sets it in the tools' environment.
 */
fun interface WatchSessionResolver {
    fun resolve(
        claimedSessionId: String?,
        fromRuntime: String?,
    ): SessionResolution
}

/**
 * Request/response file bridge between the guest `and-code-watch` MCP server and the app's
 * [WatchStore], on the same pattern as the schedule bridge: the server writes
 * `pending/<id>.json` under `/workspace/.and-code/watch-bridge`, and the app answers in
 * `responses/<id>.json`. Every file in that tree goes through [GuestFiles], since the guest writes it.
 *
 * Operations: `create`, `get`, `list` and `cancel`, and `autopilotStart`, `autopilotReport` and
 * `autopilotStatus` for [AutopilotLoop]. Waiting is done by the server, which asks for
 * `get` every few seconds until the watch ends or its window closes, so no request here ever blocks.
 */
class WatchBridge(
    private val workspaceDir: File,
    private val store: WatchStore,
    private val engine: WatchEngine,
    private val sessions: WatchSessionResolver,
    private val githubConnected: () -> Boolean,
    private val processNames: () -> Set<String>,
    /** Called after a watch is added, so the owner can wake its loop or set an alarm. */
    private val onChanged: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** The background PR loop behind `autopilot_*`; null where it is not set up (tests of plain watches). */
    private val autopilot: AutopilotLoop? = null,
) {
    val bridgeDir: File = File(workspaceDir, BRIDGE_RELATIVE_PATH)

    /** Runs the poll loop until cancelled, while [active] says the guest could be talking to it. */
    suspend fun run(active: Flow<Boolean>) {
        active.pollWhileActive(POLL_INTERVAL_MILLIS) { runCatching { pollOnce() } }
    }

    fun pollOnce() {
        if (!bridgeDir.isDirectory) return
        val now = clock()
        for (entry in GuestFiles.listFiles(workspaceDir, PENDING).filter { File(it.name).extension == "json" }.sortedBy { it.name }) {
            handlePending(entry.name, now)
        }
        pruneStale(PENDING, now)
        pruneStale(RESPONSES, now)
    }

    private fun handlePending(
        fileName: String,
        now: Long,
    ) {
        val requestId = File(fileName).nameWithoutExtension
        val pending = "$PENDING/$fileName"
        val request = runCatching { GuestFiles.readText(workspaceDir, pending, MAX_REQUEST_BYTES)?.let(::JSONObject) }.getOrNull()
        if (request == null) {
            GuestFiles.delete(workspaceDir, pending)
            writeResponse(requestId, errorResponse("Malformed request"), now)
            return
        }
        // The guest stops waiting for a reply after RESPONSE_TIMEOUT_S; a create it gave up on must
        // not add a watch the agent was told did not happen.
        val createdAtMs = request.optLong("createdAtMs", 0L)
        if (createdAtMs > 0L && now - createdAtMs > REQUEST_EXPIRES_AFTER_MILLIS) {
            GuestFiles.delete(workspaceDir, pending)
            writeResponse(requestId, errorResponse("Request expired before the AndCode app could handle it"), now)
            return
        }
        val response =
            try {
                execute(request)
            } catch (error: IllegalArgumentException) {
                errorResponse(error.message ?: "invalid request")
            } catch (error: Exception) {
                errorResponse(error.message ?: error::class.java.simpleName)
            }
        GuestFiles.delete(workspaceDir, pending)
        writeResponse(requestId, response, now)
    }

    /** Runs one request; public so tests and the in-process caller need no files. */
    fun execute(request: JSONObject): JSONObject {
        val args = request.optJSONObject("args") ?: JSONObject()
        return when (val op = request.optString("op")) {
            "create" -> create(args)
            "get" -> {
                val watch = requireNotNull(store.get(requiredString(args, "watchId"))) { "no watch with that id" }
                ok(JSONObject().put("watch", watch.toAgentJson()))
            }
            "list" -> {
                val includeFinished = args.optBoolean("includeFinished", true)
                val watches = store.all().filter { includeFinished || !it.status.isFinal }.sortedByDescending { it.createdAtMillis }
                ok(JSONObject().put("watches", JSONArray(watches.map(AgentWatch::toAgentJson))))
            }
            "cancel" -> cancel(requiredString(args, "watchId"))
            "autopilotStart" -> autopilotStart(args)
            "autopilotReport" ->
                ok(
                    AutopilotLoop.reply(
                        autopilot().report(
                            requiredString(args, "runId"),
                            requiredString(args, "status"),
                            optionalString(args, "note"),
                        ),
                    ),
                ).also { onChanged() }
            "autopilotStatus" -> ok(JSONObject().put("runs", autopilot().list()))
            else -> error("unknown operation: $op")
        }
    }

    private fun create(args: JSONObject): JSONObject {
        val kind = requireNotNull(WatchKind.of(requiredString(args, "kind"))) { KIND_HELP }
        val condition = optionalString(args, "until") ?: kind.conditions.first()
        require(condition in kind.conditions) { "${kind.id} can wait until: ${kind.conditions.joinToString(", ")}" }
        val target = target(kind, condition, args)
        val now = clock()
        val active = store.all().count { it.status == WatchStatus.ACTIVE }
        require(active < MAX_ACTIVE) { "$active watches are already active; cancel one with watch_cancel first" }
        val notes = mutableListOf<String>()
        val unauthenticated = kind.network && kind.id.startsWith("github") && !githubConnected()
        if (unauthenticated) {
            notes += "GitHub is not connected in AndCode's settings, so only public repositories work and checks are spaced out"
        }
        val interval = interval(kind, unauthenticated, optionalLong(args, "intervalSeconds"))
        val timeout = (optionalLong(args, "timeoutMinutes")?.times(60_000) ?: DEFAULT_TIMEOUT_MILLIS).coerceIn(60_000L, MAX_TIMEOUT_MILLIS)
        val wake = args.optBoolean("wake", false)
        val resolution =
            if (wake) {
                sessions.resolve(optionalString(args, "claimedSessionId"), optionalString(args, "fromRuntime"))
            } else {
                SessionResolution(null)
            }
        if (wake && resolution.session == null) {
            notes += resolution.note ?: "AndCode could not tell which chat set up this watch, so it will not send the chat a message"
        }
        val watch =
            AgentWatch(
                id = "w_" + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH),
                kind = kind,
                condition = condition,
                target = target,
                label = label(kind, condition, target, optionalString(args, "label")),
                createdAtMillis = now,
                expiresAtMillis = now + timeout,
                intervalMillis = interval,
                // A watch that wakes the chat is also shown to the user: they should see what their agent reacts to.
                notify = wake || args.optBoolean("notify", true),
                wake = wake,
                session = resolution.session,
            )
        store.update { it + watch }
        // A local check costs nothing, and the first one sets the baseline a "changes" watch compares with.
        val current = if (!kind.network) engine.checkNow(watch.id) ?: watch else watch
        onChanged()
        val data = JSONObject().put("watch", current.toAgentJson())
        if (notes.isNotEmpty()) data.put("notes", JSONArray(notes))
        return ok(data)
    }

    private fun autopilot(): AutopilotLoop = requireNotNull(autopilot) { "the autopilot is not available in this AndCode build" }

    private fun autopilotStart(args: JSONObject): JSONObject {
        val loop = autopilot()
        val repo = repo(args)
        val number = positiveNumber(args, "number").toInt()
        val resolution = sessions.resolve(optionalString(args, "claimedSessionId"), optionalString(args, "fromRuntime"))
        // The loop works by sending fix requests to the chat, so it cannot start without one.
        val session =
            requireNotNull(resolution.session) {
                "The autopilot sends fix requests to this chat, so it has to know which chat this is. " +
                    (resolution.note ?: "AndCode could not tell")
            }
        val run =
            loop.start(
                repo = repo,
                number = number,
                session = session,
                maxFixes = optionalLong(args, "maxFixes")?.toInt() ?: AutopilotLoop.DEFAULT_MAX_FIXES,
                hours = optionalLong(args, "timeoutHours")?.toInt() ?: AutopilotLoop.DEFAULT_HOURS,
                // As for a watch made by watch_create: without a token GitHub allows 60 requests an
                // hour, and one every 30 s would spend that in half an hour and then be held back.
                pollIntervalMillis = interval(WatchKind.GITHUB_PR, !githubConnected(), null),
            )
        onChanged()
        val data = AutopilotLoop.reply(run)
        if (!githubConnected()) {
            data.put("notes", JSONArray(listOf(UNAUTHENTICATED_NOTE)))
        }
        return ok(data)
    }

    private fun interval(
        kind: WatchKind,
        unauthenticated: Boolean,
        givenSeconds: Long?,
    ): Long {
        val minInterval =
            when {
                !kind.network -> MIN_LOCAL_INTERVAL_MILLIS
                unauthenticated -> MIN_UNAUTHENTICATED_INTERVAL_MILLIS
                else -> MIN_NETWORK_INTERVAL_MILLIS
            }
        val defaultInterval = if (kind.network) DEFAULT_NETWORK_INTERVAL_MILLIS else DEFAULT_LOCAL_INTERVAL_MILLIS
        return (givenSeconds?.times(1000) ?: defaultInterval).coerceIn(minInterval, MAX_INTERVAL_MILLIS)
    }

    private fun cancel(id: String): JSONObject {
        var found: AgentWatch? = null
        store.update { list ->
            list.map { watch ->
                if (watch.id != id) return@map watch
                found =
                    if (watch.status == WatchStatus.ACTIVE) {
                        watch.copy(
                            status = WatchStatus.CANCELLED,
                            lastCheckedAtMillis = clock(),
                        )
                    } else {
                        watch
                    }
                found!!
            }
        }
        val watch = requireNotNull(found) { "no watch with that id" }
        onChanged()
        return ok(JSONObject().put("watch", watch.toAgentJson()))
    }

    /** The kind's own parameters, checked; only these are kept. */
    private fun target(
        kind: WatchKind,
        condition: String,
        args: JSONObject,
    ): Map<String, String> {
        val target = linkedMapOf<String, String>()
        when (kind) {
            WatchKind.GITHUB_PR -> {
                target["repo"] = repo(args)
                target["number"] = positiveNumber(args, "number")
            }
            WatchKind.GITHUB_RUN -> target += runTarget(args)
            WatchKind.GITHUB_NOTIFICATIONS -> {
                require(githubConnected()) { "GitHub notifications need GitHub connected in AndCode's settings" }
                if (hasValue(args, "repo")) target["repo"] = repo(args)
            }
            WatchKind.URL -> {
                target["url"] = url(requiredString(args, "url"))
                if (condition == "status") {
                    val expect = optionalLong(args, "expect") ?: DEFAULT_EXPECTED_STATUS
                    require(expect in STATUS_RANGE) { "expect must be an HTTP status code" }
                    target["expect"] = expect.toString()
                }
            }
            WatchKind.FILE -> {
                val path = requiredString(args, "path")
                val clean =
                    requireNotNull(NativeAccessPolicy.normalize(path)) {
                        "path must be an absolute file path without '..', like /workspace/app/out.log"
                    }
                require(clean != NativeAccessPolicy.WORKSPACE) { "path must be a file, like /workspace/app/out.log" }
                // The app reads the file itself, and it reaches only the workspace and shared storage.
                require(clean.startsWith(NativeAccessPolicy.WORKSPACE + "/") || NativeAccessPolicy.isDeviceStorage(clean)) {
                    "path must be under /workspace or device storage (/sdcard, /storage), which AndCode can read"
                }
                target["path"] = clean
            }
            WatchKind.PROCESS -> {
                val name = requiredString(args, "name")
                require(name in processNames()) { "no andcode-run process is named $name; andcode-run list shows them" }
                target["name"] = name
            }
        }
        if (condition == "contains") {
            val text = requiredString(args, "text")
            require(text.length <= MAX_TEXT) { "text can be at most $MAX_TEXT characters" }
            target["text"] = text
        }
        return target
    }

    private fun runTarget(args: JSONObject): Map<String, String> {
        val target = linkedMapOf<String, String>()
        target["repo"] = repo(args)
        val given = listOf("run_id", "branch", "sha").filter { hasValue(args, it) }
        require(given.size == 1) { "github_run needs exactly one of run_id, branch or sha" }
        when (given.single()) {
            "run_id" -> target["run_id"] = positiveNumber(args, "run_id")
            "branch" -> target["branch"] = matching(args, "branch", BRANCH, "a branch name")
            else -> target["sha"] = matching(args, "sha", SHA, "a full 40-digit commit SHA")
        }
        optionalString(args, "workflow")?.let { target["workflow"] = it.take(MAX_TEXT) }
        return target
    }

    private fun label(
        kind: WatchKind,
        condition: String,
        target: Map<String, String>,
        given: String?,
    ): String {
        given?.trim()?.takeIf(String::isNotEmpty)?.let { return it.replace(Regex("\\s+"), " ").take(MAX_LABEL) }
        val what =
            when (kind) {
                WatchKind.GITHUB_PR -> "PR #${target["number"]} in ${target["repo"]}"
                WatchKind.GITHUB_RUN ->
                    "workflow runs in ${target["repo"]}" +
                        (target["run_id"]?.let { " (run $it)" } ?: target["branch"]?.let { " on $it" } ?: " on ${target["sha"]?.take(7)}")
                WatchKind.GITHUB_NOTIFICATIONS -> "GitHub notifications" + (target["repo"]?.let { " for $it" }.orEmpty())
                WatchKind.URL -> target["url"].orEmpty()
                WatchKind.FILE -> target["path"].orEmpty()
                WatchKind.PROCESS -> "andcode-run ${target["name"]}"
            }
        return "$what: $condition".take(MAX_LABEL)
    }

    private fun repo(args: JSONObject): String {
        val repo = matching(args, "repo", REPO, "owner/name, like octocat/hello-world")
        require(!repo.substringAfter('/').all { it == '.' }) { "repo must be owner/name, like octocat/hello-world" }
        return repo
    }

    private fun url(value: String): String {
        val uri = runCatching { URI(value.trim()) }.getOrNull()
        require(uri != null && uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty()) {
            "url must be an http or https address"
        }
        require(uri.rawUserInfo == null) { "url must not carry a user name or password" }
        require(value.length <= MAX_URL) { "url is too long" }
        return value.trim()
    }

    private fun matching(
        args: JSONObject,
        key: String,
        pattern: Regex,
        what: String,
    ): String {
        val value = requiredString(args, key)
        require(pattern.matches(value)) { "$key must be $what" }
        return value
    }

    private fun positiveNumber(
        args: JSONObject,
        key: String,
    ): String {
        val value = requireNotNull(optionalLong(args, key)) { "$key is required" }
        require(value > 0) { "$key must be a positive number" }
        return value.toString()
    }

    private fun writeResponse(
        requestId: String,
        payload: JSONObject,
        now: Long,
    ) {
        GuestFiles.write(workspaceDir, "$RESPONSES/$requestId.json", payload.put("at", now).toString())
    }

    private fun pruneStale(
        relativeDirectory: String,
        now: Long,
    ) {
        GuestFiles
            .listFiles(workspaceDir, relativeDirectory)
            .filter { it.name.endsWith(".json") || it.name.endsWith(".tmp") }
            .filter { now - it.lastModifiedMillis > STALE_AFTER_MILLIS }
            .forEach { GuestFiles.delete(workspaceDir, "$relativeDirectory/${it.name}") }
    }

    private fun ok(data: JSONObject): JSONObject = JSONObject().put("ok", true).put("data", data)

    private fun errorResponse(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    private fun requiredString(
        args: JSONObject,
        key: String,
    ): String = requireNotNull(optionalString(args, key)) { "$key is required" }

    private fun optionalString(
        args: JSONObject,
        key: String,
    ): String? = if (hasValue(args, key)) args.get(key).toString().trim().takeIf(String::isNotEmpty) else null

    private fun optionalLong(
        args: JSONObject,
        key: String,
    ): Long? {
        if (!hasValue(args, key)) return null
        return when (val value = args.get(key)) {
            is Number -> value.toLong()
            else -> requireNotNull(value.toString().trim().toLongOrNull()) { "$key must be a number" }
        }
    }

    private fun hasValue(
        args: JSONObject,
        key: String,
    ): Boolean = args.has(key) && !args.isNull(key)

    companion object {
        const val BRIDGE_RELATIVE_PATH = ".and-code/watch-bridge"
        private const val UNAUTHENTICATED_NOTE =
            "GitHub is not connected in AndCode's settings, so only public repositories can be checked, and less often"
        private const val PENDING = "$BRIDGE_RELATIVE_PATH/pending"
        private const val RESPONSES = "$BRIDGE_RELATIVE_PATH/responses"
        private const val MAX_REQUEST_BYTES = 256L * 1024

        const val POLL_INTERVAL_MILLIS = 800L
        const val STALE_AFTER_MILLIS = 15 * 60_000L

        /** Just past the guest's 30 s reply timeout (`RESPONSE_TIMEOUT_S` in andcode-watch-mcp.py); keep the two in step. */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 35_000L

        const val MAX_ACTIVE = 20
        const val DEFAULT_NETWORK_INTERVAL_MILLIS = 30_000L
        const val DEFAULT_LOCAL_INTERVAL_MILLIS = 10_000L
        const val MIN_NETWORK_INTERVAL_MILLIS = 15_000L
        const val MIN_LOCAL_INTERVAL_MILLIS = 5_000L

        /** Without a token GitHub allows 60 requests an hour, shared by everything on the phone. */
        const val MIN_UNAUTHENTICATED_INTERVAL_MILLIS = 120_000L
        const val MAX_INTERVAL_MILLIS = 15 * 60_000L
        const val DEFAULT_TIMEOUT_MILLIS = 60 * 60_000L
        const val MAX_TIMEOUT_MILLIS = 24 * 60 * 60_000L

        private const val DEFAULT_EXPECTED_STATUS = 200L
        private val STATUS_RANGE = 100L..599L
        private const val ID_LENGTH = 12
        private const val MAX_TEXT = 500
        private const val MAX_LABEL = 120
        private const val MAX_URL = 2048
        private val REPO = Regex("[A-Za-z0-9-]{1,39}/[A-Za-z0-9._-]{1,100}")
        private val BRANCH = Regex("[A-Za-z0-9._/-]{1,250}")
        private val SHA = Regex("[0-9a-fA-F]{40}")
        private val KIND_HELP = "kind must be one of: " + WatchKind.entries.joinToString(", ") { it.id }
    }
}
