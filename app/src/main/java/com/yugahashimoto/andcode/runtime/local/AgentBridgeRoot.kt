package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * Where the guest's file bridges live: `/root/.local/share/and-code/<name>-bridge` inside each agent
 * rootfs, next to the browser bridge's files, instead of under `/workspace`. There a project's own
 * tools, `git add -A` or a search over the workspace never see them, and the guest's shared bridge
 * module (`assets/scripts/andcode_bridge.py`) keeps them owner-only.
 *
 * Each rootfs has its own `/root`, so every bridge polls one folder per rootfs in [ROOTFS_FOLDERS]:
 * the Alpine rootfs that Claude Code, Codex and OpenCode run in, and Antigravity's Debian one.
 */
object AgentBridgeRoot {
    /** The folder as the guest sees it; keep in step with `ROOT` in andcode_bridge.py. */
    const val GUEST_ROOT = "/root/.local/share/and-code"

    /** The same folder relative to a rootfs. */
    const val RELATIVE_ROOT = "root/.local/share/and-code"

    /** Where local agents run, relative to the runtime directory. */
    val ROOTFS_FOLDERS = listOf("environment/rootfs", "environment/antigravity-rootfs")

    /** The rootfs folders of [runtimeDirectory], whether or not they exist yet. */
    fun rootfsDirectories(runtimeDirectory: File): List<File> = ROOTFS_FOLDERS.map { File(runtimeDirectory, it) }

    /** A bridge's folder relative to a rootfs, such as `root/.local/share/and-code/run-bridge`. */
    fun relativePath(name: String): String = "$RELATIVE_ROOT/$name-bridge"
}
