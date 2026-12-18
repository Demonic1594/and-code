package com.yugahashimoto.andcode.feature.watch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.yugahashimoto.andcode.core.util.pollWhileActive
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.File

/**
 * Everything that makes agent watches work on the phone: the store, the checks, the bridge the
 * guest `and-code-watch` server talks through, the notifications, the follow-up messages to chats,
 * and the alarm that keeps checking while nothing else runs.
 *
 * How often checks run, and what keeps the phone awake for them:
 * - while AndCode is on screen or an agent is working, a loop runs every [TICK_MILLIS] and checks
 *   whatever is due (each watch has its own interval, 30 seconds for network sources by default);
 * - for pull requests, GitHub Event Streams can tell the app about a change as it happens while
 *   the app is in use, and the watch is then checked at once ([GitHubEventStreams]);
 * - otherwise an inexact alarm that may run in Doze wakes the app for one round when the next watch
 *   is due. Android spaces such alarms out (about every 9 to 15 minutes in Doze), so an idle phone
 *   hears about an event later, but never keeps a wake lock or a foreground service for a watch;
 * - without a connection, network watches wait instead of failing.
 *
 * The [AutopilotLoop] rides on the same rounds: its checks are watches of its own, and a fix
 * request waiting for its chat keeps the alarm coming like a follow-up does.
 */
class AgentWatches(
    private val context: Context,
    private val scope: CoroutineScope,
    workspaceDir: File,
    httpClient: OkHttpClient,
    githubToken: () -> String?,
    processes: () -> List<WatchedProcess>,
    sessions: WatchSessionResolver,
    waker: WatchWaker,
    appLocked: () -> Boolean,
    /** Files outside `/workspace`: whether one may be watched, and where it is on this phone. */
    outside: OutsideFiles = OutsideFiles(),
) {
    private val store = JsonWatchStore(File(context.filesDir, STORE_FILE))
    private val engine =
        WatchEngine(
            store = store,
            checker =
                WatchChecker(
                    OkHttpWatchHttp(httpClient),
                    githubToken,
                    workspaceDir,
                    processes,
                    outside = outside,
                ),
            online = ::online,
            streamed = { streams.streamedIds() },
        )
    private val streams =
        GitHubEventStreams(
            transport = OkHttpEventStreamTransport(httpClient),
            token = githubToken,
            watches = store::all,
            onChange = ::checkSoon,
        )
    private val notifications = WatchNotifications(context, appLocked)
    private val delivery = WatchDelivery(store, waker)
    private val autopilot =
        AutopilotLoop(
            runs = JsonAutopilotStore(File(context.filesDir, AUTOPILOT_FILE)),
            watches = store,
            waker = waker,
            notifier = { notifications.notifyAutopilot(it) },
        )
    private val bridge =
        WatchBridge(
            workspaceDir = workspaceDir,
            store = store,
            engine = engine,
            sessions = sessions,
            githubConnected = { !githubToken().isNullOrBlank() },
            processNames = { processes().map(WatchedProcess::name).toSet() },
            onChanged = ::armAlarm,
            autopilot = autopilot,
        )
    private val round = Mutex()

    /** Starts the bridge and the check loop, both parked while [active] is false, and arms the alarm for the rest. */
    fun start(active: Flow<Boolean>) {
        scope.launch { bridge.run(active) }
        scope.launch { active.pollWhileActive(TICK_MILLIS) { runCatching { runRound() } } }
        scope.launch { streams.run(active) }
        armAlarm()
    }

    /**
     * One round: check what is due, tell the user what ended, tell chats that are free, and arm the
     * alarm for the next round. Rounds never overlap, so a chat is never sent the same outcome twice.
     * Watches in [dueNow] are checked in this round whatever their next turn was.
     */
    suspend fun runRound(dueNow: Set<String> = emptySet()) {
        round.withLock {
            if (dueNow.isNotEmpty()) markDue(dueNow)
            engine.runDue().forEach { notifications.notify(it) }
            delivery.deliverPending()
            autopilot.advance()
            armAlarm()
        }
    }

    /**
     * A chat finished a turn. What was held for it while it was busy is sent at once rather than
     * left to the rounds: a round would bring it only every few seconds while one runs at all, and
     * once no agent is working the rounds stop, so only the slow alarm would. Returns true when the
     * chat belongs to an autopilot run, whose turns are steps of the run, so the usual "finished"
     * notice should be left out.
     */
    fun onSessionIdle(sessionId: String): Boolean {
        scope.launch {
            runCatching {
                round.withLock {
                    delivery.deliverPending(sessionId)
                    armAlarm()
                }
            }
        }
        return runCatching { autopilot.onSessionIdle(sessionId) }.getOrDefault(false)
    }

    /** GitHub said these watches' pull request changed: check them now instead of at their next turn. */
    private suspend fun checkSoon(ids: Set<String>) {
        if (ids.isNotEmpty()) runCatching { runRound(dueNow = ids) }
    }

    private fun markDue(ids: Set<String>) {
        val now = System.currentTimeMillis()
        store.update { list ->
            list.map {
                if (it.id in ids && it.status == WatchStatus.ACTIVE) {
                    it.copy(
                        nextCheckAtMillis = minOf(it.nextCheckAtMillis, now),
                    )
                } else {
                    it
                }
            }
        }
    }

    private fun online(): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return runCatching {
            val network = connectivity.activeNetwork ?: return@runCatching false
            connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }.getOrDefault(true)
    }

    /** Sets the alarm for the next due check, or clears it when nothing is left to check or tell. */
    private fun armAlarm() {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val watches = store.all()
        val nextDue = engine.nextDueAt()
        val pendingDelivery = watches.any(AgentWatch::awaitsDelivery) || autopilot.needsRounds()
        val intent = alarmIntent(context)
        if (nextDue == null && !pendingDelivery) {
            alarms.cancel(intent)
            return
        }
        val now = System.currentTimeMillis()
        val at = maxOf(nextDue ?: (now + MIN_ALARM_GAP_MILLIS), now + MIN_ALARM_GAP_MILLIS)
        runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent) }
    }

    companion object {
        private const val STORE_FILE = "agent-watches.json"
        private const val AUTOPILOT_FILE = "autopilot-runs.json"
        const val TICK_MILLIS = 5_000L

        /** The alarm only covers idle time; while the app is in use the loop is faster anyway. */
        private const val MIN_ALARM_GAP_MILLIS = 60_000L

        const val ACTION_CHECK_WATCHES = "com.yugahashimoto.andcode.CHECK_WATCHES"

        private fun alarmIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, WatchAlarmReceiver::class.java).setAction(ACTION_CHECK_WATCHES),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}

/**
 * Sends a chat its follow-up message the way a queued message is sent: only while the chat is not
 * working, and marked as running so the app shows the new turn.
 */
class ChatWaker(
    private val backendFor: (String?) -> OpenCodeBackend?,
    private val busySessions: () -> Set<String>,
    /** Records that the chat runs a turn, on the chat's own runtime, so the app follows the right one. */
    private val markRunning: (String, String?) -> Unit,
) : WatchWaker {
    override suspend fun wake(
        session: WatchSession,
        prompt: String,
    ): WakeResult {
        if (session.sessionId in busySessions()) return WakeResult.BUSY
        val backend = backendFor(session.runtimeId) ?: return WakeResult.GONE
        val sent =
            withTimeoutOrNull(WAKE_TIMEOUT_MILLIS) {
                backend.sendMessage(session.sessionId, followUpPrompt(backend, session.sessionId, prompt))
                markRunning(session.sessionId, session.runtimeId)
                true
            }
        return if (sent == true) WakeResult.SENT else WakeResult.BUSY
    }

    private companion object {
        const val WAKE_TIMEOUT_MILLIS = 30_000L
    }
}
