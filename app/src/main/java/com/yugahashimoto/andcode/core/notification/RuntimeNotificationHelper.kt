package com.yugahashimoto.andcode.core.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.yugahashimoto.andcode.AndCodeApplication
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.QuestionRequest
import com.yugahashimoto.andcode.core.diagnostics.StallDiagnosis
import com.yugahashimoto.andcode.core.diagnostics.explain
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.runtime.PermissionResponse

class RuntimeNotificationHelper(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    /**
     * Where every word of a notice is read: the language picked in AndCode now, not the one
     * [context] got when the process started. [context] stays for intents and system services.
     */
    private val text: Context get() = AppLanguage.current(context)

    init {
        AppNotificationChannels.ensure(
            context,
            AppNotificationChannels.APPROVALS,
            AppNotificationChannels.STATUS,
            AppNotificationChannels.LIVE_RUNS,
            AppNotificationChannels.AGENT_MESSAGES,
        )
    }

    fun notifyPermission(
        request: PermissionRequest,
        chatTitle: String?,
        runtimeId: String,
    ) {
        if (!canPostNotifications) return
        val openIntent =
            pendingActivityIntent(
                requestCode = request.id.hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_ACTIVITY to true,
                        EXTRA_TARGET_SESSION_ID to request.sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val allowOnce = permissionActionIntent(request, runtimeId, PermissionResponse.ONCE, remember = false)
        val allowAlways = permissionActionIntent(request, runtimeId, PermissionResponse.ALWAYS, remember = true)
        val reject = permissionActionIntent(request, runtimeId, PermissionResponse.REJECT, remember = false)

        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.APPROVALS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    text.getString(R.string.notification_approval_title) + " · " +
                        (chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat)),
                )
                .setContentText(request.permission)
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        buildString {
                            append(chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat))
                            append('\n')
                            append(request.permission)
                            if (request.patterns.isNotEmpty()) {
                                append('\n')
                                append(request.patterns.joinToString("\n"))
                            }
                        },
                    ),
                )
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .apply {
                    // Approving from the shade would let anyone holding the phone run a tool past
                    // the app lock; with it on, the notification only opens the (locked) app.
                    if (!appLocked()) {
                        addAction(0, text.getString(R.string.allow_once), allowOnce)
                        // Same rule as the card: never offer an "always" that cannot persist.
                        if (request.canAlwaysAllow) {
                            addAction(0, text.getString(R.string.always_allow), allowAlways)
                        }
                        addAction(0, text.getString(R.string.reject), reject)
                    }
                }
                .lockAware()
                .build()

        safeNotify(permissionNotificationId(request.id), notification)
    }

    /**
     * The agent is waiting on an answer. A question with one pick can be answered from the shade
     * ([QuestionShadeAnswer]): a button per option, a typed answer, or both. [failure] puts it back
     * after an answer from the shade did not go through, saying why, with its actions still on it.
     */
    fun notifyQuestion(
        request: QuestionRequest,
        chatTitle: String?,
        runtimeId: String,
        failure: QuestionAnswerFailure? = null,
    ) {
        if (!canPostNotifications) return
        val openIntent =
            pendingActivityIntent(
                requestCode = ("question:" + request.id).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to request.sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val prompt = request.questions.firstOrNull()?.question?.takeIf(String::isNotBlank)
        // Answering from the shade would act for whoever holds the phone, past the app lock; with
        // it on, the notification only opens the (locked) app, as approvals do.
        val shadePrompt = QuestionShadeAnswer.answerablePrompt(request)?.takeUnless { appLocked() }
        val layout = shadePrompt?.let(QuestionShadeAnswer::layout)
        val failureText =
            when (failure) {
                QuestionAnswerFailure.NOT_SENT -> text.getString(R.string.notification_question_answer_failed)
                QuestionAnswerFailure.NOT_AN_OPTION -> text.getString(R.string.notification_question_answer_not_option)
                null -> null
            }
        val notificationId = questionNotificationId(request.id)
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.APPROVALS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    text.getString(R.string.notification_question_title) + " · " +
                        (chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat)),
                )
                .setContentText(failureText ?: prompt ?: text.getString(R.string.notification_question_body))
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        buildString {
                            append(chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat))
                            if (prompt != null) {
                                append('\n')
                                append(prompt)
                            }
                            // Options with no button of their own are listed by number, the way the
                            // typed answer can name them.
                            layout?.choices?.forEachIndexed { index, label ->
                                append('\n')
                                append(index + 1)
                                append(". ")
                                append(label)
                            }
                            if (failureText != null) {
                                append("\n\n")
                                append(failureText)
                            }
                        },
                    ),
                )
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // A notice put back after a failed answer should not buzz a second time.
                .setOnlyAlertOnce(true)
                .apply {
                    layout?.buttons?.forEachIndexed { index, label ->
                        addAction(
                            0,
                            label,
                            NotificationActionReceiver.questionOptionIntent(
                                context = context,
                                request = request,
                                runtimeId = runtimeId,
                                chatTitle = chatTitle,
                                answer = label,
                                requestCode = notificationId + index + 1,
                            ),
                        )
                    }
                    if (layout?.typed == true) {
                        addAction(questionAnswerAction(request, runtimeId, chatTitle, layout, notificationId))
                    }
                }
                .lockAware()
                .build()

        safeNotify(notificationId, notification)
    }

    fun notifySessionComplete(
        sessionId: String,
        chatTitle: String?,
        runtimeId: String,
    ) {
        cancelStalled(sessionId)
        if (!canPostNotifications) return
        val intent =
            pendingActivityIntent(
                requestCode = ("complete:" + sessionId).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.STATUS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(R.string.notification_complete_title))
                .setContentText(
                    text.getString(
                        R.string.notification_complete_body,
                        chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat),
                    ),
                )
                .setContentIntent(intent)
                .addReplyUnlessLocked(sessionId, runtimeId, statusNotificationId(sessionId, "done"))
                .lockAware()
                .setAutoCancel(true)
                .build()
        safeNotify(statusNotificationId(sessionId, "done"), notification)
    }

    /**
     * Posts a message the agent sent mid-turn ([com.yugahashimoto.andcode.runtime.local.AgentMessages])
     * under the chat's title. Each new message replaces the chat's last one, so a chatty run leaves
     * one notification, not a stack; tapping it opens the chat, where every message stays in place.
     */
    fun notifyAgentMessage(
        sessionId: String,
        chatTitle: String?,
        message: String,
        runtimeId: String,
    ) {
        if (!canPostNotifications) return
        val id = statusNotificationId(sessionId, "message")
        val intent =
            pendingActivityIntent(
                requestCode = ("message:" + sessionId).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val body = message.take(MAX_AGENT_MESSAGE_CHARS)
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.AGENT_MESSAGES.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(intent)
                .lockAware()
                .setAutoCancel(true)
                .build()
        safeNotify(id, notification)
    }

    fun notifySessionError(
        sessionId: String?,
        message: String?,
        runtimeId: String,
    ) {
        sessionId?.let(::cancelStalled)
        if (!canPostNotifications) return
        val intent =
            pendingActivityIntent(
                requestCode = ("error:" + (sessionId ?: "error")).hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_ACTIVITY to true,
                        EXTRA_TARGET_SESSION_ID to (sessionId.orEmpty()),
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.STATUS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(R.string.notification_error_title))
                .setContentText(message ?: text.getString(R.string.notification_error_body))
                .setContentIntent(intent)
                .lockAware()
                .apply {
                    // A failed turn is often fixed by one more instruction ("try again with X").
                    if (sessionId != null) addReplyUnlessLocked(sessionId, runtimeId, statusNotificationId(sessionId, "err"))
                }
                .setAutoCancel(true)
                .build()
        safeNotify(statusNotificationId(sessionId ?: "error", "err"), notification)
    }

    /**
     * Tells the user a scheduled run never started, and why.
     *
     * A schedule the user is not watching is exactly the case where a failure has to come to them:
     * without this the only trace is a row in the run history nobody thinks to open, and the
     * schedule looks like it simply stopped working. Unlike the session notices this one is posted
     * whatever runtime is on screen, because there is no session to have been watching.
     */
    fun notifyScheduleNotStarted(
        scheduleId: String,
        scheduleName: String,
        reason: String,
    ) {
        if (!canPostNotifications) return
        val intent =
            pendingActivityIntent(
                requestCode = ("schedule:$scheduleId").hashCode(),
                extras = mapOf(EXTRA_OPEN_ACTIVITY to true),
            )
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.STATUS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(R.string.notification_schedule_not_started_title))
                .setContentText(text.getString(R.string.notification_schedule_not_started_body, scheduleName, reason))
                // Every miss carries the same title, so the schedule has to be named in the
                // expanded text too or two of them are indistinguishable in the shade.
                .setStyle(NotificationCompat.BigTextStyle().bigText("$scheduleName\n$reason"))
                .setContentIntent(intent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .lockAware()
                .build()
        safeNotify(statusNotificationId(scheduleId, "schedule-miss"), notification)
    }

    /**
     * Tells the user that a run they left working has stopped producing anything, and what the app
     * managed to find out about why. Tapping it opens the chat so they can stop or resend.
     */
    fun notifySessionStalled(
        sessionId: String,
        chatTitle: String?,
        diagnosis: StallDiagnosis,
        runtimeId: String,
    ) {
        if (!canPostNotifications) return
        val intent =
            pendingActivityIntent(
                requestCode = ("stalled:$sessionId").hashCode(),
                extras =
                    mapOf(
                        EXTRA_OPEN_CHAT to true,
                        EXTRA_TARGET_SESSION_ID to sessionId,
                        EXTRA_RUNTIME_ID to runtimeId,
                    ),
            )
        val reason = diagnosis.explain(text)
        val title = chatTitle?.takeIf(String::isNotBlank) ?: text.getString(R.string.new_chat)
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.STATUS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(R.string.notification_stalled_title))
                .setContentText(text.getString(R.string.notification_stalled_body, title, reason))
                // Every stall notice carries the same title, so the chat has to be named in the
                // expanded text too or two of them are indistinguishable once opened.
                .setStyle(NotificationCompat.BigTextStyle().bigText("$title\n$reason"))
                .setContentIntent(intent)
                .setAutoCancel(true)
                .lockAware()
                .build()
        safeNotify(statusNotificationId(sessionId, "stalled"), notification)
    }

    /**
     * Takes down a stall notice once the run it described has resolved. Without it, "this run has
     * gone quiet" would sit in the shade next to the completion notice for the same chat.
     */
    fun cancelStalled(sessionId: String) {
        manager.cancel(statusNotificationId(sessionId, "stalled"))
    }

    fun cancelPermission(permissionId: String) {
        manager.cancel(permissionNotificationId(permissionId))
    }

    fun cancelQuestion(questionId: String) {
        manager.cancel(questionNotificationId(questionId))
    }

    // A getter, not a stored value: the user can grant or revoke the permission at any time.
    private val canPostNotifications: Boolean get() = canPost(context)

    fun cancel(notificationId: Int) {
        manager.cancel(notificationId)
    }

    /** Puts a failed reply back in front of the user, with Reply still on it to try again. */
    fun notifyReplyFailed(
        sessionId: String,
        notificationId: Int,
        runtimeId: String?,
    ) {
        if (!canPostNotifications) return
        val notification =
            NotificationCompat.Builder(context, AppNotificationChannels.STATUS.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(R.string.notification_reply_failed))
                .setContentText(text.getString(R.string.notification_reply_failed_body))
                .setContentIntent(openChatIntent(sessionId, runtimeId.orEmpty(), "replyfail"))
                .addReplyUnlessLocked(sessionId, runtimeId, notificationId)
                .lockAware()
                .setAutoCancel(true)
                .build()
        safeNotify(notificationId, notification)
    }

    /** Whether the app lock is on; then nothing in a notification may act for the user. */
    private fun appLocked(): Boolean =
        (context.applicationContext as? AndCodeApplication)?.preferences?.state?.value?.biometricLockEnabled == true

    /** Reply from the shade sends a prompt; with the app lock on, the notification opens the app instead. */
    private fun NotificationCompat.Builder.addReplyUnlessLocked(
        sessionId: String,
        runtimeId: String?,
        notificationId: Int,
    ): NotificationCompat.Builder = if (appLocked()) this else addAction(replyAction(sessionId, runtimeId, notificationId))

    /** With the app lock on, the lock screen shows that something happened, not what. */
    private fun NotificationCompat.Builder.lockAware(): NotificationCompat.Builder =
        if (appLocked()) setVisibility(NotificationCompat.VISIBILITY_PRIVATE) else this

    private fun replyAction(
        sessionId: String,
        runtimeId: String?,
        notificationId: Int,
    ): NotificationCompat.Action {
        val input =
            RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY)
                .setLabel(text.getString(R.string.notification_reply_hint))
                .build()
        return NotificationCompat.Action.Builder(
            0,
            text.getString(R.string.notification_reply),
            NotificationActionReceiver.replyIntent(context, sessionId, runtimeId, notificationId),
        )
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    private fun questionAnswerAction(
        request: QuestionRequest,
        runtimeId: String,
        chatTitle: String?,
        layout: QuestionShadeLayout,
        notificationId: Int,
    ): NotificationCompat.Action {
        val input =
            RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY)
                .setLabel(text.getString(R.string.notification_question_answer_hint))
                .apply { if (layout.choices.isNotEmpty()) setChoices(layout.choices.toTypedArray<CharSequence>()) }
                .build()
        return NotificationCompat.Action.Builder(
            0,
            text.getString(R.string.notification_question_answer),
            NotificationActionReceiver.questionAnswerIntent(context, request, runtimeId, chatTitle, notificationId),
        )
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    private fun openChatIntent(
        sessionId: String,
        runtimeId: String,
        kind: String,
    ): PendingIntent =
        pendingActivityIntent(
            requestCode = ("$kind:$sessionId").hashCode(),
            extras =
                mapOf(
                    EXTRA_OPEN_CHAT to true,
                    EXTRA_TARGET_SESSION_ID to sessionId,
                    EXTRA_RUNTIME_ID to runtimeId,
                ),
        )

    @SuppressLint("MissingPermission")
    private fun safeNotify(
        id: Int,
        notification: Notification,
    ) {
        if (!canPostNotifications) return
        // Renames the channel first if the language changed since it was named.
        AppNotificationChannels.ensure(context, notification.channelId)
        runCatching { manager.notify(id, notification) }
    }

    private fun permissionActionIntent(
        request: PermissionRequest,
        runtimeId: String,
        response: PermissionResponse,
        remember: Boolean,
    ): PendingIntent {
        val intent =
            Intent(context, PermissionActionReceiver::class.java).apply {
                action = ACTION_PERMISSION_RESPONSE
                putExtra(EXTRA_SESSION_ID, request.sessionId)
                putExtra(EXTRA_RUNTIME_ID, runtimeId)
                putExtra(EXTRA_PERMISSION_ID, request.id)
                putExtra(EXTRA_PERMISSION_RESPONSE, response.apiValue)
                putExtra(EXTRA_PERMISSION_REMEMBER, remember)
            }
        val requestCode = (request.id + response.apiValue).hashCode()
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun pendingActivityIntent(
        requestCode: Int,
        extras: Map<String, Any>,
    ): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                extras.forEach { (key, value) ->
                    when (value) {
                        is Boolean -> putExtra(key, value)
                        is String -> putExtra(key, value)
                        is Int -> putExtra(key, value)
                    }
                }
            }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    // A narrow hash window made unrelated sessions collide onto one notification id, so one chat's
    // notice visibly replaced another's and tapping it carried the wrong content intent. The wider
    // mask makes that collision vanishingly unlikely.
    private fun permissionNotificationId(permissionId: String): Int =
        NOTIFICATION_ID_BASE_PERMISSION + (permissionId.hashCode() and NOTIFICATION_ID_MASK)

    private fun questionNotificationId(questionId: String): Int =
        NOTIFICATION_ID_BASE_QUESTION + (questionId.hashCode() and NOTIFICATION_ID_MASK)

    private fun statusNotificationId(
        sessionId: String,
        kind: String,
    ): Int = NOTIFICATION_ID_BASE_STATUS + ((sessionId + kind).hashCode() and NOTIFICATION_ID_MASK)

    companion object {
        fun canPost(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 33) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }

        const val ACTION_PERMISSION_RESPONSE = "com.yugahashimoto.andcode.PERMISSION_RESPONSE"

        private const val NOTIFICATION_ID_MASK = 0x000FFFFF

        // Room for a few paragraphs in the expanded notification; the full text stays in the chat.
        private const val MAX_AGENT_MESSAGE_CHARS = 1_500
        private const val NOTIFICATION_ID_BASE_PERMISSION = 1_000_000
        private const val NOTIFICATION_ID_BASE_QUESTION = 3_000_000
        private const val NOTIFICATION_ID_BASE_STATUS = 5_000_000
        const val EXTRA_OPEN_ACTIVITY = "open_activity"
        const val EXTRA_OPEN_CHAT = "open_chat"
        const val EXTRA_SESSION_ID = "session_id"

        /** The key [com.yugahashimoto.andcode.MainActivity] reads to jump straight to a session. */
        const val EXTRA_TARGET_SESSION_ID = "target_session_id"
        const val EXTRA_RUNTIME_ID = "runtime_id"
        const val EXTRA_PERMISSION_ID = "permission_id"
        const val EXTRA_PERMISSION_RESPONSE = "permission_response"
        const val EXTRA_PERMISSION_REMEMBER = "permission_remember"
    }
}
