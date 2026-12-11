package com.yugahashimoto.andcode.feature.watch

import org.json.JSONObject

/** What an agent can watch. [id] is the name agents use in `watch_create`. */
enum class WatchKind(
    val id: String,
    /** The conditions this kind can wait for; the first is the default. */
    val conditions: List<String>,
    /** True when a check makes a network request, so it waits for a connection and backs off. */
    val network: Boolean,
) {
    GITHUB_PR("github_pr", listOf("checks", "merged", "closed", "review", "comment"), network = true),
    GITHUB_RUN("github_run", listOf("completed"), network = true),
    GITHUB_NOTIFICATIONS("github_notifications", listOf("new"), network = true),
    URL("url", listOf("status", "contains", "changes"), network = true),
    FILE("file", listOf("exists", "gone", "changes", "contains"), network = false),
    PROCESS("process", listOf("exits"), network = false),
    ;

    companion object {
        fun of(id: String): WatchKind? = entries.firstOrNull { it.id == id }
    }
}

enum class WatchStatus {
    /** Still checking. */
    ACTIVE,

    /** The condition was met; [AgentWatch.event] says how. */
    FIRED,

    /** Ran out of time before the condition was met. */
    EXPIRED,

    /** Stopped by the agent. */
    CANCELLED,

    /** Could not be checked any more (a refused token, a repository that is not there, too many errors in a row). */
    FAILED,
    ;

    val isFinal: Boolean get() = this != ACTIVE
}

/**
 * What ended a watch, in words for the agent and the notification.
 *
 * [summary] is built by AndCode from fields it chose (states, check names, logins), never from free
 * text someone else wrote, such as a comment's body: it is shown to the user and handed to the agent,
 * so it must not carry instructions from a stranger. [url] points at the thing itself for whoever
 * wants the whole story.
 */
data class WatchEvent(
    val summary: String,
    val outcome: String,
    val url: String? = null,
    val atMillis: Long,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("summary", summary)
            .put("outcome", outcome)
            .put("url", url ?: JSONObject.NULL)
            .put("at", atMillis)

    companion object {
        fun fromJson(json: JSONObject): WatchEvent =
            WatchEvent(
                summary = json.optString("summary"),
                outcome = json.optString("outcome"),
                url = json.optString("url").takeIf { it.isNotEmpty() && !json.isNull("url") },
                atMillis = json.optLong("at"),
            )
    }
}

/** The chat a watch reports back to. */
data class WatchSession(
    val sessionId: String,
    val runtimeId: String?,
)

/**
 * One watch an agent set up through the `and-code-watch` MCP server.
 *
 * [target] holds the kind's own parameters as the agent gave them (`repo`, `number`, `url`,
 * `path`, ...), and [memo] what the checks remember between runs: ETags, a content hash, the
 * head commit last seen. Neither ever holds a token.
 */
data class AgentWatch(
    val id: String,
    val kind: WatchKind,
    val condition: String,
    val target: Map<String, String>,
    val label: String,
    val createdAtMillis: Long,
    val expiresAtMillis: Long,
    val intervalMillis: Long,
    val notify: Boolean,
    val wake: Boolean,
    val session: WatchSession? = null,
    val status: WatchStatus = WatchStatus.ACTIVE,
    val nextCheckAtMillis: Long = createdAtMillis,
    val lastCheckedAtMillis: Long? = null,
    val lastNote: String? = null,
    val failures: Int = 0,
    val memo: Map<String, String> = emptyMap(),
    val event: WatchEvent? = null,
    /** Whether the chat was told the outcome (or telling it was given up). Only meaningful with [wake]. */
    val delivered: Boolean = false,
) {
    /** True once the outcome still has to reach the chat. */
    val awaitsDelivery: Boolean get() = wake && session != null && status.isFinal && status != WatchStatus.CANCELLED && !delivered

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("kind", kind.id)
            .put("condition", condition)
            .put("target", JSONObject(target))
            .put("label", label)
            .put("createdAt", createdAtMillis)
            .put("expiresAt", expiresAtMillis)
            .put("intervalMs", intervalMillis)
            .put("notify", notify)
            .put("wake", wake)
            .put("sessionId", session?.sessionId ?: JSONObject.NULL)
            .put("runtimeId", session?.runtimeId ?: JSONObject.NULL)
            .put("status", status.name)
            .put("nextCheckAt", nextCheckAtMillis)
            .put("lastCheckedAt", lastCheckedAtMillis ?: JSONObject.NULL)
            .put("lastNote", lastNote ?: JSONObject.NULL)
            .put("failures", failures)
            .put("memo", JSONObject(memo))
            .put("event", event?.toJson() ?: JSONObject.NULL)
            .put("delivered", delivered)

    /** The view an agent gets: no memo (ETags and hashes mean nothing to it), times as epoch millis. */
    fun toAgentJson(): JSONObject =
        JSONObject()
            .put("watchId", id)
            .put("kind", kind.id)
            .put("until", condition)
            .put("target", JSONObject(target))
            .put("label", label)
            .put("status", status.name.lowercase())
            .put("createdAt", createdAtMillis)
            .put("expiresAt", expiresAtMillis)
            .put("intervalSeconds", intervalMillis / 1000)
            .put("lastCheckedAt", lastCheckedAtMillis ?: JSONObject.NULL)
            .put("lastNote", lastNote ?: JSONObject.NULL)
            .put("notify", notify)
            .put("wake", wake)
            .put("wakesChat", session != null && wake)
            .put("event", event?.toJson() ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): AgentWatch? {
            val kind = WatchKind.of(json.optString("kind")) ?: return null
            val status = runCatching { WatchStatus.valueOf(json.optString("status")) }.getOrNull() ?: return null
            val sessionId = json.optString("sessionId").takeIf { it.isNotEmpty() && !json.isNull("sessionId") }
            return AgentWatch(
                id = json.optString("id").takeIf(String::isNotEmpty) ?: return null,
                kind = kind,
                condition = json.optString("condition"),
                target = json.optJSONObject("target").toStringMap(),
                label = json.optString("label"),
                createdAtMillis = json.optLong("createdAt"),
                expiresAtMillis = json.optLong("expiresAt"),
                intervalMillis = json.optLong("intervalMs"),
                notify = json.optBoolean("notify", true),
                wake = json.optBoolean("wake", false),
                session =
                    sessionId?.let {
                        WatchSession(it, json.optString("runtimeId").takeIf { id -> id.isNotEmpty() && !json.isNull("runtimeId") })
                    },
                status = status,
                nextCheckAtMillis = json.optLong("nextCheckAt"),
                lastCheckedAtMillis =
                    if (json.isNull(
                            "lastCheckedAt",
                        ) || !json.has("lastCheckedAt")
                    ) {
                        null
                    } else {
                        json.optLong("lastCheckedAt")
                    },
                lastNote = json.optString("lastNote").takeIf { it.isNotEmpty() && !json.isNull("lastNote") },
                failures = json.optInt("failures"),
                memo = json.optJSONObject("memo").toStringMap(),
                event = json.optJSONObject("event")?.let(WatchEvent::fromJson),
                delivered = json.optBoolean("delivered", false),
            )
        }

        private fun JSONObject?.toStringMap(): Map<String, String> = this?.keys()?.asSequence()?.associateWith { optString(it) }.orEmpty()
    }
}
