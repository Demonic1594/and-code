package com.yugahashimoto.andcode.runtime.local

import java.io.File

/**
 * The PATH that `localRuntimeEnvironment()` hands to what the app starts for agents and for the user:
 * every agent's process, the built-in terminal and the commands run for them. `/root/.local/bin` is
 * last: nothing there can stand in for a system program, and a tool a user or an agent installs for
 * good (`uv tool install`, `pip install --user`) is found by every agent. It also outlives an
 * environment update, which carries `/root` over but replaces `/usr/local/bin`.
 *
 * The installer's own scripts, the tool update and the language servers name a narrower PATH on
 * purpose, and are not given this one.
 */
internal const val GUEST_AGENT_PATH =
    "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin:/root/.local/bin"

/** [GUEST_AGENT_PATH] as it was before `/root/.local/bin` was added; the profile of an older environment names it. */
internal const val LEGACY_GUEST_AGENT_PATH =
    "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin"

/** The profile a login shell in the Alpine guest reads, relative to the rootfs; it fixes the terminal's PATH. */
internal const val LOGIN_PROFILE = "etc/profile.d/android-code.sh"

/**
 * The profile a login shell in the guest reads with its PATH line brought up to date: the line that
 * exports [LEGACY_GUEST_AGENT_PATH] becomes one that exports [GUEST_AGENT_PATH], and every other line
 * stays as it is, so a PATH the user set themselves is never touched.
 */
internal fun withGuestAgentPath(profile: String): String {
    val old = "export PATH=$LEGACY_GUEST_AGENT_PATH"
    val new = "export PATH=$GUEST_AGENT_PATH"
    return profile.lineSequence().map { if (it == old) new else it }.joinToString("\n")
}

/**
 * Brings the profile of a login shell in the guest to [GUEST_AGENT_PATH], for an environment set up
 * before the last folder was added: [withGuestAgentPath] over what is there, written back only when
 * that changed it. A missing file is left missing (the Debian guest has none), a PATH the user wrote
 * is left as it is, and both the read and the write go through [GuestFiles], which refuses to follow
 * a link an agent may have put in the file's place.
 *
 * @return whether the profile was rewritten.
 * @throws java.io.IOException when [GuestFiles] refuses the path.
 */
internal fun updateGuestProfile(rootfs: File): Boolean {
    val current = GuestFiles.readText(rootfs, LOGIN_PROFILE) ?: return false
    val updated = withGuestAgentPath(current)
    if (updated == current) return false
    GuestFiles.write(rootfs, LOGIN_PROFILE, updated)
    return true
}
