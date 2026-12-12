package com.yugahashimoto.andcode.data.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.data.security.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentDisplaySettingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class TestContext(
        private val filesDirectory: File,
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = filesDirectory

        override fun deleteSharedPreferences(name: String?): Boolean = true

        private val lockPreferences = InMemorySharedPreferences()

        // The app lock's switches live in plain preferences beside the encrypted store. Only that file
        // is served, so the encrypted store still falls back to its in-memory settings here.
        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = if (name == APP_LOCK_PREFS) lockPreferences else super.getSharedPreferences(name, mode)
    }

    private companion object {
        const val APP_LOCK_PREFS = "andcode_app_lock"
    }

    @Test
    fun `running agent apps in the background is off by default`() {
        assertFalse(AppPreferences().androidAgentDisplayEnabled)

        val settings = SecureSettingsRepository(TestContext(folder.newFolder("files")))
        assertFalse(settings.androidAgentDisplayEnabled)
        assertFalse(AppPreferencesRepository(settings).state.value.androidAgentDisplayEnabled)
    }

    @Test
    fun `the setting round-trips through the repository and the stored value`() {
        val settings = SecureSettingsRepository(TestContext(folder.newFolder("files")))
        val repository = AppPreferencesRepository(settings)

        repository.setAndroidAgentDisplayEnabled(true)
        assertTrue(repository.state.value.androidAgentDisplayEnabled)
        assertTrue(settings.androidAgentDisplayEnabled)
        assertTrue(AppPreferencesRepository(settings).state.value.androidAgentDisplayEnabled)

        repository.setAndroidAgentDisplayEnabled(false)
        assertFalse(repository.state.value.androidAgentDisplayEnabled)
        assertFalse(settings.androidAgentDisplayEnabled)
    }

    @Test
    fun `agents cannot see or change it through the settings catalog`() {
        assertEquals(null, AgentSettingsCatalog.descriptors.firstOrNull { it.key.contains("AgentDisplay", ignoreCase = true) })
    }
}
