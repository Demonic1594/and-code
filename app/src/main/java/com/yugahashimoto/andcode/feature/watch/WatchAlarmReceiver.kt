package com.yugahashimoto.andcode.feature.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.yugahashimoto.andcode.AndCodeApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one round of watch checks when the idle alarm fires, while AndCode is in the background and
 * no agent is working. goAsync() keeps the process up for a few seconds only, so the round is cut
 * off after [ROUND_TIMEOUT_MILLIS]; what did not get checked is checked on the next round.
 */
class WatchAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != AgentWatches.ACTION_CHECK_WATCHES) return
        val app = context.applicationContext as? AndCodeApplication ?: return
        val pending = goAsync()
        scope.launch {
            try {
                withTimeoutOrNull(ROUND_TIMEOUT_MILLIS) { app.agentWatches.runRound() }
            } catch (error: Exception) {
                Log.w(TAG, "Watch round failed", error)
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {
        private const val TAG = "WatchAlarm"
        private const val ROUND_TIMEOUT_MILLIS = 25_000L
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
