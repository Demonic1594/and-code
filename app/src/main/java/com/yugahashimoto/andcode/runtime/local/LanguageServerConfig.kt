package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import java.io.File

/**
 * The guest file that tells the files MCP server (andcode-files-lsp.py) whether code navigation may
 * ask a language server installed in the project or the guest. The server reads it on every call,
 * so turning the setting on or off takes effect without restarting an agent.
 */
internal object LanguageServerConfig {
    const val PATH = "root/.config/and-code/language-servers.json"

    fun text(enabled: Boolean): String = JSONObject().put("enabled", enabled).toString() + "\n"

    /** Writes the file into each rootfs in [rootfsDirs]; a rootfs that refuses it is skipped. */
    fun write(
        rootfsDirs: List<File>,
        enabled: Boolean,
    ) {
        val text = text(enabled)
        for (rootfs in rootfsDirs) {
            runCatching {
                val current = runCatching { GuestFiles.readText(rootfs, PATH) }.getOrNull()
                if (current != text) GuestFiles.write(rootfs, PATH, text)
            }
        }
    }
}
