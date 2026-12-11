package com.yugahashimoto.andcode.data.settings

/**
 * Saved prompts kept as files in a project's repository, so they travel with the project and are
 * tracked in git like the rest of it.
 *
 * Each prompt is one Markdown file in [DIRECTORY]: the file name is the command (`review-pr.md`
 * answers to `/review-pr`), an optional leading `---` block may hold a `description`, and the rest
 * of the file is the prompt, with the same `$ARGUMENTS` and `$1`..`$9` placeholders as a prompt saved
 * on the device. That is the layout Claude Code (`.claude/commands`) and OpenCode
 * (`.opencode/commands`) use for their own commands, so a file can be copied between the folders,
 * but this folder belongs to AndCode and works the same with every agent: the app expands the
 * prompt itself before sending it.
 */
object RepoPrompts {
    /** Where prompts live, relative to the project's root. */
    const val DIRECTORY = ".andcode/prompts"

    /** At most this many files are read, so a folder full of something else cannot stall a chat. */
    const val MAX_FILES = 100

    /** Files larger than this are skipped: a prompt is a paragraph or a page, not a document. */
    const val MAX_FILE_BYTES = 64 * 1024

    private const val EXTENSION = ".md"
    private const val FENCE = "---"
    private const val ID_PREFIX = "repo:"

    /** Whether [fileName] (a name, not a path) is one this folder treats as a prompt. */
    fun isPromptFile(fileName: String): Boolean =
        fileName.endsWith(EXTENSION, ignoreCase = true) &&
            !fileName.startsWith(".") &&
            SavedPrompt.normalizeName(fileName.dropLast(EXTENSION.length)).isNotEmpty()

    /** The path, relative to the project's root, of the file for a prompt named [name]. */
    fun pathFor(name: String): String = "$DIRECTORY/${SavedPrompt.normalizeName(name)}$EXTENSION"

    /**
     * The prompt in the file at [path] (relative to the project's root) holding [content], or null
     * when the name or the prompt text is empty.
     */
    fun parse(
        path: String,
        content: String,
    ): SavedPrompt? {
        val fileName = path.substringAfterLast('/')
        if (!isPromptFile(fileName)) return null
        val name = SavedPrompt.normalizeName(fileName.dropLast(EXTENSION.length))
        val (fields, body) = splitFrontMatter(content.replace("\r\n", "\n"))
        val text = body.trim()
        if (text.isEmpty()) return null
        return SavedPrompt(
            id = ID_PREFIX + path,
            name = name,
            text = text,
            description = fields["description"]?.takeIf(String::isNotBlank),
            source = path,
        )
    }

    /**
     * What the file for [prompt] should hold. The text alone, unless it starts with a `---` line,
     * which would be read back as a front matter block; an empty block in front keeps it as text.
     */
    fun fileContent(prompt: SavedPrompt): String {
        val text = prompt.text.trim()
        val body = if (text.lineSequence().first().trim() == FENCE) "$FENCE\n$FENCE\n$text" else text
        return "$body\n"
    }

    /**
     * The prompts the composer offers: the project's first, then the device's that the project does
     * not override. A project prompt wins a name clash because it is the one the project shares.
     */
    fun merge(
        device: List<SavedPrompt>,
        repo: List<SavedPrompt>,
    ): List<SavedPrompt> {
        if (repo.isEmpty()) return device
        val taken = repo.map(SavedPrompt::command).toSet()
        return repo + device.filterNot { it.command in taken }
    }

    /**
     * The `key: value` pairs of a leading `---` block and the text after it. A file that opens a
     * block without closing it is all text, so a prompt starting with a horizontal rule is not lost.
     */
    private fun splitFrontMatter(content: String): Pair<Map<String, String>, String> {
        val lines = content.lines()
        if (lines.firstOrNull()?.trim() != FENCE) return emptyMap<String, String>() to content
        val end = lines.drop(1).indexOfFirst { it.trim() == FENCE }
        if (end < 0) return emptyMap<String, String>() to content
        val fields =
            lines.subList(1, end + 1).mapNotNull { line ->
                val separator = line.indexOf(':')
                if (separator <= 0) return@mapNotNull null
                line.take(separator).trim() to line.substring(separator + 1).trim().trim('"', '\'')
            }.toMap()
        return fields to lines.drop(end + 2).joinToString("\n")
    }
}
