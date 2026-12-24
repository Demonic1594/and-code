package com.yugahashimoto.andcode.feature.chat

import android.graphics.Bitmap
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

internal const val RESPONSE_POLL_INTERVAL_MS = 3000L

/**
 * Post-send poll cadence while the runtime's event stream is healthy and reports idle on its own
 * ([com.yugahashimoto.andcode.runtime.RuntimeCapabilities.reliableIdleEvents]). The poll is then
 * only a heartbeat against a lost `session.idle`, not the turn's completion path, so a slow read
 * beats re-fetching the whole transcript — base64 attachments included — every 3 seconds of a
 * stream that already carries every update. Any stream failure ([ChatRunWatch.streamError]) or a
 * runtime without the capability drops back to [RESPONSE_POLL_INTERVAL_MS] immediately, including
 * mid-turn.
 */
internal const val STREAM_HEALTHY_POLL_INTERVAL_MS = 30_000L

internal const val RESPONSE_POLL_TIMEOUT_MS = 120_000L

/**
 * A turn [ChatViewModel] has just sent, a message or a command, from the moment it goes out to its
 * end: it takes the composer's poll, stops the turn it replaces, shows the title the runtime gave a
 * new chat, follows the turn until it ends, and ends the running state when the send failed. Writes
 * into the view model's state; the view model sends, and calls in at the same points as before.
 */
internal class ChatSentTurn(
    private val uiState: MutableStateFlow<ChatUiState>,
    private val streamCache: ChatStreamCache,
    private val turnEnd: ChatTurnEnd,
    private val runWatch: ChatRunWatch,
    /** Refreshes the context meter once the turn's final message is persisted. */
    private val refreshContextUsage: (sessionId: String) -> Unit,
    /** Sends the next held prompt once the poll, rather than an idle, settled the turn. */
    private val drainHeldPrompts: () -> Unit,
    private val onSessionAborted: (String) -> Unit,
    private val onSessionCreated: () -> Unit,
    private val reportError: (Throwable) -> Unit,
    /** Bubbles of a session's prompts the runtime has not recorded yet; see [ChatUndeliveredPrompts]. */
    private val unrecordedPromptIds: (sessionId: String) -> Set<String> = { emptySet() },
) {
    /**
     * Bumped every time this chat dispatches a turn (send, slash command, drained queue entry).
     * A poll loop from an earlier turn compares its captured value to decide whether it still
     * owns the composer: without it, turn 1's poller could wake after a queued prompt replaced
     * the run and settle the NEW turn mid-flight (its `turnFinished` check passes against turn
     * 1's own reply), clearing the stream cache and flipping isRunning off while tokens are
     * still arriving.
     */
    private var runGeneration: Long = 0L

    /**
     * Starts the turn being sent, once the chat shows it running, and returns the generation that
     * [followTurn] checks it still owns the composer's poll by.
     */
    fun startTurn(): Long {
        // A turn that replaces or queues behind a running one leaves isRunning true, so the stall
        // clock has to be restarted here rather than only on the idle-to-running transition.
        runWatch.recordProgress()
        // This turn now owns the composer's poll; see [runGeneration].
        runGeneration += 1L
        return runGeneration
    }

    /** Whether the turn [startTurn] returned [generation] for is still the last one sent. */
    fun isLatest(generation: Long): Boolean = runGeneration == generation

    /**
     * Shows the title the runtime gave the session once the prompt has gone out: OpenCode names a
     * new chat from its first prompt.
     */
    suspend fun refreshTitleAfterSend(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
    ) {
        runCatching { currentBackend.session(targetSessionId).title }
            .onSuccess { title ->
                if (title.isNotBlank() && uiState.value.sessionId == targetSessionId && title != uiState.value.sessionTitle) {
                    uiState.update { it.copy(sessionTitle = title) }
                    // Local runtimes like Claude Code derive the stand-in title from the
                    // first prompt inside sendMessage, after the createSession refresh
                    // (adoptNewSession, in the caller) already populated the drawer with
                    // the default name.
                    onSessionCreated()
                }
            }
    }

    /**
     * Follows a turn just sent to [targetSessionId], a message or a command, until it ends, the poll
     * times out, or the chat or the turn is no longer the one on screen.
     *
     * The stream and its idle usually end a turn; this polls the transcript beside them, for
     * runtimes that deliver the final message but drop the idle, and settles the turn itself once
     * the reply is complete. [previewsByFilename] puts back the in-memory previews of the images the
     * prompt carried, which a reload would otherwise drop.
     */
    suspend fun followTurn(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        runGenerationAtSend: Long,
        previewsByFilename: Map<String, Bitmap> = emptyMap(),
    ) {
        var sessionCompleted = false

        // Every update below is guarded on the chat still being on screen: if the user
        // switches to another session, this poll must not keep overwriting its transcript
        // or clearing its running state with data that belongs to the old one.
        fun isStillActive() = uiState.value.sessionId == targetSessionId

        // ...and on this turn still owning the composer: a queued prompt drained by the
        // idle handler starts the next turn on the same session synchronously, and
        // without the generation check this poller would wake into THAT turn, see turn
        // 1's completed reply pass `turnFinished`, and settle the new run mid-flight.
        fun stillOwnsRun() = isLatest(runGenerationAtSend)
        val trustsIdleEvents =
            (currentBackend as? RuntimeTarget)?.capabilities?.reliableIdleEvents == true
        val pollFinished =
            withTimeoutOrNull(RESPONSE_POLL_TIMEOUT_MS) {
                while (isStillActive() && stillOwnsRun() && uiState.value.isRunning) {
                    delay(
                        if (runWatch.streamError == null && trustsIdleEvents) {
                            STREAM_HEALTHY_POLL_INTERVAL_MS
                        } else {
                            RESPONSE_POLL_INTERVAL_MS
                        },
                    )
                    // The turn can end while this slept; the idle handler owns the
                    // transcript then. Another fetch here would merge against a stream
                    // cache it has already cleared and drop what only this client has.
                    if (!isStillActive() || !stillOwnsRun() || !uiState.value.isRunning) return@withTimeoutOrNull
                    if (pollTurn(currentBackend, targetSessionId, messageIdsBeforeSend, previewsByFilename)) sessionCompleted = true
                }
            }
        turnEnd.closeInterruptWindow(targetSessionId)
        // Some runtimes deliver the final message but drop session.idle. Do not
        // leave the UI in the running state when the bounded fallback poll ends.
        if (isStillActive() && stillOwnsRun() && (sessionCompleted || pollFinished == null)) {
            settleFromTranscript(currentBackend, targetSessionId, messageIdsBeforeSend, previewsByFilename, sessionCompleted) {
                isStillActive() && stillOwnsRun()
            }
        }
    }

    /**
     * One poll of [followTurn] while its turn runs: shows the transcript as it stands, and once the
     * turn's reply is complete ends the run on screen and returns true.
     */
    private suspend fun pollTurn(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        previewsByFilename: Map<String, Bitmap>,
    ): Boolean {
        var finished = false
        // Snapshotted before the fetch: the idle can clear the stream cache
        // while it is in flight, and merging against an empty live view would
        // drop what only this client has.
        val retainIds = streamCache.streamedIds
        streamCache.readTranscript(currentBackend, targetSessionId)
            .onSuccess { read ->
                val serverMessages = read.server
                // Still the chat on screen: see followTurn.
                if (uiState.value.sessionId != targetSessionId) return@onSuccess
                val uiMessages =
                    mergeReloadedMessages(
                        streamCache.shown(read),
                        uiState.value.messages,
                        previewsByFilename,
                        retainIds,
                        retainUserIds = unrecordedPromptIds(targetSessionId),
                        retainMissingAssistant = true,
                    )
                if (uiMessages.isNotEmpty() && uiMessages != uiState.value.messages) {
                    runWatch.noteRefreshedOutput(uiState.value.messages, uiMessages, messageIdsBeforeSend)
                    uiState.update { it.copy(messages = uiMessages) }
                }
                // Completion is read off the transcript. A session object
                // carries no completion time — only assistant messages do — so
                // polling the session never ended the run and the composer sat
                // on the stop button until the 2 minute timeout expired.
                if (turnFinished(serverMessages, messageIdsBeforeSend)) {
                    finished = true
                    uiState.update { it.copy(isRunning = false, isThinking = false) }
                }
            }
        return finished
    }

    /**
     * The settle at the end of [followTurn]: reloads the transcript and ends the turn if its reply is
     * complete, or the poll already saw it complete ([sessionCompleted]), as long as
     * [stillCurrent] says the chat and the turn are still the ones on screen.
     */
    private suspend fun settleFromTranscript(
        currentBackend: OpenCodeBackend,
        targetSessionId: String,
        messageIdsBeforeSend: Set<String>,
        previewsByFilename: Map<String, Bitmap>,
        sessionCompleted: Boolean,
        stillCurrent: () -> Boolean,
    ) {
        streamCache.readTranscript(currentBackend, targetSessionId)
            .onSuccess { read ->
                val serverMessages = read.server
                if (!stillCurrent()) return@onSuccess
                // Settling requires a COMPLETED reply, not merely the presence of
                // one: a still-streaming assistant message made `hasResponse`
                // trivially true, so every turn longer than the poll timeout was
                // force-settled mid-run - isRunning flipped off, the stream cache
                // wiped, and the live bubble truncated to its next delta fragment.
                val turnDone = turnFinished(serverMessages, messageIdsBeforeSend)
                if (!sessionCompleted && !turnDone) return@onSuccess
                // Captured before the stream cache is cleared: the final reload must
                // keep what this client streamed that the transcript still does not
                // carry, not drop it the way it otherwise would.
                val retainedIds = streamCache.streamedIds
                streamCache.clearStreamed()
                streamCache.nextTranscript()
                val retainUserIds = unrecordedPromptIds(targetSessionId)
                uiState.update {
                    it.copy(
                        // Re-attach the in-memory previews the same way the polling loop does:
                        // the final reload otherwise drops them, and a runtime whose attachment
                        // URLs are not inlineable data URLs would lose the just-sent image the
                        // moment the send completed.
                        messages =
                            mergeReloadedMessages(
                                streamCache.shown(read),
                                it.messages,
                                previewsByFilename,
                                retainedIds,
                                retainUserIds,
                                retainMissingAssistant = true,
                            ),
                        isRunning = false,
                        isThinking = false,
                    )
                }
                // Refresh after the final assistant message is persisted. The
                // pre-send refresh only contains the previous turn's tokens.
                refreshContextUsage(targetSessionId)
                // The idle handler is the usual drainer, but this settle bypassed
                // it; without draining here, a queued prompt stranded until some
                // LATER turn happened to end with an idle event.
                drainHeldPrompts()
            }
    }

    /**
     * After a send failed: closes the turn's interrupt window once it has a session
     * ([capturedSessionId]), ends the running state if the failed turn's chat is still on screen, and
     * reports the error, unless it was a new chat with no session yet that the user has since left.
     */
    fun failSend(
        error: Throwable,
        capturedSessionId: String?,
        draftGeneration: Long,
    ) {
        capturedSessionId?.let(turnEnd::closeInterruptWindow)
        // A new chat that failed before it had a session (its worktree, its createSession) is
        // no longer on screen once the user has moved on: nothing there is about it.
        if (capturedSessionId == null && uiState.value.chatGeneration != draftGeneration) return
        if (capturedSessionId == null || uiState.value.sessionId == capturedSessionId) {
            uiState.update {
                it.copy(
                    isRunning = false,
                    isThinking = false,
                )
            }
        }
        reportError(error)
    }

    /**
     * Ends the turn in flight before the prompt that replaces it is sent.
     *
     * Sending alone is not enough on a runtime that drops a prompt arriving mid-turn (see
     * [com.yugahashimoto.andcode.runtime.RuntimeCapabilities.abortsBeforeInterrupt]): OpenCode
     * stores the message, hands it to a session runner that is already running, and never starts a
     * run for it. That is the "sent a message and nothing came back" case, and it is why stopping
     * the wedged turn by hand and then sending again worked. Aborting here does that stop
     * automatically.
     */
    suspend fun interruptRunningTurn(
        currentBackend: OpenCodeBackend,
        sessionId: String,
    ) {
        // Reported whether or not this runtime is aborted below: a runtime that instead queues the
        // prompt on the turn in flight still ends that turn with an idle of its own (Claude Code
        // emits one per `result`), and announcing it as a completed run would be announcing the turn
        // the user just replaced.
        onSessionAborted(sessionId)
        if ((currentBackend as? RuntimeTarget)?.capabilities?.abortsBeforeInterrupt != true) return
        val aborted = runCatching { currentBackend.abortSession(sessionId) }.getOrDefault(false)
        // A backend that had nothing to cancel reports no run aborted and emits no idle for one, so
        // opening the window then would only cost the replacement turn its own end-of-turn idle.
        if (!aborted) return
        turnEnd.openInterruptWindow(sessionId)
        // Settling the cancelled run's bubble is normally the idle's job, and that idle is about to
        // be skipped, so it is done here instead rather than leaving it spinning over work that has
        // already stopped.
        if (uiState.value.sessionId != sessionId) return
        uiState.update { state ->
            state.copy(
                messages = state.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it },
            )
        }
    }
}

/**
 * True once the assistant has answered this prompt and marked its reply finished.
 *
 * The newest message being a completed assistant turn is the signal every runtime reports;
 * requiring a reply that did not exist before the prompt keeps the previous turn's completion
 * from ending the new one instantly.
 *
 * A provider failure recorded on the reply ends the turn too. OpenCode persists a dropped
 * provider stream (ECONNRESET and friends) as `info.error` and often never stamps
 * `time.completed` on it, so waiting for the timestamp left the failed turn's red card in the
 * transcript under a spinner that only the two-minute fallback timeout cleared.
 */
internal fun turnFinished(
    messages: List<OpenCodeMessage>,
    messageIdsBeforeSend: Set<String>,
): Boolean {
    val newest = messages.lastOrNull()?.info ?: return false
    // A runtime that marks the reply in flight says it is still being written: the poll ran out,
    // not the turn.
    if (newest.role == "user" || newest.inFlight) return false
    val answeredThisPrompt =
        messages.any { it.info.role != "user" && it.info.id !in messageIdsBeforeSend }
    // A completed timestamp next to a tool call still in flight is not the end of the turn.
    val completed = newest.time.completed != null && !inspectRun(messages).hasRunningTool
    return answeredThisPrompt && (newest.error != null || completed)
}
