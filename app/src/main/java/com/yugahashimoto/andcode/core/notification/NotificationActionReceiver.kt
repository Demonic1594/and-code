package com.yugahashimoto.andcode.core.notification

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.RemoteInput
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.followUpPrompt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Answers the run notifications' own buttons: Stop on the live notification, and Reply on a
 * "finished" or "failed" notice, which sends the typed text to that chat as its next message
 * without opening the app - the way messaging apps reply from the shade. A question notice's option
 * buttons and Answer field answer the agent's question the same way ([QuestionShadeAnswer]).
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent?,
    ) {
        val sessionId = intent?.getStringExtra(RuntimeNotificationHelper.EXTRA_SESSION_ID) ?: return
        val runtimeId = intent.getStringExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID)
        val app = context.applicationContext as? AndCodeApplication ?: return
        when (intent.action) {
            ACTION_ANSWER_QUESTION -> answerQuestion(app, intent, runtimeId)
            ACTION_STOP -> {
                // As the chat's own Stop does: the app stops treating the chat as running whatever
                // the runtime answers, so a runtime with nothing left to stop cannot leave the live
                // notification stuck.
                app.activityRepository.markSessionAborted(sessionId)
                app.notifications.cancelStalled(sessionId)
                run(app, runtimeId, "stop $sessionId") { backend -> backend.abortSession(sessionId) }
            }
            ACTION_REPLY -> {
                val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
                // A Reply left on a notification posted before the app lock was turned on would send
                // past it. Stop stays: it only ends a run, which is the safe direction.
                if (app.preferences.state.value.biometricLockEnabled) {
                    app.notifications.cancel(notificationId)
                    return
                }
                val text =
                    RemoteInput.getResultsFromIntent(intent)
                        ?.getCharSequence(KEY_REPLY)
                        ?.toString()
                        ?.trim()
                        .orEmpty()
                if (text.isEmpty()) {
                    // Leaving it would keep the system's "sending" spinner on the notice.
                    app.notifications.cancel(notificationId)
                    return
                }
                var sent = false
                run(
                    app,
                    runtimeId,
                    "reply $sessionId",
                    // A timeout that fires after the message went out is not a failed reply;
                    // offering Reply again would only send it twice.
                    onFailure = { if (!sent) app.notifications.notifyReplyFailed(sessionId, notificationId, runtimeId) },
                ) { backend ->
                    backend.sendMessage(sessionId, followUpPrompt(backend, sessionId, text))
                    sent = true
                    app.activityRepository.markSessionRunning(sessionId)
                    // The live notification takes over from here; the answered notice goes.
                    app.notifications.cancel(notificationId)
                }
            }
        }
    }

    private fun answerQuestion(
        app: AndCodeApplication,
        intent: Intent,
        runtimeId: String?,
    ) {
        val request =
            intent.getStringExtra(EXTRA_QUESTION)
                ?.let { encoded -> runCatching { questionJson.decodeFromString(QuestionRequest.serializer(), encoded) }.getOrNull() }
        val prompt = request?.let(QuestionShadeAnswer::answerablePrompt)
        if (request == null || prompt == null || runtimeId == null) return
        // Buttons left on a notification posted before the app lock was turned on would answer past
        // it. The question still waits in the app, behind the lock.
        if (app.preferences.state.value.biometricLockEnabled) {
            app.notifications.cancelQuestion(request.id)
            return
        }
        val chatTitle = intent.getStringExtra(EXTRA_CHAT_TITLE)
        val typed =
            RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_REPLY)
                ?.toString()
                .orEmpty()
        val answer = intent.getStringExtra(EXTRA_QUESTION_ANSWER) ?: QuestionShadeAnswer.resolveTyped(prompt, typed)
        when {
            answer == null -> {
                // Posting it again also clears the system's "sending" spinner from the Answer field.
                val failure = if (typed.isNotBlank()) QuestionAnswerFailure.NOT_AN_OPTION else null
                app.notifications.notifyQuestion(request, chatTitle, runtimeId, failure)
            }
            // A second tap while the first answer is on its way, or after it was taken, would only be
            // refused and put a "couldn't send" notice back for a question already answered.
            !answeredQuestions.add(request.id) -> Unit
            else -> sendAnswer(app, request, answer, chatTitle, runtimeId)
        }
    }

    private fun sendAnswer(
        app: AndCodeApplication,
        request: QuestionRequest,
        answer: String,
        chatTitle: String?,
        runtimeId: String,
    ) {
        var accepted = false
        run(
            app,
            runtimeId,
            "answer question ${request.id}",
            // A timeout after the runtime took the answer is not a failure; asking again would only
            // answer twice.
            onFailure = {
                if (!accepted) {
                    answeredQuestions.remove(request.id)
                    app.notifications.notifyQuestion(request, chatTitle, runtimeId, QuestionAnswerFailure.NOT_SENT)
                }
            },
        ) { backend ->
            // The question routes are scoped to the instance that asked; the event that carried the
            // question says which, and the session itself is the fallback, as in the chat's card.
            val directory =
                request.directory
                    ?: runCatching { backend.session(request.sessionId).directory }.getOrNull()?.takeIf(String::isNotBlank)
            accepted = backend.answerQuestion(request.id, listOf(listOf(answer)), directory)
            check(accepted) { "The runtime did not take the answer" }
            app.notifications.cancelQuestion(request.id)
            // Takes the card off the open chat.
            app.activityRepository.resolveQuestion(request.id)
        }
    }

    private fun run(
        app: AndCodeApplication,
        runtimeId: String?,
        what: String,
        onFailure: () -> Unit = {},
        block: suspend (OpenCodeBackend) -> Unit,
    ) {
        val pending = goAsync()
        scope.launch {
            try {
                runCatching {
                    // goAsync() only keeps the process alive briefly, so a hung request must not
                    // outlive it; an exception escaping here would kill the process.
                    withTimeout(TIMEOUT_MS) {
                        val backend =
                            runtimeId
                                ?.let(app.runtimeRegistry::target)
                                ?: app.runtimeRegistry.selected.value
                                ?: error("No runtime is selected")
                        block(backend)
                    }
                }.onFailure { error ->
                    Log.w(TAG, "Notification action failed: $what", error)
                    runCatching(onFailure)
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    companion object {
        private const val TAG = "NotificationAction"
        private const val TIMEOUT_MS = 8_000L
        const val ACTION_STOP = "com.yugahashimoto.andcode.STOP_RUN"
        const val ACTION_REPLY = "com.yugahashimoto.andcode.REPLY"
        const val KEY_REPLY = "reply_text"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val ACTION_ANSWER_QUESTION = "com.yugahashimoto.andcode.ANSWER_QUESTION"
        private const val EXTRA_QUESTION = "question"
        private const val EXTRA_QUESTION_ANSWER = "question_answer"
        private const val EXTRA_CHAT_TITLE = "chat_title"

        private val questionJson = Json { ignoreUnknownKeys = true }

        /** Questions answered from the shade, or being answered, in this process. */
        private val answeredQuestions: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private val handler = CoroutineExceptionHandler { _, error -> Log.e(TAG, "Unhandled notification action failure", error) }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)

        fun stopIntent(
            context: Context,
            sessionId: String,
            runtimeId: String?,
        ): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                ("stop:$sessionId").hashCode(),
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = ACTION_STOP
                    putExtra(RuntimeNotificationHelper.EXTRA_SESSION_ID, sessionId)
                    runtimeId?.let { putExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID, it) }
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /** Mutable on purpose: the system writes the typed reply into the intent. */
        fun replyIntent(
            context: Context,
            sessionId: String,
            runtimeId: String?,
            notificationId: Int,
        ): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                // One per notice, not per chat: a chat's "finished" and "failed" notices can be up
                // together, and a shared intent would carry whichever was posted last.
                notificationId,
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = ACTION_REPLY
                    putExtra(RuntimeNotificationHelper.EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_NOTIFICATION_ID, notificationId)
                    runtimeId?.let { putExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID, it) }
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )

        /** One option button on a question notice: tapping it gives that option as the answer. */
        fun questionOptionIntent(
            context: Context,
            request: QuestionRequest,
            runtimeId: String,
            chatTitle: String?,
            answer: String,
            requestCode: Int,
        ): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                questionIntent(context, request, runtimeId, chatTitle, "option/$requestCode")
                    .putExtra(EXTRA_QUESTION_ANSWER, answer),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /** The Answer field on a question notice. Mutable on purpose: the system writes the typed text in. */
        fun questionAnswerIntent(
            context: Context,
            request: QuestionRequest,
            runtimeId: String,
            chatTitle: String?,
            requestCode: Int,
        ): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                questionIntent(context, request, runtimeId, chatTitle, "typed"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )

        private fun questionIntent(
            context: Context,
            request: QuestionRequest,
            runtimeId: String,
            chatTitle: String?,
            kind: String,
        ): Intent =
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = ACTION_ANSWER_QUESTION
                // Pending intents that differ only in extras are one and the same to the system, so
                // each button of each question gets an address of its own.
                data = Uri.Builder().scheme("andcode").authority("question").appendPath(request.id).appendEncodedPath(kind).build()
                putExtra(RuntimeNotificationHelper.EXTRA_SESSION_ID, request.sessionId)
                putExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID, runtimeId)
                putExtra(EXTRA_QUESTION, questionJson.encodeToString(QuestionRequest.serializer(), request))
                chatTitle?.let { putExtra(EXTRA_CHAT_TITLE, it) }
            }
    }
}
