package com.yugahashimoto.andcode.feature.watch

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Where an autopilot run stands. */
enum class AutopilotState {
    /** Waiting for the pull request's checks on the newest commit. */
    WAITING,

    /** Checks failed: the chat is being sent, or is working on, a fix. */
    FIXING,

    /** Every check passed on the newest commit. The user was told. */
    GREEN,

    /** The run needs the user: out of fixes, out of time, or the agent said it is stuck. The user was told. */
    BLOCKED,

    /** Ended without news for the user: the pull request was merged or closed, or the run was stopped. */
    STOPPED,
    ;

    val isFinal: Boolean get() = this == GREEN || this == BLOCKED || this == STOPPED
}

/** Why a run needs the user, so the notification can say it in the app's language; [AutopilotRun.note] stays English for the agent. */
enum class AutopilotBlock {
    /** The agent reported that it cannot go on without the user. */
    AGENT,

    /** The checks still failed after every fix the run allowed. */
    OUT_OF_FIXES,

    /** The run's time limit passed. */
    OUT_OF_TIME,

    /** AndCode could no longer check the pull request. */
    CHECKS_LOST,

    /** The agent ended its turn, or went silent, without pushing a fix. */
    NO_FIX,

    /** The chat could not be reached to start a fix. */
    CHAT_UNREACHABLE,
}

/**
 * One pull request an agent is carrying to green in the background (the `autopilot_*` tools).
 *
 * AndCode, not the agent, keeps the loop going: it watches the checks through a [AgentWatch] of its
 * own, sends the chat a fix request when they fail, counts the fixes, and tells the user only when
 * the checks pass or the run is stuck. [fixes] counts fix requests sent; [reruns] counts re-runs of
 * failed jobs on the current commit and starts again after each push.
 */
data class AutopilotRun(
    val id: String,
    val repo: String,
    val number: Int,
    val session: WatchSession,
    val maxFixes: Int,
    val createdAtMillis: Long,
    val deadlineMillis: Long,
    val state: AutopilotState = AutopilotState.WAITING,
    /** How often the run's own watch polls GitHub. Kept on the run, so a watch made again later polls the same. */
    val pollIntervalMillis: Long = WatchBridge.DEFAULT_NETWORK_INTERVAL_MILLIS,
    val watchId: String? = null,
    val fixes: Int = 0,
    val reruns: Int = 0,
    /** The commit whose checks failed last; a new watch waits for a commit after it. */
    val failedSha: String? = null,
    /** What the last check found, built by AndCode from GitHub's fields. */
    val lastEvent: String? = null,
    val lastUrl: String? = null,
    /** When the checks failed and a fix became due. */
    val fixDueAtMillis: Long? = null,
    /** When the fix request reached the chat; null while it still has to be sent. */
    val fixSentAtMillis: Long? = null,
    /** Whether the user was told that the chat cannot be reached yet. */
    val nudged: Boolean = false,
    /** Why the run ended, for `autopilot_status`. The user is told in words of their own language instead. */
    val note: String? = null,
    /** Why a [AutopilotState.BLOCKED] run needs the user. */
    val block: AutopilotBlock? = null,
    val updatedAtMillis: Long = createdAtMillis,
) {
    val label: String get() = "PR #$number in $repo"

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("repo", repo)
            .put("number", number)
            .put("sessionId", session.sessionId)
            .put("runtimeId", session.runtimeId ?: JSONObject.NULL)
            .put("maxFixes", maxFixes)
            .put("createdAt", createdAtMillis)
            .put("deadline", deadlineMillis)
            .put("state", state.name)
            .put("pollIntervalMs", pollIntervalMillis)
            .put("watchId", watchId ?: JSONObject.NULL)
            .put("fixes", fixes)
            .put("reruns", reruns)
            .put("failedSha", failedSha ?: JSONObject.NULL)
            .put("lastEvent", lastEvent ?: JSONObject.NULL)
            .put("lastUrl", lastUrl ?: JSONObject.NULL)
            .put("fixDueAt", fixDueAtMillis ?: JSONObject.NULL)
            .put("fixSentAt", fixSentAtMillis ?: JSONObject.NULL)
            .put("nudged", nudged)
            .put("note", note ?: JSONObject.NULL)
            .put("block", block?.name ?: JSONObject.NULL)
            .put("updatedAt", updatedAtMillis)

    /** The view an agent gets. */
    fun toAgentJson(): JSONObject =
        JSONObject()
            .put("runId", id)
            .put("repo", repo)
            .put("number", number)
            .put("state", state.name.lowercase())
            .put("fixesUsed", fixes)
            .put("maxFixes", maxFixes)
            .put("rerunsOnThisCommit", reruns)
            .put("deadline", deadlineMillis)
            .put("lastCheck", lastEvent ?: JSONObject.NULL)
            .put("note", note ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): AutopilotRun? {
            val state = runCatching { AutopilotState.valueOf(json.optString("state")) }.getOrNull() ?: return null
            val sessionId = json.optString("sessionId").takeIf(String::isNotEmpty) ?: return null
            return AutopilotRun(
                id = json.optString("id").takeIf(String::isNotEmpty) ?: return null,
                repo = json.optString("repo"),
                number = json.optInt("number"),
                session = WatchSession(sessionId, json.stringOrNull("runtimeId")),
                maxFixes = json.optInt("maxFixes"),
                createdAtMillis = json.optLong("createdAt"),
                deadlineMillis = json.optLong("deadline"),
                state = state,
                // A run saved before this was kept polls as it did then.
                pollIntervalMillis = json.optLong("pollIntervalMs", WatchBridge.DEFAULT_NETWORK_INTERVAL_MILLIS),
                watchId = json.stringOrNull("watchId"),
                fixes = json.optInt("fixes"),
                reruns = json.optInt("reruns"),
                failedSha = json.stringOrNull("failedSha"),
                lastEvent = json.stringOrNull("lastEvent"),
                lastUrl = json.stringOrNull("lastUrl"),
                fixDueAtMillis = json.longOrNull("fixDueAt"),
                fixSentAtMillis = json.longOrNull("fixSentAt"),
                nudged = json.optBoolean("nudged", false),
                note = json.stringOrNull("note"),
                block = json.stringOrNull("block")?.let { name -> AutopilotBlock.entries.firstOrNull { it.name == name } },
                updatedAtMillis = json.optLong("updatedAt"),
            )
        }

        private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key).takeIf(String::isNotEmpty)

        private fun JSONObject.longOrNull(key: String): Long? = if (isNull(key) || !has(key)) null else optLong(key)
    }
}

/** Where autopilot runs live between rounds and across process restarts. */
interface AutopilotStore {
    fun all(): List<AutopilotRun>

    fun get(id: String): AutopilotRun? = all().firstOrNull { it.id == id }

    /** Applies [change] to the stored list under one lock and saves the result. */
    fun update(change: (List<AutopilotRun>) -> List<AutopilotRun>): List<AutopilotRun>
}

/**
 * Keeps runs in one JSON file in the app's private storage, written aside and renamed in. Finished
 * runs are kept for [keepFinishedMillis] so `autopilot_status` can still say how they ended.
 */
class JsonAutopilotStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keepFinishedMillis: Long = KEEP_FINISHED_MILLIS,
) : AutopilotStore {
    private val lock = Any()
    private var cache: List<AutopilotRun>? = null

    override fun all(): List<AutopilotRun> = synchronized(lock) { load() }

    override fun update(change: (List<AutopilotRun>) -> List<AutopilotRun>): List<AutopilotRun> =
        synchronized(lock) {
            val now = clock()
            val next = change(load()).filterNot { it.state.isFinal && now - it.updatedAtMillis > keepFinishedMillis }
            save(next)
            next
        }

    private fun load(): List<AutopilotRun> {
        cache?.let { return it }
        val loaded =
            runCatching {
                if (!file.isFile) return@runCatching emptyList()
                val array = JSONArray(file.readText())
                (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(AutopilotRun::fromJson) }
            }.getOrDefault(emptyList())
        cache = loaded
        return loaded
    }

    private fun save(runs: List<AutopilotRun>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(JSONArray(runs.map(AutopilotRun::toJson)).toString())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
        cache = runs
    }

    companion object {
        const val KEEP_FINISHED_MILLIS = 24 * 60 * 60_000L
    }
}
