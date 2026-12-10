package com.yugahashimoto.andcode.runtime.local

import org.json.JSONObject
import java.io.File

/**
 * Claude Code's `~/.claude.json` keeps a history per project and grows with use, so the cap is far
 * past GuestFiles' default: a heavy user's file must still get AndCode's MCP servers.
 */
private const val MAX_AGENT_CONFIG_BYTES = 16L * 1024 * 1024

/**
 * Applies [mutate] to the JSON object in [relativePath] under [rootfs] and writes it back only if it
 * changed.
 *
 * These files are agent configs inside the guest (`opencode.json`, `.claude.json`,
 * `mcp_config.json`): they hold the user's own MCP servers and, for Claude Code, its sign-in. So a
 * file that does not parse is left alone instead of being rewritten from an empty object. A missing
 * or blank file starts from an empty object.
 *
 * Through [GuestFiles], which writes beside the file and renames over it, so a reader never sees
 * half a file. The guest can also make the file, or a folder above it, a link to one of this app's
 * own files, which used to be read in here and written back with AndCode's entries merged in. Such
 * a file is skipped instead, left exactly as it is, so one agent's linked config does not keep the
 * others from being registered.
 *
 * @return true when the file was written.
 */
internal fun mergeGuestJsonConfig(
    rootfs: File,
    relativePath: String,
    mutate: (JSONObject) -> Unit,
): Boolean {
    try {
        val text = GuestFiles.readText(rootfs, relativePath, MAX_AGENT_CONFIG_BYTES).orEmpty()
        val root = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrNull() ?: return false
        val before = root.toString()
        mutate(root)
        if (root.toString() == before) return false
        GuestFiles.write(rootfs, relativePath, root.toString(2) + "\n")
        return true
    } catch (refused: GuestPathRefusedException) {
        return false
    }
}
