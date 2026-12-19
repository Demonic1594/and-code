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

/**
 * Where the Android SDK lands unless `android-build-setup` is told otherwise: the script seeds this
 * folder, and the first Android build downloads the SDK packages into it.
 */
internal const val ANDROID_SDK = "/root/android-sdk"

/**
 * Where the tools that build keep what is theirs: the variables [localRuntimeEnvironment] gives
 * every agent, the built-in terminal and the commands run for them, and the lines a login shell's
 * profile exports ([withToolExports]).
 *
 * Gradle, Cargo, npm and pip keep theirs under `/root` by their own default already, because `HOME`
 * is `/root` and pip's follows `XDG_CACHE_HOME`. Naming them keeps them there should a tool change
 * its default, and wherever a project sets another `HOME`: `/root` is what an environment update
 * carries over, and `/usr` is replaced. The Android SDK had no place outside `android-build-setup`,
 * which prepares [ANDROID_SDK]; with the variable set, a project needs no `local.properties` to
 * find it. `ANDROID_SDK_ROOT` is the name older tools still read, kept equal to the other.
 */
internal val GUEST_TOOL_FOLDERS: Map<String, String> =
    linkedMapOf(
        "GRADLE_USER_HOME" to "/root/.gradle",
        "CARGO_HOME" to "/root/.cargo",
        "npm_config_cache" to "/root/.npm",
        "PIP_CACHE_DIR" to "/root/.cache/pip",
        "ANDROID_HOME" to ANDROID_SDK,
        "ANDROID_SDK_ROOT" to ANDROID_SDK,
    )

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

/** The line by which a login shell's profile exports [folder] as [name]. */
internal fun guestExport(
    name: String,
    folder: String,
): String = "export $name=$folder"

/**
 * The profile a login shell in the guest reads with an export for every folder of
 * [GUEST_TOOL_FOLDERS] it names none for, in that order, at its end. A line that starts, after its
 * indentation, with `export` counts as naming every `NAME` it assigns on that line, one or several,
 * and a bare `export NAME` of one of them, whoever wrote it, and is left as it is, as is every other
 * line: so a folder the user chose is never replaced by the one added at the end.
 */
internal fun withToolExports(profile: String): String {
    val exported =
        profile.lineSequence()
            .mapNotNull { EXPORTS.find(it)?.groupValues?.get(1) }
            .flatMap { it.split(WHITESPACE).asSequence() }
            .filter { '=' in it || it in GUEST_TOOL_FOLDERS }
            .mapTo(mutableSetOf()) { it.substringBefore('=') }
    val missing = GUEST_TOOL_FOLDERS.filterKeys { it !in exported }.map { (name, folder) -> guestExport(name, folder) }
    if (missing.isEmpty()) return profile
    val head = if (profile.isEmpty() || profile.endsWith("\n")) profile else "$profile\n"
    return head + missing.joinToString("\n") + "\n"
}

/** What a line that starts, after any indentation, with `export` assigns. */
private val EXPORTS = Regex("""^\s*export\s+(.+)$""")

/** What separates one assignment from the next on such a line. */
private val WHITESPACE = Regex("""\s+""")

/**
 * Brings the profile of a login shell in the guest up to date, for an environment set up before
 * the last of this was added: [withGuestAgentPath] and then [withToolExports] over what is there,
 * written back only when that changed it. A missing file is left missing (the Debian guest has
 * none), a PATH or a folder the user wrote is left as it is, and both the read and the write go
 * through [GuestFiles], which refuses to follow a link an agent may have put in the file's place.
 *
 * @return whether the profile was rewritten.
 * @throws java.io.IOException when [GuestFiles] refuses the path.
 */
internal fun updateGuestProfile(rootfs: File): Boolean {
    val current = GuestFiles.readText(rootfs, LOGIN_PROFILE) ?: return false
    val updated = withToolExports(withGuestAgentPath(current))
    if (updated == current) return false
    GuestFiles.write(rootfs, LOGIN_PROFILE, updated)
    return true
}
