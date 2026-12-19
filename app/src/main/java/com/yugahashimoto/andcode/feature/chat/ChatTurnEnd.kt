package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * How long after a settle a second idle for the same session is treated as the HTTP runtime's
 * duplicated run-end emission (status:idle + deprecated idle, one burst) rather than a new run
 * ending. Far below anything a real dispatched turn can complete in; the poll loop and stall
 * watchdog cover the pathological case. Read from the injectable [ChatViewModel] clock so tests
 * on virtual time see a genuinely later idle as later.
 */
private const val DUPLICATE_IDLE_WINDOW_MILLIS = 750L

/**
 * How [ChatViewModel] ends a turn when the runtime reports its chat idle: which idles count, settling
 * the chat when one does, and re-reading the transcript after. Launches on the view model's scope and
 * writes into its state.
 *
 * The view model decides which events reach here; sending decides when an interrupt opens the window.
 */
internal class ChatTurnEnd(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val streamCache: ChatStreamCache,
    private val now: () -> Long,
    /** Refreshes the context meter for the session that just settled. */
    private val refreshContextUsage: (sessionId: String) -> Unit,
    /** Runs once a turn has settled: the session list is refreshed, and the next held prompt goes out. */
    private val onSettled: () -> Unit,
    /** Bubbles of a session's prompts the runtime has not recorded yet; see [ChatUndeliveredPrompts]. */
    private val unrecordedPromptIds: (sessionId: String) -> Set<String> = { emptySet() },
) {
    /**
     * Sessions whose idles currently belong to a run this chat interrupted rather than to the prompt
     * sent in its place.
     *
     * OpenCode reports one cancelled run as both `session.status: idle` and the deprecated
     * `session.idle`, so counting idles would not do; the window instead stays open until the
     * replacement run reports itself busy, and is closed by [closeInterruptWindow] if that turn ends
     * without ever getting there.
     */
    private val pendingInterrupts = mutableSetOf<String>()

    /**
     * The HTTP runtime ends every run with BOTH `session.status: idle` and the deprecated
     * `session.idle`, back to back in one event burst; the CLI bridges emit only the latter.
     * Two full settles for one run end double-drained the queue (firing two prompts per turn
     * end and killing the first), so an idle for the same session inside this window of the
     * last settle is treated as the echo it is. The window is far below anything a genuinely
     * distinct second run can achieve - dispatch plus model round-trip - and the poll loop
     * recovers the pathological case anyway.
     */
    private var lastIdleSettledSessionId: String? = null
    private var lastIdleSettledAtMillis = 0L

    /** Treats [sessionId]'s idles as the cancelled run's until the replacement run reports busy. */
    fun openInterruptWindow(sessionId: String) {
        pendingInterrupts += sessionId
    }

    /**
     * Stops treating [sessionId]'s idles as leftovers of an interrupted run, so a turn that ends
     * without the replacement run ever reporting busy cannot leave idles ignored for good.
     */
    fun closeInterruptWindow(sessionId: String) {
        pendingInterrupts -= sessionId
    }

    /** Whether [sessionId]'s idles belong to a run this chat interrupted, not to the one after it. */
    fun isInterrupting(sessionId: String): Boolean = sessionId in pendingInterrupts

    /** Forgets the interrupts in flight: they belong to the chat being left. */
    fun forgetInterrupts() = pendingInterrupts.clear()

    /** Forgets the last settle, so the next chat's first idle is never taken for its echo. */
    fun forgetLastSettle() {
        lastIdleSettledSessionId = null
    }

    fun settleIdle(sessionId: String) {
        // An idle answering an interrupt belongs to the run that was just cancelled, not to the
        // prompt sent in its place; acting on it would park the composer on the send button and
        // drain another queued prompt over a turn that is only starting.
        if (sessionId in pendingInterrupts) return
        // The HTTP runtime reports one run end as BOTH session.status:idle and the deprecated
        // session.idle, milliseconds apart. The second pass through here settled the turn the
        // first pass's queue-drain had just started (isRunning flipped off mid-run, the stream
        // cache wiped) and drained a SECOND prompt over it - so an idle echoing a settle that
        // just happened for this session is ignored. See [lastIdleSettledAtMillis]. The injected
        // [now] clock keeps the window testable: a genuinely distinct second run end advances it
        // by the whole turn, far past the window.
        val nowMillis = now()
        if (sessionId == lastIdleSettledSessionId &&
            nowMillis - lastIdleSettledAtMillis < DUPLICATE_IDLE_WINDOW_MILLIS
        ) {
            return
        }
        lastIdleSettledSessionId = sessionId
        lastIdleSettledAtMillis = nowMillis
        val retainedIds = settleStreaming()
        refreshContextUsage(sessionId)
        refreshMessages(sessionId, retainedIds)
        onSettled()
    }

    /**
     * After the on-device runtime restarted under [sessionId]'s turn: the turn is over, and its
     * transcript is read without respawning the process, which would replay its stale running tools.
     */
    fun settleAfterRestart(sessionId: String) {
        refreshMessages(sessionId, settleStreaming(), afterRestart = true)
    }

    /** Ends the streaming state; returns the streamed bubbles a reload must keep. */
    private fun settleStreaming(): Set<String> {
        // Captured before the stream cache is cleared: a bubble this client streamed that the
        // transcript still does not carry (an interrupted turn some runtimes never persist) must
        // survive the reload below, not vanish with the cache.
        val retainedIds = streamCache.streamedIds
        streamCache.clearStreamed()
        streamCache.nextTranscript()
        uiState.update { state ->
            state.copy(
                messages =
                    state.messages.map { message ->
                        if (message.isStreaming) message.copy(isStreaming = false) else message
                    },
                isRunning = false,
                isThinking = false,
            )
        }
        return retainedIds
    }

    fun refreshMessages(
        sessionId: String,
        retainIds: Set<String> = emptySet(),
        afterRestart: Boolean = false,
    ) {
        val currentBackend = backend ?: return
        // A settle for chat A can still be fetching when the user opens chat B; the merge below
        // would otherwise overwrite B's transcript with A's bubbles.
        val generation = uiState.value.chatGeneration
        // Snapshotted before the fetch: a prompt sent into the turn that just ended may still be
        // waiting to be recorded, and must not vanish from the screen until it is.
        val retainUserIds = unrecordedPromptIds(sessionId)
        scope.launch {
            runCatching {
                val server =
                    if (afterRestart && currentBackend is RuntimeTarget) {
                        currentBackend.listMessagesForScan(sessionId).orEmpty()
                    } else {
                        currentBackend.listMessages(sessionId)
                    }
                streamCache.converted(server)
            }.onSuccess { read ->
                if (uiState.value.chatGeneration != generation) return@onSuccess
                val reloaded = streamCache.shown(read)
                uiState.update { state ->
                    if (state.sessionId != sessionId) return@update state
                    val uiMessages =
                        mergeReloadedMessages(
                            reloaded,
                            state.messages,
                            retainIds = retainIds,
                            retainUserIds = retainUserIds,
                            retainMissingAssistant = true,
                        )
                    if (uiMessages.isNotEmpty()) state.copy(messages = uiMessages) else state
                }
            }
        }
    }
}
