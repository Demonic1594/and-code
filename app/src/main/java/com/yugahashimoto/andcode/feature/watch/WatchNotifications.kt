package com.yugahashimoto.andcode.feature.watch

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yugahashimoto.andcode.MainActivity
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.core.notification.AppNotificationChannels
import com.yugahashimoto.andcode.core.notification.OpenLinkActivity
import com.yugahashimoto.andcode.core.notification.RuntimeNotificationHelper

/**
 * Tells the user that a watch an agent set up has ended, on a channel of its own ("Agent watches")
 * so they can tune it apart from run results.
 *
 * One notification per watch, tagged with its id. A tap opens the chat that set it up when AndCode
 * knows it, and the app otherwise; a GitHub watch also gets an Open button for the pull request or
 * run. Links from other sources are not offered: an agent chose them, and a notification is no
 * place to vouch for them. With the app lock on, the lock screen shows only that something happened.
 */
class WatchNotifications(
    private val context: Context,
    private val appLocked: () -> Boolean,
) {
    private val manager = NotificationManagerCompat.from(context)

    fun notify(watch: AgentWatch): Boolean {
        val event = watch.event ?: return false
        if (!watch.notify || watch.status == WatchStatus.CANCELLED || !canShow()) return false
        val text = AppLanguage.current(context)
        val title =
            when (watch.status) {
                WatchStatus.EXPIRED -> R.string.notification_watch_expired_title
                WatchStatus.FAILED -> R.string.notification_watch_failed_title
                else -> R.string.notification_watch_fired_title
            }
        // The event's summary is English text for the agent; the user gets a line in their language.
        val body = text.getString(bodyRes(watch))
        val builder =
            NotificationCompat.Builder(context, CHANNEL.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(title, watch.label))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openIntent(watch))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .apply { if (appLocked()) setVisibility(NotificationCompat.VISIBILITY_PRIVATE) }
        githubLink(event.url)?.let { link ->
            builder.addAction(0, text.getString(R.string.notification_watch_open_link), viewIntent(watch.id, link))
        }
        return post(watch.id, builder)
    }

    /**
     * Tells the user how an autopilot run ended (every check passed, or it needs them), or that it
     * cannot reach its chat until AndCode is opened. One notification per run, tagged with its id.
     */
    fun notifyAutopilot(run: AutopilotRun): Boolean {
        if (!canShow()) return false
        val text = AppLanguage.current(context)
        val title =
            when (run.state) {
                AutopilotState.GREEN -> R.string.notification_autopilot_green_title
                AutopilotState.FIXING -> R.string.notification_autopilot_waiting_title
                else -> R.string.notification_autopilot_blocked_title
            }
        // The run's note is English text for the agent; the user gets a line in their language.
        val body = text.getString(autopilotBodyRes(run))
        val builder =
            NotificationCompat.Builder(context, CHANNEL.id)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text.getString(title, run.number.toString(), run.repo))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openIntent(run.id, run.session))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .apply { if (appLocked()) setVisibility(NotificationCompat.VISIBILITY_PRIVATE) }
        githubLink(run.lastUrl)?.let { link ->
            builder.addAction(0, text.getString(R.string.notification_watch_open_link), viewIntent(run.id, link))
        }
        return post(run.id, builder)
    }

    private fun canShow(): Boolean {
        if (!RuntimeNotificationHelper.canPost(context) || !manager.areNotificationsEnabled()) return false
        return manager.getNotificationChannel(CHANNEL.id)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun openIntent(watch: AgentWatch): PendingIntent = openIntent(watch.id, watch.session)

    private fun openIntent(
        id: String,
        chat: WatchSession?,
    ): PendingIntent {
        val intent =
            Intent(context, MainActivity::class.java).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) identifier = id
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                chat?.let { session ->
                    putExtra(RuntimeNotificationHelper.EXTRA_OPEN_CHAT, true)
                    putExtra(RuntimeNotificationHelper.EXTRA_TARGET_SESSION_ID, session.sessionId)
                    session.runtimeId?.let { putExtra(RuntimeNotificationHelper.EXTRA_RUNTIME_ID, it) }
                }
            }
        return PendingIntent.getActivity(
            context,
            requestCode(id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** The link is opened by the app, not handed to the system in the intent; see [OpenLinkActivity]. */
    private fun viewIntent(
        watchId: String,
        link: Uri,
    ): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode(watchId) + 1,
            OpenLinkActivity.intent(context, link),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @SuppressLint("MissingPermission")
    private fun post(
        watchId: String,
        builder: NotificationCompat.Builder,
    ): Boolean {
        AppNotificationChannels.ensure(context, CHANNEL)
        return runCatching { manager.notify(watchId, NOTIFICATION_ID, builder.build()) }.isSuccess
    }

    companion object {
        private val CHANNEL = AppNotificationChannels.AGENT_WATCHES

        // Told apart by their tag, the watch id. Clear of RuntimeNotificationHelper's ranges (1M, 3M
        // and 5M), LiveRunNotifier's 4_900_001 and the schedule notices' 7_000_000.
        private const val NOTIFICATION_ID = 7_100_000
        private const val REQUEST_CODE_MASK = 0x0007FFFF

        private fun requestCode(watchId: String): Int = NOTIFICATION_ID + 2 * (watchId.hashCode() and REQUEST_CODE_MASK)

        /** What the notification says happened, by how the watch ended and, when it fired, what it watched. */
        internal fun bodyRes(watch: AgentWatch): Int =
            when (watch.status) {
                WatchStatus.EXPIRED -> R.string.notification_watch_body_expired
                WatchStatus.FAILED -> R.string.notification_watch_body_failed
                else ->
                    when (watch.kind) {
                        WatchKind.GITHUB_PR -> R.string.notification_watch_body_github_pr
                        WatchKind.GITHUB_RUN -> R.string.notification_watch_body_github_run
                        WatchKind.GITHUB_NOTIFICATIONS -> R.string.notification_watch_body_github_notifications
                        WatchKind.URL -> R.string.notification_watch_body_url
                        WatchKind.FILE -> R.string.notification_watch_body_file
                        WatchKind.PROCESS -> R.string.notification_watch_body_process
                    }
            }

        /** What an autopilot notification says, by where the run stands and why it needs the user. */
        internal fun autopilotBodyRes(run: AutopilotRun): Int =
            when (run.state) {
                AutopilotState.GREEN -> R.string.notification_autopilot_body_green
                AutopilotState.FIXING -> R.string.notification_autopilot_waiting_text
                else ->
                    when (run.block) {
                        AutopilotBlock.AGENT -> R.string.notification_autopilot_body_agent
                        AutopilotBlock.OUT_OF_FIXES -> R.string.notification_autopilot_body_out_of_fixes
                        AutopilotBlock.OUT_OF_TIME -> R.string.notification_autopilot_body_out_of_time
                        AutopilotBlock.NO_FIX -> R.string.notification_autopilot_body_no_fix
                        AutopilotBlock.CHAT_UNREACHABLE -> R.string.notification_autopilot_body_chat
                        AutopilotBlock.CHECKS_LOST, null -> R.string.notification_autopilot_body_checks_lost
                    }
            }

        /** A link to github.com itself, built by AndCode from the API's answer; anything else gets no button. */
        internal fun githubLink(url: String?): Uri? {
            val uri = url?.let(Uri::parse) ?: return null
            return uri.takeIf { it.scheme == "https" && it.host == "github.com" && it.userInfo == null }
        }
    }
}
