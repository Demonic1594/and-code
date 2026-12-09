package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.util.safeMessage
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal const val TRANSIENT_RECOVERY_DELAY_MS = 5000L
internal const val TRANSIENT_RECOVERY_RETRY_DELAY_MS = 3000L
private const val TRANSIENT_RECOVERY_MAX_BACKOFF_MS = 30_000L
private const val TRANSIENT_RECOVERY_MAX_ATTEMPTS = 20

/**
 * Errors and transient recovery for [ChatViewModel]: an error shows on the chat, and one that reads
 * as a lost connection starts probing the runtime until it is reachable again, then re-syncs the
 * transcript through [restoreConnection], which stays in the view model with the stream cache it
 * clears. Launches on the view model's scope and writes into its state.
 */
internal class ChatTransientRecovery(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    /**
     * Re-syncs the transcript after the runtime is healthy again. Returns false when the transcript
     * is not reachable yet, in which case the reconnecting card is left up and recovery retries.
     */
    private val restoreConnection: suspend (OpenCodeBackend) -> Boolean,
) {
    private var recoveringTransiently = false

    fun reportError(throwable: Throwable) {
        uiState.update { it.copy(error = throwable.safeMessage("OpenCode operation failed")) }
        if (classifyChatError(throwable) == ChatErrorKind.TRANSIENT_CONNECTION) {
            scheduleTransientRecovery()
        }
    }

    fun reportError(message: String?) {
        uiState.update { it.copy(error = message) }
        if (classifyChatError(message) == ChatErrorKind.TRANSIENT_CONNECTION) {
            scheduleTransientRecovery()
        }
    }

    /**
     * Keeps probing the runtime until it is reachable again. The previous implementation ran a
     * single health check five seconds after the failure and then stopped, so a runtime that came
     * back any later was never noticed: the "reconnecting" card stayed up forever even though no
     * reconnection was happening.
     */
    fun scheduleTransientRecovery() {
        if (recoveringTransiently) return
        recoveringTransiently = true
        scope.launch {
            try {
                delay(TRANSIENT_RECOVERY_DELAY_MS)
                val currentBackend = backend ?: return@launch
                if (!stillDisconnected()) return@launch
                var backoffMs = TRANSIENT_RECOVERY_RETRY_DELAY_MS
                repeat(TRANSIENT_RECOVERY_MAX_ATTEMPTS) {
                    val recovered =
                        runCatching { currentBackend.health() }.getOrNull()?.healthy == true &&
                            restoreConnection(currentBackend)
                    if (recovered) return@launch
                    // A successful stream reconnect (ServerConnected), a fresh send, or a non
                    // transient error superseding the failure all mean the recovery is over.
                    if (!stillDisconnected()) return@launch
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(TRANSIENT_RECOVERY_MAX_BACKOFF_MS)
                }
            } finally {
                recoveringTransiently = false
            }
        }
    }

    /**
     * True while the chat is still reporting the transient disconnect that triggered recovery.
     *
     * [ChatUiState.isConnected] is deliberately not consulted: it is a sticky "has ever connected"
     * flag that stays true after a mid-run send failure, so keying on it would stop recovery before
     * the runtime is actually reachable again.
     */
    private fun stillDisconnected(): Boolean {
        val error = uiState.value.error ?: return false
        return classifyChatError(error) == ChatErrorKind.TRANSIENT_CONNECTION
    }
}
