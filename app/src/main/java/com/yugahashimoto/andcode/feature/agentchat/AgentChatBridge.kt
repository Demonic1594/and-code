package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.util.pollWhileActive
import com.yugahashimoto.andcode.runtime.local.GuestFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * Request/response file bridge between the guest `and-code-sessions` MCP server and the app's
 * [AgentChatService], laid out like the schedule bridge.
 *
 * The server and the guest cannot reach the app's chats, so the server writes a request under
 * `pending/<id>.json` inside [workspaceDir]/.and-code/sessions-bridge (the guest sees the same tree
 * at `/workspace/.and-code/sessions-bridge`) and [pollOnce] picks it up, runs [handle] on it, and
 * writes `responses/<id>.json` for the server to read.
 *
 * Unlike the schedule bridge, a request can take as long as the user takes to approve it, so each
 * one runs on its own coroutine in [scope] and the poll goes on meanwhile. A request is deleted as
 * soon as it has been read, before it runs: one that outlives the process is reported as failed by
 * the guest rather than run twice, which matters for a call that starts a turn in another chat.
 */
class AgentChatBridge(
    private val workspaceDir: File,
    private val handle: suspend (JSONObject) -> JSONObject,
    private val scope: CoroutineScope,
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val staleAfterMillis: Long = STALE_AFTER_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val bridgeDir: File = File(workspaceDir, BRIDGE_RELATIVE_PATH)

    /** Runs the poll loop until cancelled; launched on the application scope. See [pollWhileActive]. */
    suspend fun run(active: Flow<Boolean>) {
        // A failing request or IO error must never kill the bridge for the process lifetime.
        active.pollWhileActive(pollIntervalMillis) { runCatching { pollOnce() } }
    }

    /**
     * Starts every pending request and prunes stale files. Every file goes through [GuestFiles],
     * relative to [workspaceDir]: the guest writes this tree, so a link it planted is never read,
     * written or pruned through, and a request is read only up to [MAX_REQUEST_BYTES].
     */
    fun pollOnce() {
        // The guest MCP server creates the tree on its first call.
        if (!bridgeDir.isDirectory) return
        val now = clock()
        GuestFiles
            .listFiles(workspaceDir, PENDING)
            .filter { it.name.endsWith(".json") }
            .sortedBy { it.name }
            .forEach { take(it.name, now) }
        pruneStale(PENDING, now)
        pruneStale(RESPONSES, now)
    }

    private fun take(
        fileName: String,
        now: Long,
    ) {
        val requestId = File(fileName).nameWithoutExtension
        val pending = "$PENDING/$fileName"
        val text = runCatching { GuestFiles.readText(workspaceDir, pending, MAX_REQUEST_BYTES) }.getOrNull()
        // Claimed before it runs, so no second poll can start it too.
        val claimed = GuestFiles.delete(workspaceDir, pending)
        if (!claimed) return
        if (text == null) {
            writeResponse(requestId, error("Malformed request"), now)
            return
        }
        val request = runCatching { JSONObject(text) }.getOrNull()
        if (request == null) {
            writeResponse(requestId, error("Malformed request"), now)
            return
        }
        // The guest stops waiting after 75 s and reports the call as failed. One that sat unanswered
        // past that must not run on the way back in, or a message the agent was told did not go out
        // would go out anyway.
        val createdAtMs = request.optLong("createdAtMs", 0L)
        if (createdAtMs > 0L && now - createdAtMs > REQUEST_EXPIRES_AFTER_MILLIS) {
            writeResponse(requestId, error("Request expired before the AndCode app could handle it"), now)
            return
        }
        scope.launch {
            val response =
                try {
                    ok(handle(request))
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    error(failure.message?.takeIf(String::isNotBlank) ?: failure.javaClass.simpleName)
                }
            writeResponse(requestId, response, clock())
        }
    }

    /** Written aside and renamed in by [GuestFiles], so the guest never reads half a reply. */
    private fun writeResponse(
        requestId: String,
        payload: JSONObject,
        now: Long,
    ) {
        runCatching { GuestFiles.write(workspaceDir, "$RESPONSES/$requestId.json", payload.put("at", now).toString()) }
    }

    /** Old replies, and a temporary file a crash left behind; links are left alone. */
    private fun pruneStale(
        relativeDirectory: String,
        now: Long,
    ) {
        GuestFiles
            .listFiles(workspaceDir, relativeDirectory)
            .filter { it.name.endsWith(".json") || it.name.endsWith(".tmp") }
            .filter { now - it.lastModifiedMillis > staleAfterMillis }
            .forEach { GuestFiles.delete(workspaceDir, "$relativeDirectory/${it.name}") }
    }

    private fun ok(data: JSONObject): JSONObject = JSONObject().put("ok", true).put("data", data)

    private fun error(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    companion object {
        /** Path under the workspace (guest-visible at /workspace) where the MCP server writes. */
        const val BRIDGE_RELATIVE_PATH = ".and-code/sessions-bridge"
        private const val PENDING = "$BRIDGE_RELATIVE_PATH/pending"
        private const val RESPONSES = "$BRIDGE_RELATIVE_PATH/responses"

        /** Far past any request the guest MCP server writes; anything larger is not read. */
        private const val MAX_REQUEST_BYTES = 1024L * 1024

        const val POLL_INTERVAL_MILLIS = 800L
        const val STALE_AFTER_MILLIS = 15 * 60_000L

        /**
         * Just past the guest's 75 s reply timeout (`RESPONSE_TIMEOUT_S` in andcode-sessions-mcp.py,
         * which must be kept in step with this), so a request is dropped once its caller has given
         * up on it. The guest reads the same kernel clock as this process.
         */
        const val REQUEST_EXPIRES_AFTER_MILLIS = 80_000L
    }
}
