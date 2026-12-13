package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LanguageServerConfigTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `writes the switch into every rootfs the files server reads it from`() {
        val alpine = folder.newFolder("rootfs")
        val debian = folder.newFolder("antigravity-rootfs")
        LanguageServerConfig.write(listOf(alpine, debian), enabled = true)
        for (rootfs in listOf(alpine, debian)) {
            val written = JSONObject(File(rootfs, LanguageServerConfig.PATH).readText())
            assertEquals(true, written.getBoolean("enabled"))
        }
        LanguageServerConfig.write(listOf(alpine, debian), enabled = false)
        assertFalse(JSONObject(File(debian, LanguageServerConfig.PATH).readText()).getBoolean("enabled"))
    }

    @Test
    fun `leaves an unchanged file alone and skips a rootfs it cannot write`() {
        val rootfs = folder.newFolder("rootfs")
        LanguageServerConfig.write(listOf(rootfs), enabled = true)
        val file = File(rootfs, LanguageServerConfig.PATH)
        file.setLastModified(1_000L)
        LanguageServerConfig.write(listOf(folder.root.resolve("missing"), rootfs), enabled = true)
        assertEquals(1_000L, file.lastModified())
    }
}
