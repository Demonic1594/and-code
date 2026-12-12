package com.yugahashimoto.andcode.feature.watch

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/** What a GitHub event stream connection reports. */
sealed interface StreamSignal {
    /** The server accepted the connection. */
    data object Opened : StreamSignal

    /** One server-sent event; heartbeats are not reported. */
    data class Event(val type: String, val data: String) : StreamSignal

    /** The connection ended or was refused ([code] is the refusal's HTTP status, null after an open stream ends). */
    data class Closed(val code: Int?, val retryAfterMillis: Long? = null) : StreamSignal
}

/** The network side of [GitHubEventStreams], so tests can script GitHub. */
interface EventStreamTransport {
    @Throws(IOException::class)
    fun post(
        url: String,
        headers: Map<String, String>,
        json: String,
    ): HttpReply

    @Throws(IOException::class)
    fun delete(
        url: String,
        headers: Map<String, String>,
    ): HttpReply

    /** Signals from one connection, ending with [StreamSignal.Closed]; cancelling the collector closes it. */
    fun events(
        url: String,
        headers: Map<String, String>,
    ): Flow<StreamSignal>
}

/**
 * Lets GitHub tell AndCode when a watched pull request changes, through GitHub Event Streams (the
 * service behind `gh event listen`), instead of asking every 30 seconds.
 *
 * An event only says that something changed, so each one makes the app check the pull request at
 * once with the usual check, which decides whether the watch's condition is met. GitHub does not
 * replay events missed while the connection is down, so polling stays as a backup: while a stream
 * is open, its watches are checked every few minutes ([streamedIds]), and every time a stream opens
 * or drops the pull request is checked once.
 *
 * Streams run only while the app is in use (AndCode on screen or an agent working): GitHub sends a
 * heartbeat every 15 seconds, which would keep the phone's radio awake if the stream stayed open
 * while the phone is idle. Then the alarm's polling takes over.
 *
 * Event Streams is a preview that GitHub enables per account from a waitlist. When it is not
 * enabled for the user's token, GitHub refuses with 403 and AndCode just polls, asking again later.
 *
 * The token is sent only to [GitHubWatchChecks.API]: every address is built here from a checked
 * subscription id, never taken from GitHub's answer. Event payloads are not kept or shown.
 */
class GitHubEventStreams(
    private val transport: EventStreamTransport,
    private val token: () -> String?,
    private val watches: () -> List<AgentWatch>,
    /** Called with the ids of watches whose pull request may have changed. */
    private val onChange: suspend (Set<String>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    private val connected: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pausedUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var unavailableUntil = 0L

    /** Active watches whose pull request has an open stream, so their regular check can slow down. */
    fun streamedIds(): Set<String> =
        watches().filter { watch -> streamTarget(watch)?.let { connected.contains(it.key) } == true }.mapTo(mutableSetOf(), AgentWatch::id)

    /** Keeps one stream per watched pull request open while [active] is true. */
    suspend fun run(active: Flow<Boolean>) {
        active.distinctUntilChanged().collectLatest { on ->
            if (on) coroutineScope { supervise() }
        }
    }

    private suspend fun CoroutineScope.supervise() {
        val jobs = mutableMapOf<String, Job>()
        try {
            while (true) {
                reconcile(jobs)
                delay(RECONCILE_MILLIS)
            }
        } finally {
            jobs.values.forEach(Job::cancel)
        }
    }

    private fun CoroutineScope.reconcile(jobs: MutableMap<String, Job>) {
        val wanted = wanted()
        (jobs.keys - wanted.keys).forEach { jobs.remove(it)?.cancel() }
        wanted.filterKeys { jobs[it]?.isActive != true }.forEach { (key, target) -> jobs[key] = launch { follow(target) } }
    }

    private fun wanted(): Map<String, StreamTarget> {
        val now = clock()
        if (token().isNullOrBlank() || now < unavailableUntil) return emptyMap()
        return watches()
            .mapNotNull(::streamTarget)
            .filter { (pausedUntil[it.key] ?: 0L) <= now }
            .associateBy(StreamTarget::key)
    }

    /** The pull request's stream for this watch, with every event type its pull request's watches need. */
    private fun streamTarget(watch: AgentWatch): StreamTarget? {
        if (watch.status != WatchStatus.ACTIVE || watch.kind != WatchKind.GITHUB_PR || watch.condition !in EVENT_TYPES) return null
        val repo = watch.target["repo"] ?: return null
        val number = watch.target["number"] ?: return null
        val types =
            watches()
                .filter { it.status == WatchStatus.ACTIVE && it.kind == WatchKind.GITHUB_PR }
                .filter { it.target["repo"] == repo && it.target["number"] == number }
                .flatMap { EVENT_TYPES[it.condition].orEmpty() }
                .toSortedSet()
        return StreamTarget(repo, number, types)
    }

    private fun idsFor(target: StreamTarget): Set<String> =
        watches().filter { streamTarget(it)?.key == target.key }.mapTo(mutableSetOf(), AgentWatch::id)

    private suspend fun follow(target: StreamTarget) {
        var subscription: String? = null
        var failures = 0
        try {
            while (failures < MAX_FAILURES) {
                val id = subscription ?: subscribe(target) ?: return
                subscription = id
                val result = listen(target, id)
                connected.remove(target.key)
                if (result.opened) {
                    failures = 0
                    // Events in the gap until the next stream opens are not replayed.
                    onChange(idsFor(target))
                } else {
                    failures++
                }
                when {
                    result.ended == END_SUBSCRIPTION -> subscription = null
                    result.code == HTTP_FORBIDDEN -> {
                        unavailableUntil = clock() + UNAVAILABLE_MILLIS
                        return
                    }
                    // Expired (24 hours) or gone: make a new one.
                    result.code == HTTP_NOT_FOUND -> subscription = null
                }
                delay(waitBefore(result, failures))
            }
            pausedUntil[target.key] = clock() + PAUSE_MILLIS
        } finally {
            connected.remove(target.key)
            subscription?.let { id -> unsubscribe(id) }
        }
    }

    /** Streams already open stay open after DELETE, so this runs after the stream is closed. */
    private suspend fun unsubscribe(id: String) {
        withContext(NonCancellable + io) { runCatching { transport.delete(subscriptionUrl(id), headers(JSON)) } }
    }

    private data class ListenResult(val opened: Boolean, val code: Int?, val retryAfterMillis: Long?, val ended: String?)

    private suspend fun listen(
        target: StreamTarget,
        id: String,
    ): ListenResult {
        var opened = false
        var closed: StreamSignal.Closed? = null
        var ended: String? = null
        val headers = headers(EVENT_STREAM)
        if (headers["Authorization"] == null) return ListenResult(false, null, null, null)
        runCatching {
            transport.events("${subscriptionUrl(id)}/events", headers).collect { signal ->
                when (signal) {
                    StreamSignal.Opened -> {
                        opened = true
                        connected.add(target.key)
                        // Catch up on what happened before the stream opened.
                        onChange(idsFor(target))
                    }
                    is StreamSignal.Event ->
                        if (signal.type == STREAM_END) {
                            ended = streamEndOutcome(signal.data)
                        } else {
                            onChange(idsFor(target))
                        }
                    is StreamSignal.Closed -> closed = signal
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
        return ListenResult(opened, closed?.code, closed?.retryAfterMillis, ended)
    }

    /** Creates the subscription; null when there is none to listen to (the reason is remembered). */
    private suspend fun subscribe(target: StreamTarget): String? {
        val body =
            JSONObject()
                .put("resource_url", "https://github.com/${target.repo}/pull/${target.number}")
                .put("event_types", JSONArray(target.eventTypes.toList()))
                .toString()
        var failures = 0
        var refused = false
        while (!refused && failures < MAX_FAILURES) {
            val headers = headers(JSON)
            if (headers["Authorization"] == null) return null
            val reply = withContext(io) { runCatching { transport.post(SUBSCRIPTIONS, headers, body) }.getOrNull() }
            when (reply?.code) {
                HTTP_OK, HTTP_CREATED -> {
                    subscriptionId(reply.body)?.let { return it }
                    refused = true
                }
                HTTP_FORBIDDEN -> {
                    unavailableUntil = clock() + UNAVAILABLE_MILLIS
                    return null
                }
                HTTP_NOT_FOUND, HTTP_UNPROCESSABLE -> refused = true
                else -> {
                    failures++
                    val retryAfter = reply?.headers?.get("retry-after")?.toLongOrNull()?.times(MILLIS_PER_SECOND)
                    delay(max(backoff(failures), retryAfter ?: 0L))
                }
            }
        }
        pausedUntil[target.key] = clock() + PAUSE_MILLIS
        return null
    }

    private fun waitBefore(
        result: ListenResult,
        failures: Int,
    ): Long {
        val jitter = random.nextLong(MIN_RECONNECT_MILLIS, MAX_RECONNECT_MILLIS)
        val base = if (result.opened) jitter else backoff(failures) + jitter
        return max(base, result.retryAfterMillis ?: 0L)
    }

    private fun backoff(failures: Int): Long = min(FIRST_BACKOFF_MILLIS shl min(failures, MAX_SHIFT), MAX_BACKOFF_MILLIS)

    private fun headers(accept: String): Map<String, String> {
        val headers =
            mutableMapOf(
                "Accept" to accept,
                "X-GitHub-Api-Version" to API_VERSION,
                "User-Agent" to WatchChecker.USER_AGENT,
            )
        token()?.takeIf(String::isNotBlank)?.let { headers["Authorization"] = "Bearer $it" }
        return headers
    }

    private data class StreamTarget(val repo: String, val number: String, val eventTypes: Set<String>) {
        val key: String = "$repo#$number|${eventTypes.joinToString(",")}"
    }

    companion object {
        private const val SUBSCRIPTIONS = "${GitHubWatchChecks.API}/event-subscriptions"
        private const val API_VERSION = "2022-11-28"
        private const val JSON = "application/vnd.github+json"
        private const val EVENT_STREAM = "text/event-stream"
        const val STREAM_END = "github.stream.end"
        private const val END_SUBSCRIPTION = "subscription_ended"
        private val SUBSCRIPTION_ID = Regex("[A-Za-z0-9_-]{1,100}")

        private const val PREFIX = "com.github.pull_request."

        /** The events that can meet each condition; comments on the conversation tab send none, so `comment` keeps polling. */
        val EVENT_TYPES: Map<String, List<String>> =
            mapOf(
                "checks" to listOf("${PREFIX}check_suite.status.changed.v1", "${PREFIX}head.changed.v1"),
                "merged" to listOf("${PREFIX}state.changed.v1"),
                "closed" to listOf("${PREFIX}state.changed.v1"),
                "review" to listOf("${PREFIX}review.submitted.v1"),
            )

        /** How often a watch with an open stream is still checked, for events lost while a connection was down. */
        const val BACKUP_INTERVAL_MILLIS = 5 * 60_000L

        private const val RECONCILE_MILLIS = 5_000L
        private const val MAX_FAILURES = 6
        private const val FIRST_BACKOFF_MILLIS = 2_000L
        private const val MAX_BACKOFF_MILLIS = 5 * 60_000L
        private const val MAX_SHIFT = 10
        private const val MIN_RECONNECT_MILLIS = 1_000L
        private const val MAX_RECONNECT_MILLIS = 5_000L
        private const val MILLIS_PER_SECOND = 1_000L

        /** After a 403 (not enabled for this account), ask again this much later. */
        const val UNAVAILABLE_MILLIS = 6 * 60 * 60_000L

        /** After repeated failures on one pull request, poll it only for this long. */
        const val PAUSE_MILLIS = 30 * 60_000L

        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_UNPROCESSABLE = 422

        private fun subscriptionUrl(id: String) = "$SUBSCRIPTIONS/$id"

        internal fun subscriptionId(body: String): String? =
            try {
                JSONObject(body).opt("id")?.toString()?.takeIf { SUBSCRIPTION_ID.matches(it) }
            } catch (_: JSONException) {
                null
            }

        internal fun streamEndOutcome(data: String): String? =
            try {
                val event = JSONObject(data)
                (event.optJSONObject("data") ?: event).optString("outcome").takeIf(String::isNotEmpty)
            } catch (_: JSONException) {
                null
            }
    }
}
