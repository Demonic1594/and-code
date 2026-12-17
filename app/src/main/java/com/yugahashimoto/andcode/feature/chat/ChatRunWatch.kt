package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.diagnostics.RunSignals
import com.yugahashimoto.andcode.core.diagnostics.StallEvidence
import com.yugahashimoto.andcode.core.diagnostics.StallReason
import com.yugahashimoto.andcode.core.diagnostics.diagnoseStall
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * How long a run may produce nothing before the chat stops taking it on faith and asks the runtime
 * what is going on. Long enough that a single slow tool call (a build, a test run) is not called a
 * stall on its own, and past the bounded post-send poll, which gives up at
 * [RESPONSE_POLL_TIMEOUT_MS] and leaves nothing else watching the turn.
 */
internal const val STALL_THRESHOLD_MS = 150_000L

/** How often a run in flight is measured against [STALL_THRESHOLD_MS]. */
internal const val STALL_CHECK_INTERVAL_MS = 30_000L

/** How long a running chat may hear nothing live before its transcript is re-read. */
internal const val CATCH_UP_QUIET_MS = 12_000L

/** The least time between two such re-reads. */
internal const val CATCH_UP_INTERVAL_MS = 10_000L

/** How often a running chat checks whether it needs to catch up. */
internal const val CATCH_UP_CHECK_MS = 4_000L

/** The most time between two catch-ups while the stream stays silent. */
internal const val CATCH_UP_MAX_INTERVAL_MS = 60_000L

/** How long the app must have been away before coming back re-reads the open chat. */
internal const val RESYNC_AFTER_AWAY_MS = 10_000L

/**
 * How often a run already reported as stalled is probed again. Once the chat has said its piece
 * there is nothing left to be timely about, and a wedged run left open for an hour should not cost
 * an hour of health checks and transcript reads on a phone battery. Any progress at all takes the
 * warning down and returns to [STALL_CHECK_INTERVAL_MS], and the card's own button probes now.
 */
internal const val STALL_RECHECK_INTERVAL_MS = 300_000L

/**
 * How [ChatViewModel] keeps up with a running chat when the live stream does not (#25): the clocks of
 * the last progress and the last stream event, re-reading the transcript when the stream reconnects,
 * has gone quiet or the app comes back on screen, and asking the runtime about a run that has
 * produced nothing for too long. Launches on the view model's scope and writes into its state.
 *
 * The view model's loops decide when to look; event handling and sending report progress.
 */
internal class ChatRunWatch(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val streamCache: ChatStreamCache,
    private val turnEnd: ChatTurnEnd,
    private val now: () -> Long,
    /** Whether a Claude subagent is shown inline, drawn from the parent's parts under the parent's id. */
    private val isInlineSubagent: () -> Boolean,
    /** Re-reads a session's open questions. */
    private val refreshPendingQuestions: (sessionId: String) -> Unit,
    /** Bubbles of a session's prompts the runtime has not recorded yet; see [ChatUndeliveredPrompts]. */
    private val unrecordedPromptIds: (sessionId: String) -> Set<String> = { emptySet() },
) {
    // The fields below are read and written only from the main thread: every writer is either a
    // coroutine on [scope] (the view model's, main-dispatched) or a UI callback, and [checkForStall]
    // is called from the watchdog and from the card's button, both of which are on it too.

    /** When the running turn last produced something the chat could see. */
    private var lastProgressAt: Long = now()

    /** Guards against a slow probe being started again by the next watchdog tick. */
    private var stallCheckRunning = false

    /** When the runtime was last asked about a quiet run, so the watchdog can space its probes. */
    private var lastStallProbeAt: Long = 0L

    /** Last failure reported by the event stream, or null while it is healthy. */
    var streamError: String? = null

    /** When the running chat's transcript was last re-read because nothing had arrived live. */
    private var lastCatchUpAt: Long = 0L

    /** When anything last came down the event stream, for any chat: proof the stream is alive. */
    private var lastStreamEventAt: Long = now()

    /** Grows while catch-ups find the stream still silent, so a long quiet tool run is not re-read every few seconds. */
    private var catchUpIntervalMs: Long = CATCH_UP_INTERVAL_MS
    private var resyncJob: Job? = null
    private var leftScreenAt: Long? = null

    /** Notes that something came down the event stream, for any chat. */
    fun noteStreamEvent() {
        lastStreamEventAt = now()
    }

    /** Notes the app going off screen, and re-reads the open chat when it comes back after a while. */
    fun onVisibilityChanged(onScreen: Boolean) {
        if (!onScreen) {
            leftScreenAt = now()
            return
        }
        // A short glance away misses nothing a healthy stream would not deliver.
        val awayFor = leftScreenAt?.let { now() - it } ?: 0L
        leftScreenAt = null
        if (awayFor >= RESYNC_AFTER_AWAY_MS) resyncOpenChat()
    }

    /**
     * Re-reads the open chat's transcript and open questions, keeping what is still streaming in.
     * What opening the chat from the drawer does, without clearing the screen first: used when the
     * stream reconnects, when the app comes back on screen, and when a running chat has heard
     * nothing live for a while.
     */
    fun resyncOpenChat() {
        val session = uiState.value.sessionId ?: return
        val currentBackend = backend ?: return
        // A Claude subagent shown inline is drawn from the parent's parts under the parent's id:
        // reloading the parent's transcript here would replace the subagent view with it.
        if (isInlineSubagent()) return
        lastCatchUpAt = now()
        val generation = streamCache.nextTranscript()
        resyncJob?.cancel()
        resyncJob =
            scope.launch {
                runCatching { currentBackend.listMessages(session) }
                    .onSuccess { messages ->
                        // Superseded by a session switch, a newer read or the turn's own final reload.
                        if (uiState.value.sessionId != session || generation != streamCache.transcriptGeneration) return@onSuccess
                        applyResync(session, messages)
                    }
            }
        refreshPendingQuestions(session)
    }

    private fun applyResync(
        session: String,
        messages: List<OpenCodeMessage>,
    ) {
        val live = streamCache.streamedIds
        val reloaded = messages.mapNotNull(streamCache::toUiMessage)
        // Whether the transcript has caught up with the prompt on screen, rather than ending on the
        // previous turn while a prompt just sent is still on its way.
        val latestPrompt = uiState.value.messages.lastOrNull { it.isUser }?.text
        val hasLatestPrompt = latestPrompt != null && reloaded.lastOrNull { it.isUser }?.text == latestPrompt
        val retainUserIds = unrecordedPromptIds(session)
        val shownBefore = uiState.value.messages
        uiState.update { state ->
            val onScreen = state.messages.associateBy { it.id }
            val merged =
                mergeReloadedMessages(
                    reloaded,
                    state.messages,
                    retainIds = live,
                    retainUserIds = retainUserIds,
                    retainMissingAssistant = true,
                )
                    .map { message ->
                        val streamed = onScreen[message.id]?.takeIf { message.id in live }
                        if (streamed == null) message else fresherReply(streamed, message, streamCache.partsBegunMidway(message.id))
                    }
            state.copy(messages = merged)
        }
        noteRefreshedOutput(shownBefore, uiState.value.messages)
        if (!uiState.value.isRunning) return
        // The stream cache now matches the screen, so the next delta extends what is shown.
        streamCache.adoptTranscript(uiState.value.messages, running = true, unrecorded = retainUserIds)
        // A turn that ended while the stream was silent sent its idle into the void. Only trusted
        // once the stream has been quiet a while: between two steps of a live turn the newest
        // message is briefly complete too.
        // A reply the runtime marks in flight is still being written, whatever it looks like.
        val newest = messages.lastOrNull()?.info
        val answered = hasLatestPrompt && newest?.role == "assistant" && !newest.inFlight
        if (answered && inspectRun(messages).turnCompleted && now() - lastStreamEventAt >= CATCH_UP_QUIET_MS) {
            turnEnd.settleIdle(session)
        }
    }

    /**
     * While a turn runs and nothing has arrived live for [CATCH_UP_QUIET_MS] - or the event stream
     * is down - the transcript is re-read every [CATCH_UP_INTERVAL_MS], so the reply still appears
     * when the live stream does not deliver it. A healthy stream never triggers this: every event
     * counts as progress.
     */
    fun maybeCatchUp() {
        val state = uiState.value
        if (!state.isRunning || state.sessionId == null) return
        val quiet = now() - lastProgressAt >= CATCH_UP_QUIET_MS && now() - lastStreamEventAt >= CATCH_UP_QUIET_MS
        if (!quiet && streamError == null) return
        if (now() - lastCatchUpAt < catchUpIntervalMs) return
        catchUpIntervalMs = (catchUpIntervalMs * 2).coerceAtMost(CATCH_UP_MAX_INTERVAL_MS)
        resyncOpenChat()
    }

    /**
     * Notes that the running turn produced something, which resets the stall clock and takes down
     * a warning the chat may already be showing.
     */
    fun recordProgress() {
        lastProgressAt = now()
        catchUpIntervalMs = CATCH_UP_INTERVAL_MS
        if (uiState.value.stall != null) uiState.update { it.copy(stall = null) }
    }

    /** How long the running turn has produced nothing the chat could see. */
    fun quietForMs(): Long = (now() - lastProgressAt).coerceAtLeast(0L)

    /**
     * Records progress when a transcript read shows the agent's output that [shown] lacked.
     * Reconnecting can reveal output before the stream does; content is compared, not metadata such
     * as streaming flags, so the stall and quiet clocks agree. Messages in [idsBeforeSend] were on
     * screen before the turn began and are not its output.
     */
    fun noteRefreshedOutput(
        shown: List<ChatMessage>,
        refreshed: List<ChatMessage>,
        idsBeforeSend: Set<String> = emptySet(),
    ) {
        if (!uiState.value.isRunning || refreshed == shown) return
        val previous = shown.associateBy { it.id }
        val hasOutput =
            refreshed.any { message ->
                val old = previous[message.id]
                !message.isUser && message.id !in idsBeforeSend &&
                    (old == null || message.parts != old.parts || message.attachments != old.attachments)
            }
        if (hasOutput) recordProgress()
    }

    /** The watchdog's tick: probes a quiet run, spacing the probes once a warning is already up. */
    fun watchForStall() {
        // The wait between probes is applied here rather than to the delay
        // itself, so a run that recovers and goes quiet again is measured on
        // the short interval immediately instead of finishing out a long sleep
        // that started while the warning was still up.
        val waited = now() - lastStallProbeAt
        if (uiState.value.stall != null && waited < STALL_RECHECK_INTERVAL_MS) return
        checkForStall()
    }

    /**
     * Asks the runtime what became of a turn that has produced nothing for [STALL_THRESHOLD_MS].
     *
     * A run that dies in the background looks exactly like one that is thinking hard — same
     * spinner, same stop button, no message either way — and that is the whole problem this
     * answers. The verdict either settles the turn (it finished unheard, or it failed) or is
     * published as [ChatUiState.stall] for the chat to show, along with what the runtime blames
     * it on.
     */
    fun checkForStall() {
        val currentBackend = backend ?: return
        val state = uiState.value
        val sessionId = state.sessionId ?: return
        if (!state.isRunning || stallCheckRunning) return
        val silentFor = now() - lastProgressAt
        if (silentFor < STALL_THRESHOLD_MS) return
        stallCheckRunning = true
        lastStallProbeAt = now()
        scope.launch {
            try {
                diagnoseSilentRun(currentBackend, sessionId, silentFor)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // Nothing here is worth crashing the app over: this coroutine has no handler above
                // it, and a feature whose whole job is to report that something went wrong is the
                // last thing that should take the chat down when it does. Any verdict already on
                // screen is left alone — it is still the best answer anyone has — and the next tick
                // tries again.
            } finally {
                stallCheckRunning = false
            }
        }
    }

    private suspend fun diagnoseSilentRun(
        currentBackend: OpenCodeBackend,
        sessionId: String,
        silentFor: Long,
    ) {
        val health = runCatching { currentBackend.health() }
        val transcript = runCatching { currentBackend.listMessages(sessionId) }
        // Probing is not instant. Anything it learned about a turn that has ended in the meantime,
        // about a chat the user has since left, or about a run that came back to life while the
        // probe was in flight, is no longer this chat's business.
        val state = uiState.value
        if (state.sessionId != sessionId || !state.isRunning) return
        if (now() - lastProgressAt < STALL_THRESHOLD_MS) return
        val diagnosis =
            diagnoseStall(
                StallEvidence(
                    silentForMillis = silentFor,
                    runtimeReachable = health.getOrNull()?.healthy == true,
                    runtimeError = health.exceptionOrNull()?.safeMessage(),
                    streamConnected = streamError == null,
                    streamError = streamError,
                    awaitingPermission = state.permissions.isNotEmpty(),
                    awaitingQuestion = state.pendingQuestions.isNotEmpty(),
                    retry = state.retry,
                    transcript = transcript.map(::inspectRun).getOrDefault(RunSignals()),
                ),
            )
        when (diagnosis.reason) {
            // The turn is over and the app simply never heard about it; settle it the way the idle
            // that went missing would have.
            StallReason.COMPLETION_MISSED -> turnEnd.settleIdle(sessionId)
            StallReason.PROVIDER_ERROR -> {
                uiState.update {
                    it.copy(isRunning = false, isThinking = false, stall = null, error = diagnosis.detail)
                }
                turnEnd.refreshMessages(sessionId)
            }
            else -> {
                val previous = uiState.value.stall?.reason
                uiState.update { it.copy(stall = diagnosis) }
                // A question the app never received blocks the turn for good. Fetching the open
                // ones puts the card back, so answering it can get the run moving again. Only worth
                // doing when the verdict is new: re-probing an unchanged one just costs requests.
                if (diagnosis.reason == StallReason.NO_OUTPUT && previous != StallReason.NO_OUTPUT) {
                    refreshPendingQuestions(sessionId)
                }
            }
        }
    }
}
