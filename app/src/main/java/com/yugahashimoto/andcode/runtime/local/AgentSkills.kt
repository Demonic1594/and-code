package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import java.io.File
import java.io.IOException

/** Asset folder holding one `<name>/SKILL.md` per skill the app installs for its agents. */
internal const val AGENT_SKILLS_ASSET_DIR = "agent-skills"

/**
 * Where each agent looks for the user's own skills, one `<name>/SKILL.md` per skill. An agent
 * reads only a skill's name and description up front and the rest when a task needs it, which is
 * what keeps the always-loaded agent context short.
 *
 * When a folder here changes, keep the old one in [isManagedSkillPath] as a legacy folder (never
 * written to): otherwise its sidecar rows are dropped on read, and the copies AndCode left there
 * are never removed.
 */
private val AGENT_SKILL_FOLDERS =
    listOf(
        // Claude Code. OpenCode reads this folder too, so its own (~/.config/opencode/skills) is left
        // out: it adds nothing, and a copy there would be one more to keep in step.
        "root/.claude/skills",
        // Codex. Its source calls $CODEX_HOME/skills deprecated and reads ~/.agents/skills as the
        // user folder. OpenCode reads this one too, after ~/.claude/skills, and a skill of the same
        // name there replaces the earlier one rather than being listed twice.
        "root/.agents/skills",
        // Antigravity's global skills folder.
        "root/.gemini/config/skills",
    )

/** The same guides without their front matter, for an agent that has no skills support. */
internal const val AGENT_GUIDES_FOLDER = "root/.config/and-code/guides"

/**
 * Most skill rows read back from the written-hashes sidecar: room for 16 skills at four paths each.
 * A test keeps the bundled skills within it.
 */
internal const val MAX_SKILL_ROWS = 64

/** The paths [skillTargets] writes for each skill. */
internal val PATHS_PER_SKILL = AGENT_SKILL_FOLDERS.size + 1

private const val MAX_SKILL_NAME_LENGTH = 64
private val SKILL_NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")
private const val FRONT_MATTER_FENCE = "---\n"

internal class BundledSkill(
    val name: String,
    val text: ByteArray,
)

/** A skill name as the Agent Skills format allows it: lowercase words joined by single hyphens. */
internal fun isSkillName(name: String): Boolean = name.length <= MAX_SKILL_NAME_LENGTH && SKILL_NAME.matches(name)

/**
 * The skills bundled under [AGENT_SKILLS_ASSET_DIR], by name. Null when any of them cannot be read:
 * the installer then leaves every skill as it is, rather than take a skill it failed to read for
 * one this version no longer ships and delete it.
 */
internal fun readBundledSkills(context: Context): List<BundledSkill>? =
    try {
        context.assets
            .list(AGENT_SKILLS_ASSET_DIR)
            .orEmpty()
            .filter(::isSkillName)
            .sorted()
            .map { name -> BundledSkill(name, context.assets.open("$AGENT_SKILLS_ASSET_DIR/$name/SKILL.md").use { it.readBytes() }) }
    } catch (e: IOException) {
        null
    }

/** Every path [skills] are installed at, relative to the rootfs, with the bytes that belong there. */
internal fun skillTargets(skills: List<BundledSkill>): Map<String, ByteArray> =
    buildMap {
        skills.forEach { skill ->
            AGENT_SKILL_FOLDERS.forEach { folder -> put("$folder/${skill.name}/SKILL.md", skill.text) }
            put("$AGENT_GUIDES_FOLDER/${skill.name}.md", withoutFrontMatter(skill.text))
        }
    }

/** [text] without the `---` front matter at its start, when it has one. */
internal fun withoutFrontMatter(text: ByteArray): ByteArray {
    val string = text.toString(Charsets.UTF_8)
    if (!string.startsWith(FRONT_MATTER_FENCE)) return text
    val end = string.indexOf("\n$FRONT_MATTER_FENCE", startIndex = FRONT_MATTER_FENCE.length - 1)
    if (end < 0) return text
    return string.substring(end + FRONT_MATTER_FENCE.length + 1).trimStart('\n').toByteArray(Charsets.UTF_8)
}

/** True when [path] has exactly the shape of a path [skillTargets] writes. */
internal fun isManagedSkillPath(path: String): Boolean = skillFolderOf(path) != null || guideNameOf(path) != null

/** The `<folder>/<name>` folder a skill path is in; null for anything else, guides included. */
private fun skillFolderOf(path: String): String? =
    AGENT_SKILL_FOLDERS.firstNotNullOfOrNull { folder ->
        val name = path.removePrefix("$folder/").removeSuffix("/SKILL.md")
        "$folder/$name".takeIf { isSkillName(name) && path == "$folder/$name/SKILL.md" }
    }

private fun guideNameOf(path: String): String? {
    val name = path.removePrefix("$AGENT_GUIDES_FOLDER/").removeSuffix(".md")
    return name.takeIf { isSkillName(it) && path == "$AGENT_GUIDES_FOLDER/$it.md" }
}

/**
 * Removes the skills and guides an earlier version installed and this one no longer ships: the
 * skill rows of [writtenHashes] whose path is not in [shipped].
 *
 * A file is deleted only while it still holds what AndCode wrote there (its hash, by [hashOf], is
 * the row's); one the user changed is kept and no longer tracked. The skill's folder goes too once
 * nothing else is in it. A file that cannot be read for a moment keeps its row, so the next start
 * tries again; one refused outright (a link, a folder, too large) cannot be what AndCode wrote, so
 * its row is dropped.
 *
 * @return true when [writtenHashes] changed.
 */
internal fun removeUnshippedSkills(
    rootfs: File,
    shipped: Set<String>,
    writtenHashes: MutableMap<String, String>,
    hashOf: (ByteArray) -> String,
): Boolean {
    val unshipped = writtenHashes.keys.filter { it !in shipped && isManagedSkillPath(it) }
    unshipped.forEach { path ->
        try {
            val current = GuestFiles.readBytes(rootfs, path)
            if (current != null && hashOf(current) == writtenHashes[path]) GuestFiles.delete(rootfs, path)
            skillFolderOf(path)?.let { GuestFiles.deleteEmptyFolder(rootfs, it) }
            writtenHashes.remove(path)
        } catch (refused: GuestPathRefusedException) {
            writtenHashes.remove(path)
        } catch (e: IOException) {
            // Keep the row; see the KDoc.
        }
    }
    return unshipped.any { it !in writtenHashes }
}
