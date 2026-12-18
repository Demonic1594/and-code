package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInMcpEntryTest {
    private val watchName = LocalRuntimeInstaller.WATCH_MCP_NAME
    private val watchBin = LocalRuntimeInstaller.WATCH_MCP_BIN
    private val timeout = LocalRuntimeInstaller.WATCH_MCP_TIMEOUT_MILLIS

    @Test
    fun `every agent's entry starts the server through the lazy stand-in`() {
        val claude = builtInMcpEntry(CLAUDE, watchName, watchBin, timeout)
        assertEquals("stdio", claude.getString("type"))
        assertEquals(LocalRuntimeInstaller.LAZY_MCP_BIN, claude.getString(COMMAND))
        assertEquals(watchBin, claude.getJSONArray("args").getString(0))
        assertEquals(1, claude.getJSONArray("args").length())

        val antigravity = builtInMcpEntry(ANTIGRAVITY, watchName, watchBin, timeout)
        assertEquals(LocalRuntimeInstaller.LAZY_MCP_BIN, antigravity.getString(COMMAND))
        assertEquals(watchBin, antigravity.getJSONArray("args").getString(0))

        val opencode = builtInMcpEntry(OPENCODE, watchName, watchBin, timeout)
        assertEquals("local", opencode.getString("type"))
        assertEquals(LocalRuntimeInstaller.LAZY_MCP_BIN, opencode.getJSONArray(COMMAND).getString(0))
        assertEquals(watchBin, opencode.getJSONArray(COMMAND).getString(1))
        assertEquals(timeout, opencode.getInt("timeout"))
        assertTrue(opencode.getBoolean("enabled"))
    }

    @Test
    fun `the watch server is told which agent it serves when it is registered for Antigravity`() {
        val entry = builtInMcpEntry(ANTIGRAVITY, watchName, watchBin, timeout)

        val env = entry.getJSONObject("env")
        assertEquals("antigravity-local", env.getString(BridgeChat.AGENT_ENV))
        assertEquals(1, env.length())
    }

    @Test
    fun `no other entry carries the agent`() {
        val files = builtInMcpEntry(ANTIGRAVITY, LocalRuntimeInstaller.FILES_MCP_NAME, LocalRuntimeInstaller.FILES_MCP_BIN, timeout)
        assertFalse(files.has("env"))
        assertFalse(builtInMcpEntry(CLAUDE, watchName, watchBin, timeout).has("env"))
        assertFalse(builtInMcpEntry(OPENCODE, watchName, watchBin, timeout).has("env"))
    }

    private companion object {
        const val CLAUDE = "claude"
        const val ANTIGRAVITY = "antigravity"
        const val OPENCODE = "opencode"

        /** The key of the program an entry starts. */
        const val COMMAND = "command"
    }
}
