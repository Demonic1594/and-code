package com.yugahashimoto.andcode.docs

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.yugahashimoto.andcode.feature.settings.SettingsScreenV2
import com.yugahashimoto.andcode.ui.theme.AndCodeTheme
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the README's screenshots of screens whose look the fork changed, from the real composables.
 * Skipped in normal test runs; `./gradlew :app:testGithubDebugUnitTest --tests '*ReadmeScreenshotsTest'
 * -Preadme.screenshots=true` writes PNGs into the repository's screenshots folder.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
class ReadmeScreenshotsTest {
    private val outputDir = File(System.getProperty("readme.screenshots.dir") ?: "screenshots")

    @Before
    fun onlyWhenAsked() {
        assumeTrue(System.getProperty("readme.screenshots") == "true")
    }

    @Test
    fun settings() {
        captureRoboImage(File(outputDir, "fork-settings.png")) {
            AndCodeTheme {
                Box(Modifier.size(412.dp, 915.dp)) {
                    SettingsScreenV2(
                        assistantConfigured = true,
                        notificationsEnabled = true,
                        onToggleNotifications = {},
                        appVersion = "1.2.51",
                        onOpenDrawer = {},
                        onOpenAssistantSettings = {},
                        onOpenVoiceSettings = {},
                        onOpenProviderSettings = {},
                        onOpenLocalRuntime = {},
                        onOpenRemoteConnection = {},
                        onOpenWorkspaces = {},
                        onOpenDiagnostics = {},
                    )
                }
            }
        }
    }
}
