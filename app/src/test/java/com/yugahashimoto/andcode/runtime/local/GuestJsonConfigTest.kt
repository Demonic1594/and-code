package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** The MCP registrations the installer merges into each agent's config (see [mergeGuestJsonConfig]). */
class GuestJsonConfigTest {
    @get:Rule val tmp = TemporaryFolder()

    private val addServer: (JSONObject) -> Unit = { root ->
        val servers = root.optJSONObject("mcpServers") ?: JSONObject()
        servers.put("and-code-browser", JSONObject().put("command", "/usr/local/bin/andcode-browser-mcp.py"))
        root.put("mcpServers", servers)
    }

    @Test
    fun `the user's own entries are kept`() {
        val rootfs = tmp.newFolder("rootfs")
        val config =
            File(rootfs, "root/.claude.json").apply {
                parentFile.mkdirs()
                writeText("""{"theme":"dark","oauthAccount":{"email":"a"},"mcpServers":{"mine":{"command":"x"}}}""")
            }

        assertTrue(mergeGuestJsonConfig(rootfs, "root/.claude.json", addServer))

        val merged = JSONObject(config.readText())
        assertEquals("dark", merged.getString("theme"))
        assertEquals("a", merged.getJSONObject("oauthAccount").getString("email"))
        assertTrue(merged.getJSONObject("mcpServers").has("mine"))
        assertTrue(merged.getJSONObject("mcpServers").has("and-code-browser"))
        assertEquals(listOf(".claude.json"), config.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a file that does not parse is left alone`() {
        val rootfs = tmp.newFolder("rootfs")
        val broken = """{"oauthAccount":{"email":"a""""
        val config = File(rootfs, "root/.claude.json").apply { parentFile.mkdirs() }
        config.writeText(broken)

        assertFalse(mergeGuestJsonConfig(rootfs, "root/.claude.json", addServer))

        assertEquals(broken, config.readText())
    }

    @Test
    fun `a missing or blank file starts from an empty object`() {
        val rootfs = tmp.newFolder("rootfs")
        File(rootfs, "root").mkdirs()
        val blank = File(rootfs, "root/blank.json").apply { writeText("  \n") }

        assertTrue(mergeGuestJsonConfig(rootfs, "root/.config/opencode/opencode.json", addServer))
        assertTrue(mergeGuestJsonConfig(rootfs, "root/blank.json", addServer))

        val created = File(rootfs, "root/.config/opencode/opencode.json")
        assertTrue(JSONObject(created.readText()).getJSONObject("mcpServers").has("and-code-browser"))
        assertTrue(JSONObject(blank.readText()).getJSONObject("mcpServers").has("and-code-browser"))
    }

    @Test
    fun `a file that already has the change is not rewritten`() {
        val rootfs = tmp.newFolder("rootfs")
        File(rootfs, "root/.gemini/config").mkdirs()
        mergeGuestJsonConfig(rootfs, "root/.gemini/config/mcp_config.json", addServer)
        val config = File(rootfs, "root/.gemini/config/mcp_config.json")
        val written = config.readText()

        assertFalse(mergeGuestJsonConfig(rootfs, "root/.gemini/config/mcp_config.json", addServer))
        assertEquals(written, config.readText())
    }

    /** `shared_prefs` holds XML, which used to read as malformed and be overwritten with `{"mcpServers":…}`. */
    @Test
    fun `a config the guest linked to an app file is skipped, not overwritten`() {
        val rootfs = tmp.newFolder("rootfs")
        val appFile = File(tmp.newFolder("shared_prefs"), "settings.xml").apply { writeText("<map/>") }
        val config = File(rootfs, "root/.claude.json")
        config.parentFile.mkdirs()
        Files.createSymbolicLink(config.toPath(), appFile.toPath())

        assertFalse(mergeGuestJsonConfig(rootfs, "root/.claude.json", addServer))

        assertEquals("<map/>", appFile.readText())
        assertTrue(Files.isSymbolicLink(config.toPath()))
    }

    @Test
    fun `a config under a linked folder is skipped`() {
        val rootfs = tmp.newFolder("rootfs")
        val appFolder = tmp.newFolder("files")
        File(rootfs, "root").mkdirs()
        Files.createSymbolicLink(File(rootfs, "root/.config").toPath(), appFolder.toPath())

        assertFalse(mergeGuestJsonConfig(rootfs, "root/.config/opencode/opencode.json", addServer))

        assertEquals(emptyList<String>(), appFolder.list()!!.toList())
    }
}
