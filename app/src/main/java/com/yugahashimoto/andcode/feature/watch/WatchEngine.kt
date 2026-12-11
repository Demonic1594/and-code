package com.yugahashimoto.andcode.feature.watch

import kotlin.math.max
import kotlin.math.min

/**
 * Runs the checks of every watch that is due and records what they found.
 *
 * The engine never decides when to run: whoever owns it calls [runDue] from a loop while AndCode
 * is open or an agent is working, and from an alarm otherwise. Each call checks only the watches
 * whose [AgentWatch.nextCheckAtMillis] has come, so calling it often costs one look at the store.
 *
 * How the next check is spaced:
 * - after "not yet", the watch's own interval, or longer when the source asked for that
 *   (GitHub's `X-Poll-Interval`, a rate limit's reset time);
 * - after an error, the interval doubled for each error in a row, up to [MAX_BACKOFF_MILLIS];
 *   after [MAX_FAILURES] errors in a row the watch is given up as failed;
 * - with no network connection, a network watch is not checked and does not count an error;
 * - while GitHub pushes a watch's events ([streamed]), only every few minutes, as a backup;
 * - never later than the watch's end, so running out of time is reported on time.
 */
class WatchEngine(
    private val store: WatchStore,
    private val checker: WatchChecker,
    private val online: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Watches whose source tells AndCode about changes, so polling them is only a backup. */
    private val streamed: () -> Set<String> = { emptySet() },
) {
    private val inFlight = mutableSetOf<String>()

    /** Checks every due watch and returns the ones that ended in this call. */
    fun runDue(): List<AgentWatch> {
        val now = clock()
        val due = claim { it.status == WatchStatus.ACTIVE && it.nextCheckAtMillis <= now }
        return try {
            due.mapNotNull(::checkOne)
        } finally {
            release(due)
        }
    }

    /** Checks one watch right away, whatever its schedule, unless a check of it is already running. */
    fun checkNow(id: String): AgentWatch? {
        val claimed = claim { it.id == id && it.status == WatchStatus.ACTIVE }
        return try {
            claimed.firstOrNull()?.let(::checkOne)
            store.get(id)
        } finally {
            release(claimed)
        }
    }

    /** When the next active watch is due, or null when none is active. */
    fun nextDueAt(): Long? = store.all().filter { it.status == WatchStatus.ACTIVE }.minOfOrNull { it.nextCheckAtMillis }

    private fun claim(predicate: (AgentWatch) -> Boolean): List<AgentWatch> =
        synchronized(inFlight) {
            store.all().filter { predicate(it) && it.id !in inFlight }.also { picked -> picked.forEach { inFlight += it.id } }
        }

    private fun release(watches: List<AgentWatch>) {
        synchronized(inFlight) { watches.forEach { inFlight -= it.id } }
    }

    /** Returns the watch if this check ended it. */
    private fun checkOne(watch: AgentWatch): AgentWatch? {
        val now = clock()
        val next =
            when {
                now >= watch.expiresAtMillis -> expire(watch, now)
                watch.kind.network && !online() ->
                    watch.copy(nextCheckAtMillis = scheduleAfter(watch, now, watch.intervalMillis), lastNote = WAITING_FOR_NETWORK)
                else -> apply(watch, runCatching { checker.check(watch) }.getOrElse { unexpected(watch, it) }, now)
            }
        var ended: AgentWatch? = null
        store.update { list ->
            list.map { stored ->
                // The agent may have cancelled it while the check ran: that stands.
                if (stored.id != watch.id || stored.status != WatchStatus.ACTIVE) {
                    stored
                } else {
                    next.also { if (it.status.isFinal) ended = it }
                }
            }
        }
        return ended
    }

    private fun apply(
        watch: AgentWatch,
        result: CheckResult,
        now: Long,
    ): AgentWatch {
        val checked = watch.copy(lastCheckedAtMillis = now, memo = result.memo)
        return when (result) {
            is CheckResult.Fired ->
                checked.copy(
                    status = WatchStatus.FIRED,
                    event = WatchEvent(result.summary, result.outcome, result.url, now),
                    lastNote = null,
                    failures = 0,
                )
            is CheckResult.Waiting ->
                checked.copy(
                    lastNote = result.note,
                    failures = 0,
                    nextCheckAtMillis = scheduleAfter(watch, now, max(pollInterval(watch), result.retryAfterMillis ?: 0)),
                )
            is CheckResult.Failed -> {
                val failures = watch.failures + 1
                if (result.permanent || failures >= MAX_FAILURES) {
                    val why = if (result.permanent) result.message else "$failures errors in a row, the last: ${result.message}"
                    checked.copy(
                        status = WatchStatus.FAILED,
                        failures = failures,
                        lastNote = result.message,
                        event = WatchEvent("Stopped watching ${watch.label}: $why", "failed", null, now),
                    )
                } else {
                    val backoff = min(watch.intervalMillis shl min(failures, MAX_SHIFT), MAX_BACKOFF_MILLIS)
                    checked.copy(
                        failures = failures,
                        lastNote = "error, trying again: ${result.message}",
                        nextCheckAtMillis = scheduleAfter(watch, now, max(backoff, result.retryAfterMillis ?: 0)),
                    )
                }
            }
        }
    }

    private fun expire(
        watch: AgentWatch,
        now: Long,
    ): AgentWatch {
        val minutes = (watch.expiresAtMillis - watch.createdAtMillis) / 60_000
        val lastSeen = watch.lastNote?.let { " The last check found: $it." }.orEmpty()
        return watch.copy(
            status = WatchStatus.EXPIRED,
            event =
                WatchEvent(
                    "Stopped watching ${watch.label} after $minutes minutes without the condition being met.$lastSeen",
                    "expired",
                    null,
                    now,
                ),
        )
    }

    private fun pollInterval(watch: AgentWatch): Long =
        if (watch.id in streamed()) max(watch.intervalMillis, GitHubEventStreams.BACKUP_INTERVAL_MILLIS) else watch.intervalMillis

    private fun scheduleAfter(
        watch: AgentWatch,
        now: Long,
        delay: Long,
    ): Long = min(now + delay, watch.expiresAtMillis)

    private fun unexpected(
        watch: AgentWatch,
        error: Throwable,
    ): CheckResult = CheckResult.Failed(error.message ?: error::class.java.simpleName, permanent = false, memo = watch.memo)

    companion object {
        const val MAX_FAILURES = 8
        const val MAX_BACKOFF_MILLIS = 15 * 60_000L
        private const val MAX_SHIFT = 10
        const val WAITING_FOR_NETWORK = "waiting for a network connection"
    }
}
