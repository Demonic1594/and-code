package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.util.pollWhileActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Request/response file bridge between the guest `andcode-run` command (and the `and-code-run` MCP
 * server's `run_*` tools) and [ProcessSupervisor], the same mechanism as the schedule bridge: the
 * guest writes `pending/<id>.json` under `/root/.local/share/and-code/run-bridge` ([AgentBridgeRoot]),
 * the app handles it and writes `responses/<id>.json`. One bridge serves one rootfs ([rootfsDir]). A
 * request with `"client": "mcp"` gets replies that name the tools instead of the command.
 *
 * Replies are written for an agent to read. A refusal says what to do next (a port taken names the
 * process holding it, the limit names how to stop one), because the reply is where an agent that
 * skimmed its instructions learns how this works.
 */
class RunBridge(
    private val rootfsDir: File,
    private val supervisor: ProcessSupervisor,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val bridgeDir: File = File(rootfsDir, BRIDGE_RELATIVE_PATH)

    /** Polls while [active] says the guest could be asking; see the schedule bridge for why it is required. */
    suspend fun run(active: Flow<Boolean>) {
        active.pollWhileActive(pollIntervalMillis) { runCatching { pollOnce() } }
    }

    /**
     * Handles every pending request and prunes old files. The guest writes this tree, so every file
     * in it goes through [GuestFiles], relative to the rootfs, and a request is read only up to
     * [MAX_REQUEST_BYTES]; see the schedule bridge, which works the same way.
     */
    suspend fun pollOnce() {
        if (!bridgeDir.isDirectory) return
        val now = clock()
        GuestFiles.listFiles(rootfsDir, PENDING).filter { File(it.name).extension == "json" }.sortedBy { it.name }.forEach { entry ->
            val requestId = File(entry.name).nameWithoutExtension
            val pending = "$PENDING/${entry.name}"
            val request = runCatching { GuestFiles.readText(rootfsDir, pending, MAX_REQUEST_BYTES)?.let(::JSONObject) }.getOrNull()
            val createdAt = request?.optLong("createdAtMs", 0L) ?: 0L
            val response =
                when {
                    request == null -> error("malformed request")
                    createdAt > 0L && now - createdAt > REQUEST_EXPIRES_AFTER_MILLIS ->
                        error(
                            "request expired before the app could handle it",
                        )
                    else ->
                        try {
                            handle(request.optString("op"), request.optJSONObject("args") ?: JSONObject())
                        } catch (failure: IllegalArgumentException) {
                            error(failure.message.orEmpty())
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            // Anything else still answers this request, so it is not retried on
                            // every poll and does not hold up the ones after it.
                            error("The app could not handle the request (${failure.javaClass.simpleName}). Tell the user.")
                        }
                }
            // The request goes before the reply, so a crash in between never runs a start twice.
            GuestFiles.delete(rootfsDir, pending)
            write(requestId, response)
        }
        prune(PENDING, now)
        prune(RESPONSES, now)
    }

    internal suspend fun handle(
        op: String,
        args: JSONObject,
    ): JSONObject {
        val words = Words(mcp = args.optString("client") == "mcp")
        return when (op) {
            "start" -> start(args, words)
            "list" -> ok(JSONObject().put("processes", JSONArray().apply { supervisor.processes.value.forEach { put(json(it)) } }))
            "stop" -> {
                val name = required(args, "name")
                when {
                    supervisor.stop(name) -> ok(JSONObject().put("stopped", name))
                    else -> error(words.notRunning(name, supervisor.processes.value.firstOrNull { it.spec.name == name && !it.isActive }))
                }
            }
            "restart" -> {
                val name = required(args, "name")
                if (supervisor.processes.value.none { it.spec.name == name }) {
                    error(
                        words.notRunning(name),
                    )
                } else {
                    startReply(supervisor.restart(name), words)
                }
            }
            "logs" -> logs(args, words)
            else -> error("unknown operation: $op")
        }
    }

    /**
     * Without `cursor` or `maxBytes`, the old reply: the last `characters` of the output. With
     * either, a [LogChunk]: no cursor reads the end, a cursor reads what came after it. Both replies
     * carry a `cursor` to read on from, and the process's status, so a crash shows with its output.
     */
    private fun logs(
        args: JSONObject,
        words: Words,
    ): JSONObject {
        val name = required(args, "name")
        val noLog = {
            error(
                "No log for \"$name\": it has not been started, or its log is being replaced; try again. " +
                    "${words.listHint()} to see the processes.",
            )
        }
        val process = supervisor.processes.value.firstOrNull { it.spec.name == name }
        val data = JSONObject().put("name", name)
        process?.let { data.put("status", it.status.name.lowercase()).apply { it.exitCode?.let { code -> put("exitCode", code) } } }
        if (!args.has("cursor") && !args.has("maxBytes")) {
            val characters = args.optInt("characters", DEFAULT_LOG_CHARACTERS).coerceIn(1, MAX_LOG_CHARACTERS)
            val log = supervisor.logTail(name, characters) ?: return noLog()
            supervisor.readLog(name, null, 1)?.let { data.put("cursor", it.cursor) }
            return ok(data.put("log", log))
        }
        val cursor = args.optString("cursor").trim().takeIf { it.isNotEmpty() && !args.isNull("cursor") }
        val maxBytes = args.optInt("maxBytes", DEFAULT_LOG_CHARACTERS).coerceIn(1, ProcessSupervisor.MAX_LOG_READ_BYTES)
        val chunk = supervisor.readLog(name, cursor, maxBytes) ?: return noLog()
        data.put("log", chunk.text).put("cursor", chunk.cursor).put("more", chunk.more)
        if (chunk.reset) data.put("reset", true)
        if (chunk.skippedBytes > 0) data.put("skippedBytes", chunk.skippedBytes)
        return ok(data)
    }

    private fun start(
        args: JSONObject,
        words: Words,
    ): JSONObject {
        val spec =
            SupervisedProcessSpec(
                name = required(args, "name"),
                command = required(args, "command"),
                directory = args.optString("directory").ifBlank { "/workspace" },
                port = args.optInt("port", 0).takeIf { it in 1..MAX_PORT },
                restart =
                    RestartPolicy.entries.firstOrNull {
                        it.name.equals(
                            args.optString("restart"),
                            ignoreCase = true,
                        )
                    } ?: RestartPolicy.ON_CRASH,
                maxRunMinutes =
                    when {
                        !args.has("maxMinutes") -> SupervisedProcessSpec.DEFAULT_MAX_RUN_MINUTES
                        args.optInt("maxMinutes") <= 0 -> null
                        else -> args.optInt("maxMinutes")
                    },
            )
        return startReply(supervisor.start(spec), words)
    }

    private fun startReply(
        result: StartResult,
        words: Words,
    ): JSONObject =
        when (result) {
            is StartResult.Started ->
                ok(
                    json(result.process).apply {
                        // Reading from here returns everything this start prints, from its first line.
                        supervisor.logStartCursor(result.process.spec.name)?.let { put("logCursor", it) }
                    },
                )
            is StartResult.AlreadyRunning ->
                error(
                    "\"${result.process.spec.name}\" is already running. Use ${words.restart(result.process.spec.name)} " +
                        "to restart it, or start it under another name.",
                )
            is StartResult.LimitReached ->
                error(
                    "${result.limit} processes are already running, the most the app allows. Stop one first " +
                        "(${words.list()}, then ${words.stop("NAME")}), or ask the user which to stop.",
                )
            is StartResult.PortTaken ->
                error(
                    "Port ${result.port} is already used by \"${result.by}\". Stop it (${words.stop(result.by)}) " +
                        "or pick another port.",
                )
            StartResult.InvalidName ->
                error(
                    "A name is 1-40 letters, digits, dots, dashes or underscores, starting with a letter or digit.",
                )
            is StartResult.Failed -> error("Could not start: ${result.reason}. Tell the user; do not fall back to nohup or &.")
        }

    private fun json(process: SupervisedProcess): JSONObject =
        JSONObject()
            .put("name", process.spec.name)
            .put("status", process.status.name.lowercase())
            .put("command", process.spec.command)
            .put("directory", process.spec.directory)
            .put("restart", process.spec.restart.name.lowercase())
            .put("restarts", process.restarts)
            .put("uptimeSeconds", if (process.isActive) (clock() - process.startedAtMillis) / MILLIS_PER_SECOND else 0)
            .apply {
                process.port?.let {
                    put("port", it).put("url", "http://localhost:$it")
                    // Given at start, or read from the output (the first local URL the process printed).
                    put("portSource", if (process.spec.port != null) "given" else "detected")
                }
                process.exitCode?.let { put("exitCode", it) }
                process.spec.maxRunMinutes?.let { put("maxMinutes", it) }
            }

    /** How a reply names the next step: as an `andcode-run` command, or as a `run_*` tool call. */
    private class Words(private val mcp: Boolean) {
        fun list() = if (mcp) "`run_list`" else "`andcode-run list`"

        fun listHint() = if (mcp) "Call `run_list`" else "Run `andcode-run list`"

        fun stop(name: String) = if (mcp) "`run_stop` with name \"$name\"" else "`andcode-run stop $name`"

        fun restart(name: String) = if (mcp) "`run_restart` with name \"$name\"" else "`andcode-run restart $name`"

        /** Why [name] cannot be stopped: nothing has that name, or [ended] already ended (still listed, as it was). */
        fun notRunning(
            name: String,
            ended: SupervisedProcess? = null,
        ): String {
            if (ended == null) return "No running process named \"$name\". ${listHint()} to see the processes."
            val how = ended.status.name.lowercase() + ended.exitCode?.let { " with exit code $it" }.orEmpty()
            return "\"$name\" is not running: it already $how, so there is nothing to stop. It stays listed with its log " +
                "until it is started again; ${restart(name)} starts it with the same settings."
        }
    }

    private fun required(
        args: JSONObject,
        key: String,
    ): String =
        args.optString(key).trim().takeIf { it.isNotEmpty() && !args.isNull(key) } ?: throw IllegalArgumentException("$key is required")

    private fun ok(data: JSONObject) = JSONObject().put("ok", true).put("data", data)

    private fun error(message: String) = JSONObject().put("ok", false).put("error", message)

    private fun write(
        requestId: String,
        response: JSONObject,
    ) {
        GuestFiles.write(rootfsDir, "$RESPONSES/$requestId.json", response.toString())
    }

    private fun prune(
        relativeDirectory: String,
        now: Long,
    ) {
        GuestFiles
            .listFiles(rootfsDir, relativeDirectory)
            .filter { now - it.lastModifiedMillis > STALE_AFTER_MILLIS }
            .forEach { GuestFiles.delete(rootfsDir, "$relativeDirectory/${it.name}") }
    }

    companion object {
        const val BRIDGE_RELATIVE_PATH = "${AgentBridgeRoot.RELATIVE_ROOT}/run-bridge"
        private const val PENDING = "$BRIDGE_RELATIVE_PATH/pending"
        private const val RESPONSES = "$BRIDGE_RELATIVE_PATH/responses"

        /** Far past any request `andcode-run` writes; anything larger is not read. */
        private const val MAX_REQUEST_BYTES = 256L * 1024
        const val POLL_INTERVAL_MILLIS = 500L
        const val STALE_AFTER_MILLIS = 15 * 60_000L

        /** Just past the guest command's 30 s wait (`RESPONSE_TIMEOUT_S` in andcode-run; keep in step). */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 35_000L
        private const val DEFAULT_LOG_CHARACTERS = 4_000
        private const val MAX_LOG_CHARACTERS = 100_000
        private const val MAX_PORT = 65_535
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
