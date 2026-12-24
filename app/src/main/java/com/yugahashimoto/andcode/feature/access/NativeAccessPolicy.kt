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

    /** Every tool of the files server (`and-code-files`), which reads and searches files. */
    READ_FILES("read_files"),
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

/** A path a tool wants to reach; with [folder], everything in it too, as a search of it does. */
data class AccessTarget(
    val path: String,
    val folder: Boolean = false,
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
 *
 * A folder is reached with all that is in it ([AccessTarget.folder]). Outside the workspace it is
 * refused when one of AndCode's own folders is in it or a Deny rule covers something in it, and an
 * Allow rule has to cover all of it.
 */
object NativeAccessPolicy {
    const val ANY_TOOL = "*"
    const val WORKSPACE = "/workspace"
    private const val SHARED_STORAGE = "/sdcard"
    private const val VOLUMES = "/storage"
    private val SHARED_STORAGE_ALIASES = listOf("/storage/emulated/0", "/storage/self/primary")

    /** AndCode's bridges and what else it keeps for itself; keep in step with `OWN` in andcode-files-access.py. */
    internal val OWN_FOLDERS =
        listOf(
            "/root/.local/share/and-code",
            "/root/.andcode",
            "/root/.and-code",
            "$WORKSPACE/.and-code",
        )

    private val PROTECTED = OWN_FOLDERS + listOf("/proc", "/sys", "/dev")

    fun decide(
        tool: NativeTool,
        path: String,
        rules: List<AccessRule>,
    ): AccessVerdict = decide(tool, AccessTarget(path), rules)

    fun decide(
        tool: NativeTool,
        target: AccessTarget,
        rules: List<AccessRule>,
    ): AccessVerdict {
        val path = target.path
        val clean = canonical(path) ?: return AccessVerdict.Deny("$path is not an absolute path without '..'")
        val applicable = rules.filter { it.tool == ANY_TOOL || it.tool == tool.id }
        return when {
            PROTECTED.any { isWithin(clean, it) } -> AccessVerdict.Deny("$clean is one of AndCode's own folders, which agents never reach")
            applicable.any { it.effect == AccessEffect.DENY && matches(it.pattern, clean) } ->
                AccessVerdict.Deny("a Deny rule in AndCode's settings covers $clean")
            isWithin(clean, WORKSPACE) -> AccessVerdict.Allow
            target.folder && PROTECTED.any { isWithin(it, clean) } ->
                AccessVerdict.Deny("$clean holds AndCode's own folders, which agents never reach; name a folder below it")
            target.folder && applicable.any { it.effect == AccessEffect.DENY && reachesInto(it.pattern, clean) } ->
                AccessVerdict.Deny("a Deny rule in AndCode's settings covers something in $clean; name a folder or file it does not cover")
            applicable.any { it.effect == AccessEffect.ALLOW && covers(it.pattern, clean, target.folder) } -> AccessVerdict.Allow
            else -> AccessVerdict.Ask
        }
    }

    /**
     * What "always" on a card for [path] saves: every file in the folder it is in, at any depth. A
     * file directly in a folder that holds AndCode's own (`/`, `/root`) saves only itself, so one
     * answer never covers the whole file system, or every key and sign-in under `/root`.
     */
    fun alwaysPattern(path: String): String = alwaysPattern(AccessTarget(path))

    /** The same for a [target]: for a folder, everything in it. */
    fun alwaysPattern(target: AccessTarget): String {
        val clean = canonical(target.path) ?: return target.path
        if (target.folder && clean != "/") return "$clean/**"
        val folder = clean.substringBeforeLast('/').ifEmpty { "/" }
        return if (PROTECTED.any { isWithin(it, folder) }) clean else "$folder/**"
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
        val folder = trimmedPattern.removeSuffix("/**")
        if (folder != trimmedPattern && clean.equals(folder, ignoreCase = isDeviceStorage(clean))) return true
        return globRegex(trimmedPattern, isDeviceStorage(clean)).matches(clean)
    }

    /** Whether [pattern] matches [path] and, for a [folder], everything in it. */
    private fun covers(
        pattern: String,
        path: String,
        folder: Boolean,
    ): Boolean = matches(pattern, path) && (!folder || pattern.trim().endsWith("**"))

    /** Whether [pattern] can match something in the [folder], which is clean. */
    private fun reachesInto(
        pattern: String,
        folder: String,
    ): Boolean {
        val wanted = sharedStorageName(pattern.trim()).split('/').filter { it.isNotEmpty() && it != "." }
        val names = folder.split('/').filter { it.isNotEmpty() }
        val ignoreCase = isDeviceStorage(folder)
        names.forEachIndexed { level, name ->
            val part = wanted.getOrNull(level) ?: return false
            // From here on it matches at any depth.
            if ("**" in part) return globRegex(part.substringBefore("**") + "*", ignoreCase).matches(name)
            if (!globRegex(part, ignoreCase).matches(name)) return false
        }
        return wanted.size > names.size
    }

    /** The deepest folder that holds all of [targets], which are clean paths; `/` when they share none. */
    fun commonFolder(targets: List<AccessTarget>): String {
        val folders =
            targets.map { target ->
                val names = target.path.split('/').filter { it.isNotEmpty() }
                if (target.folder) names else names.dropLast(1)
            }
        val shared = folders.reduce { common, next -> common.zip(next).takeWhile { (a, b) -> a == b }.map { it.first } }
        return "/" + shared.joinToString("/")
    }

    /** Whether a rule's [pattern] can be saved: absolute, without `..`. */
    fun isValidPattern(pattern: String): Boolean = normalize(pattern.replace("*", "x")) != null

    private fun isWithin(
        path: String,
        root: String,
    ): Boolean = path == root || root == "/" || path.startsWith("$root/")

    /** [pattern] as a regex. Shared storage does not tell upper from lower case, so there a rule may not either. */
    private fun globRegex(
        pattern: String,
        ignoreCase: Boolean,
    ): Regex {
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
        return if (ignoreCase) Regex(out.toString(), RegexOption.IGNORE_CASE) else Regex(out.toString())
    }
}
