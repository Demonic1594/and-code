package com.yugahashimoto.andcode.feature.access

import kotlinx.serialization.Serializable

/** What a saved rule does to a path it matches. */
@Serializable
enum class AccessEffect { ALLOW, DENY }

/**
 * A tool AndCode itself serves to agents that reaches a file by its path. [id] is what a rule names
 * and what the approval card's "always" remembers.
 */
enum class NativeTool(val id: String) {
    ANDROID_INSTALL_APK("android_install_apk"),
    WATCH_FILE("watch_file"),
    ;

    companion object {
        fun fromId(id: String): NativeTool? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One saved rule: [tool] (a [NativeTool.id], or [NativeAccessPolicy.ANY_TOOL]) may or may not reach
 * the paths [pattern] matches. Patterns are guest paths with `*` (one folder level) and `**` (any
 * depth): `/sdcard/Download/` followed by `**`, or `/root/builds/` followed by `*.apk`.
 */
@Serializable
data class AccessRule(
    val tool: String,
    val pattern: String,
    val effect: AccessEffect,
)

/** What the policy says about one use of a path, before anyone is asked. */
sealed interface AccessVerdict {
    data object Allow : AccessVerdict

    data class Deny(val reason: String) : AccessVerdict

    /** Outside the workspace with no rule for it: the user decides. */
    data object Ask : AccessVerdict
}

/**
 * Where AndCode's own tools may reach, modelled on OpenCode's `external_directory` permission and
 * on Claude Code's allow/deny rules:
 *
 * 1. A path that is not absolute, or climbs with `..`, is refused.
 * 2. AndCode's own bridge folders and the kernel's (`/proc`, `/sys`, `/dev`) are always refused:
 *    no rule opens them, so an agent can never be granted the folders that carry its approvals.
 * 3. A Deny rule wins over everything else, as in Claude Code.
 * 4. The workspace (`/workspace`) is allowed, as it always was.
 * 5. An Allow rule allows.
 * 6. Anything else is asked.
 */
object NativeAccessPolicy {
    const val ANY_TOOL = "*"
    const val WORKSPACE = "/workspace"
    private const val SHARED_STORAGE = "/sdcard"
    private const val VOLUMES = "/storage"
    private val SHARED_STORAGE_ALIASES = listOf("/storage/emulated/0", "/storage/self/primary")

    private val PROTECTED =
        listOf(
            "/root/.local/share/and-code",
            "/root/.andcode",
            "/root/.and-code",
            "$WORKSPACE/.and-code",
            "/proc",
            "/sys",
            "/dev",
        )

    fun decide(
        tool: NativeTool,
        path: String,
        rules: List<AccessRule>,
    ): AccessVerdict {
        val clean = canonical(path) ?: return AccessVerdict.Deny("$path is not an absolute path without '..'")
        val applicable = rules.filter { it.tool == ANY_TOOL || it.tool == tool.id }
        return when {
            PROTECTED.any { isWithin(clean, it) } -> AccessVerdict.Deny("$clean is one of AndCode's own folders, which agents never reach")
            applicable.any { it.effect == AccessEffect.DENY && matches(it.pattern, clean) } ->
                AccessVerdict.Deny("a Deny rule in AndCode's settings covers $clean")
            isWithin(clean, WORKSPACE) -> AccessVerdict.Allow
            applicable.any { it.effect == AccessEffect.ALLOW && matches(it.pattern, clean) } -> AccessVerdict.Allow
            else -> AccessVerdict.Ask
        }
    }

    /**
     * What "always" on a card for [path] saves: every file in the folder it is in, at any depth. A
     * file directly under `/` saves only itself, so one answer never covers the whole file system.
     */
    fun alwaysPattern(path: String): String {
        val clean = canonical(path) ?: return path
        val folder = clean.substringBeforeLast('/')
        return if (folder.isEmpty()) clean else "$folder/**"
    }

    /** Whether [path] is on the phone's shared storage (`/sdcard`, `/storage`), which the app can read too. */
    fun isDeviceStorage(path: String): Boolean {
        val clean = canonical(path) ?: return false
        return isWithin(clean, SHARED_STORAGE) || isWithin(clean, VOLUMES)
    }

    /**
     * [normalize]d, with the other names of the primary shared volume (`/storage/emulated/0`,
     * `/storage/self/primary`) spelled `/sdcard`, so a rule on one name covers the same files under the others.
     */
    fun canonical(path: String): String? = normalize(path)?.let(::sharedStorageName)

    private fun sharedStorageName(path: String): String =
        SHARED_STORAGE_ALIASES.firstOrNull { isWithin(path, it) }
            ?.let { alias -> SHARED_STORAGE + path.removePrefix(alias) }
            ?: path

    /** [path] as an absolute guest path with no empty, `.` or trailing parts; null with `..` or when relative. */
    fun normalize(path: String): String? {
        val trimmed = path.trim()
        if (!trimmed.startsWith("/") || '\u0000' in trimmed) return null
        val parts = trimmed.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        return "/" + parts.joinToString("/")
    }

    /** Whether [pattern] (`*` one level, `**` any depth; a pattern ending in a folder and `**` also matches the folder) matches [path]. */
    fun matches(
        pattern: String,
        path: String,
    ): Boolean {
        val clean = canonical(path) ?: return false
        val trimmedPattern = sharedStorageName(pattern.trim())
        if (trimmedPattern.endsWith("/**") && clean == trimmedPattern.removeSuffix("/**")) return true
        return globRegex(trimmedPattern).matches(clean)
    }

    /** Whether a rule's [pattern] can be saved: absolute, without `..`. */
    fun isValidPattern(pattern: String): Boolean = normalize(pattern.replace("*", "x")) != null

    private fun isWithin(
        path: String,
        root: String,
    ): Boolean = path == root || path.startsWith("$root/")

    private fun globRegex(pattern: String): Regex {
        val out = StringBuilder()
        var index = 0
        while (index < pattern.length) {
            val char = pattern[index]
            when {
                pattern.startsWith("**", index) -> {
                    out.append(".*")
                    index += 2
                    continue
                }
                char == '*' -> out.append("[^/]*")
                char == '?' -> out.append("[^/]")
                else -> out.append(Regex.escape(char.toString()))
            }
            index++
        }
        return Regex(out.toString())
    }
}
