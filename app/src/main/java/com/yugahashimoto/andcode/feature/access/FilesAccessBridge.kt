package com.yugahashimoto.andcode.feature.access

import com.yugahashimoto.andcode.core.util.pollWhileActive
import com.yugahashimoto.andcode.runtime.local.AgentBridgeRoot
import com.yugahashimoto.andcode.runtime.local.BridgeChat
import com.yugahashimoto.andcode.runtime.local.GuestFiles
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject
import java.io.File

/**
 * Where the guest's files server (`and-code-files`) asks before it reads outside the chat's project
 * and `/workspace`: the same file bridge as [com.yugahashimoto.andcode.runtime.local.RunBridge],
 * under `/root/.local/share/and-code/files-bridge` of one rootfs ([rootfsDir]).
 *
 * A request names the paths of one tool call, and the reply only what [access] says about them:
 * `allowed`, or `denied` or `pending` with the words for the agent. The rules themselves never go to
 * the guest.
 */
class FilesAccessBridge(
    private val rootfsDir: File,
    private val access: NativeAccessGate,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Polls while [active] says the guest could be asking; see the schedule bridge for why it is required. */
    suspend fun run(active: Flow<Boolean>) {
        active.pollWhileActive(pollIntervalMillis) { runCatching { pollOnce() } }
    }

    /** Answers every pending request and prunes old files, all through [GuestFiles] as the guest writes this tree. */
    fun pollOnce() {
        if (!File(rootfsDir, BRIDGE_RELATIVE_PATH).isDirectory) return
        val now = clock()
        GuestFiles.listFiles(rootfsDir, PENDING).filter { File(it.name).extension == "json" }.sortedBy { it.name }.forEach { entry ->
            val pending = "$PENDING/${entry.name}"
            val request = runCatching { GuestFiles.readText(rootfsDir, pending, MAX_REQUEST_BYTES)?.let(::JSONObject) }.getOrNull()
            val reply =
                runCatching { answer(request, now) }
                    .getOrElse { error("The app could not handle the request (${it.javaClass.simpleName}).") }
            GuestFiles.delete(rootfsDir, pending)
            GuestFiles.write(rootfsDir, "$RESPONSES/${File(entry.name).nameWithoutExtension}.json", reply.toString())
        }
        prune(PENDING, now)
        prune(RESPONSES, now)
    }

    private fun answer(
        request: JSONObject?,
        now: Long,
    ): JSONObject {
        val createdAt = request?.optLong("createdAtMs", 0L) ?: 0L
        val targets = request?.let(::targets).orEmpty()
        return when {
            request == null -> error("malformed request")
            // The server gave up on it: a card now would be for a call nobody waits for.
            createdAt > 0L && now - createdAt > REQUEST_EXPIRES_AFTER_MILLIS -> error("request expired before the app could handle it")
            request.optString("op") != OP_READ -> error("unknown operation")
            targets.isEmpty() || targets.size > MAX_PATHS -> error("name 1 to $MAX_PATHS paths")
            else -> reply(access.checkAll(NativeTool.READ_FILES, targets, BridgeChat.of(request)))
        }
    }

    private fun targets(request: JSONObject): List<AccessTarget> {
        val paths = request.optJSONObject("args")?.optJSONArray("paths") ?: return emptyList()
        return (0 until paths.length()).map { index ->
            val item = paths.getJSONObject(index)
            // Anything but a plain "no" counts as a folder, which is the stricter question.
            AccessTarget(item.getString("path"), folder = item.optBoolean("folder", true))
        }
    }

    private fun reply(check: AccessCheck): JSONObject =
        when (check) {
            AccessCheck.Allowed -> ok("allowed", null)
            is AccessCheck.Denied -> ok("denied", check.message)
            is AccessCheck.Pending -> ok("pending", check.message)
        }

    private fun ok(
        answer: String,
        message: String?,
    ): JSONObject = JSONObject().put("ok", true).put("data", JSONObject().put("access", answer).putOpt("message", message))

    private fun error(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    private fun prune(
        folder: String,
        now: Long,
    ) {
        GuestFiles
            .listFiles(rootfsDir, folder)
            .filter { now - it.lastModifiedMillis > STALE_AFTER_MILLIS }
            .forEach { GuestFiles.delete(rootfsDir, "$folder/${it.name}") }
    }

    companion object {
        val BRIDGE_RELATIVE_PATH = AgentBridgeRoot.relativePath("files")
        private val PENDING = "$BRIDGE_RELATIVE_PATH/pending"
        private val RESPONSES = "$BRIDGE_RELATIVE_PATH/responses"
        private const val OP_READ = "read"

        /** Keep in step with `MAX_PATHS` in andcode-files-access.py. */
        const val MAX_PATHS = 200
        private const val MAX_REQUEST_BYTES = 1024L * 1024
        const val POLL_INTERVAL_MILLIS = 500L
        private const val STALE_AFTER_MILLIS = 15 * 60_000L

        /** Just past the server's wait (`TIMEOUT_S` in andcode-files-access.py; keep in step). */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 12_000L
    }
}
