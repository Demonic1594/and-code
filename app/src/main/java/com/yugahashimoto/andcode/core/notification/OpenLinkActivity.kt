package com.yugahashimoto.andcode.core.notification

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.yugahashimoto.andcode.core.UrlLauncher

/**
 * Opens the link an Open link button carries, in whatever app handles links, and goes away.
 *
 * A notice's button cannot carry the link itself. An intent that names no app, wrapped in a
 * PendingIntent, asks the system to hand the link to whichever app answers first, which is what
 * code scanning flagged. So the button names this activity, which is not exported and so cannot be
 * reached from outside the app, and the activity hands the link to [UrlLauncher], which gives
 * another app only http and https URLs. An activity is also the one kind of go-between Android
 * still lets a notification start without asking for permission first.
 */
class OpenLinkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The application's context, so that the link opens in a task of its own as it always did, never in this one.
        linkToOpen(intent?.dataString)?.let { UrlLauncher.openUrl(applicationContext, it) }
        finish()
    }

    companion object {
        /** The link an Open link button may open: the notice's own, when it is one AndCode may hand to another app. */
        internal fun linkToOpen(link: String?): String? = link?.trim()?.takeIf(UrlLauncher::isOpenableUrl)

        /**
         * The intent behind an Open link button. It names this activity, and the link is its data:
         * PendingIntents that differ only in their extras are one and the same to the system, so two
         * notices whose links differ must differ in their intents too.
         */
        fun intent(
            context: Context,
            link: Uri,
        ): Intent =
            Intent(context, OpenLinkActivity::class.java).apply {
                data = link
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}
