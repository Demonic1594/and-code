package com.yugahashimoto.andcode.feature.chat

import androidx.compose.runtime.staticCompositionLocalOf
import com.yugahashimoto.andcode.core.localServerUrls
import com.yugahashimoto.andcode.runtime.local.SupervisedProcess
import com.yugahashimoto.andcode.runtime.local.SupervisedStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What the app can show an artifact as, rather than as source text. */
enum class ArtifactKind { HTML, SVG, MARKDOWN, IMAGE }

/**
 * Something an agent produced in a chat that can be looked at rather than read: a web page, a
 * drawing, a document or a picture it wrote, or a local server it started (a dev server's
 * `http://localhost:5173`). The app's answer to the artifacts of desktop chat apps.
 */
sealed interface Artifact {
    val key: String

    data class File(
        val path: String,
        val kind: ArtifactKind,
    ) : Artifact {
        override val key: String get() = "file:$path"
        val name: String get() = path.substringAfterLast('/')
    }

    data class Server(
        val url: String,
        /** The name it runs under when AndCode keeps it running (`andcode-run`), else null. */
        val name: String? = null,
    ) : Artifact {
        override val key: String get() = "server:$url"
    }
}

private val PREVIEWABLE =
    mapOf(
        "html" to ArtifactKind.HTML,
        "htm" to ArtifactKind.HTML,
        "svg" to ArtifactKind.SVG,
        "md" to ArtifactKind.MARKDOWN,
        "markdown" to ArtifactKind.MARKDOWN,
        "png" to ArtifactKind.IMAGE,
        "jpg" to ArtifactKind.IMAGE,
        "jpeg" to ArtifactKind.IMAGE,
        "gif" to ArtifactKind.IMAGE,
        "webp" to ArtifactKind.IMAGE,
    )

/** How [path] can be previewed, or null when it is only source to read. */
fun artifactKindOf(path: String): ArtifactKind? = PREVIEWABLE[path.substringAfterLast('.', "").lowercase()]

// The keys a file tool's input names its file by: OpenCode's `filePath`, Claude Code's `file_path`,
// Antigravity's `TargetFile`, and a plain `path`.
private val TOOL_FILE_PATH_KEYS = listOf("filePath", "file_path", "TargetFile", "targetFile", "target_file", "path")

// The lines an `apply_patch` patch names the files it creates, changes or moves a file to by.
private val PATCH_FILE_LINE = Regex("""^\*\*\* (Add File|Update File|Move to): (.+)$""", RegexOption.MULTILINE)

/**
 * The files a tool call wrote, or empty when [toolName] does not write files. Covers the agents' own
 * writing tools ([WRITING_TOOLS]) and AndCode's built-in `files_edit` and `files_apply_patch` under
 * any agent's prefix (`and-code-files_files_edit`, `mcp__and-code-files__files_edit`). The built-in
 * scoped rewrites (`files_structural_replace`, `files_rename_symbol`) name only a folder, so they
 * report no files here.
 */
internal fun writtenFilePaths(
    toolName: String,
    input: JsonElement?,
): List<String> {
    val name = toolName.lowercase()
    val args = input as? JsonObject
    return when {
        name.isBuiltInTool("files_edit") ->
            if (args.isDryRun()) {
                emptyList()
            } else {
                (args?.get("edits") as? JsonArray)
                    ?.mapNotNull { edit -> (edit as? JsonObject)?.get("path").stringOrNull() }
                    ?.distinct()
                    .orEmpty()
            }
        name.isBuiltInTool("files_apply_patch") ->
            if (args.isDryRun()) {
                emptyList()
            } else {
                val base = args?.get("path").stringOrNull()?.trimEnd('/')?.takeIf { it.isNotEmpty() && it != "." }
                args?.get("patch").stringOrNull()?.let(::unifiedDiffFilePaths).orEmpty()
                    .map { path -> if (base == null || path.startsWith("/")) path else "$base/$path" }
            }
        name in WRITING_TOOLS -> toolFilePaths(input)
        else -> emptyList()
    }
}

// AndCode's own file tools, as OpenCode (`and-code-files_files_edit`) and Claude Code
// (`mcp__and-code-files__files_edit`) name them, or bare.
private fun String.isBuiltInTool(tool: String): Boolean =
    this == tool || this == "and-code-files_$tool" || this == "mcp__and-code-files__$tool"

// A preview (`dry_run`) writes nothing.
private fun JsonObject?.isDryRun(): Boolean = this?.get("dry_run").let { it is JsonPrimitive && it.contentOrNull?.lowercase() == "true" }

// Each file a unified diff writes, or deletes when it writes /dev/null. A file header is a `--- `
// line directly followed by a `+++ ` line outside a hunk, so a hunk's own lines are never read as
// one; `a/` and `b/` are dropped only when every header carries them, as git writes them.
private fun unifiedDiffFilePaths(patch: String): List<String> {
    val pairs = mutableListOf<Pair<String, String>>()
    var inHunk = false
    val lines = patch.lines()
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        when {
            line.startsWith("diff ") -> inHunk = false
            line.startsWith("@@") -> inHunk = true
            !inHunk && line.startsWith("--- ") && lines.getOrNull(index + 1)?.startsWith("+++ ") == true -> {
                pairs += line.diffHeaderPath() to lines[index + 1].diffHeaderPath()
                index++
            }
            inHunk && line.startsWith("--- ") && lines.getOrNull(index + 1)?.startsWith("+++ ") == true &&
                lines.getOrNull(index + 2)?.startsWith("@@") == true -> {
                // The next file's header right after a hunk, with no `diff` line between.
                pairs += line.diffHeaderPath() to lines[index + 1].diffHeaderPath()
                index++
                inHunk = false
            }
        }
        index++
    }
    val names = pairs.flatMap { listOf(it.first, it.second) }.filter { it != "/dev/null" }
    val prefixed = names.isNotEmpty() && names.all { it.startsWith("a/") || it.startsWith("b/") }
    return pairs
        .mapNotNull { (old, new) -> if (new == "/dev/null") old.takeIf { it != "/dev/null" } else new }
        .map { if (prefixed) it.substring(2) else it }
        .filter { it.isNotEmpty() }
        .distinct()
}

private fun String.diffHeaderPath(): String = substring(4).substringBefore('\t').trim()

/**
 * The files a tool's raw [input] names: a file tool's path key, each entry of a Codex file change's
 * list, or each file an `apply_patch` patch adds or updates. Read from the input as the runtime sent
 * it, since what a [ChatPart.Tool] keeps as its input is text formatted for display.
 */
internal fun toolFilePaths(input: JsonElement?): List<String> =
    when (input) {
        is JsonObject ->
            TOOL_FILE_PATH_KEYS.firstNotNullOfOrNull { key -> input[key].stringOrNull() }?.let(::listOf)
                ?: listOf("patchText", "patch", "input")
                    .firstNotNullOfOrNull { key -> input[key].stringOrNull() }
                    ?.let(::patchFilePaths)
                    .orEmpty()
        is JsonArray -> input.mapNotNull { change -> (change as? JsonObject)?.let(::codexChangedPath) }
        is JsonPrimitive -> input.stringOrNull()?.let(::patchFilePaths).orEmpty()
        else -> emptyList()
    }

// A moved file is only where it was moved to: its old path no longer exists to preview.
private fun patchFilePaths(patch: String): List<String> {
    val paths = mutableListOf<String>()
    PATCH_FILE_LINE.findAll(patch).forEach { match ->
        val path = match.groupValues[2].trim()
        if (path.isEmpty()) return@forEach
        if (match.groupValues[1] == "Move to" && paths.isNotEmpty()) paths.removeAt(paths.lastIndex)
        paths += path
    }
    return paths
}

/**
 * Where a Codex file change leaves its file, or null when it deletes it. Its `kind` is either a bare
 * name or an object whose `type` names it, and an update that moves the file says where in
 * `move_path` (or `movePath`).
 */
private fun codexChangedPath(change: JsonObject): String? {
    val kind = change["kind"]
    val kindName = (kind as? JsonObject)?.get("type").stringOrNull() ?: kind.stringOrNull()
    if (kindName == "delete") return null
    val movedTo = (kind as? JsonObject)?.let { it["move_path"].stringOrNull() ?: it["movePath"].stringOrNull() }
    return movedTo ?: change["path"].stringOrNull()
}

private fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

// Every runtime's names for a tool that writes files: OpenCode's and Claude Code's, Codex's `patch`,
// and Antigravity's.
internal val WRITING_TOOLS =
    setOf(
        "write",
        "edit",
        "multiedit",
        "patch",
        "apply_patch",
        "notebookedit",
        "str_replace_based_edit_tool",
        "str_replace_editor",
        "create_file",
        "write_to_file",
        "replace_file_content",
        "multi_replace_file_content",
    )

/**
 * Everything previewable the agent produced in [messages], newest first and each once: files it
 * wrote or changed that can be shown as what they are, and local servers it mentioned or started.
 * Only the assistant's side counts: a URL the user pasted is not something the agent made.
 */
fun collectArtifacts(messages: List<ChatMessage>): List<Artifact> {
    val found = LinkedHashMap<String, Artifact>()

    fun add(artifact: Artifact) {
        // Re-adding moves it to the end, so a file written again counts as recent.
        found.remove(artifact.key)
        found[artifact.key] = artifact
    }

    messages.filterNot { it.isUser }.forEach { message ->
        message.parts.forEach { part ->
            when (part) {
                is ChatPart.Patch -> part.files.forEach { path -> artifactKindOf(path)?.let { add(Artifact.File(path, it)) } }
                is ChatPart.Tool -> {
                    part.filePaths.forEach { path -> artifactKindOf(path)?.let { add(Artifact.File(path, it)) } }
                    part.output?.let { output -> localServerUrls(output).forEach { add(Artifact.Server(it)) } }
                }
                is ChatPart.Text -> localServerUrls(part.text).forEach { add(Artifact.Server(it)) }
                else -> Unit
            }
        }
    }
    return found.values.reversed()
}

/**
 * [path] relative to [directory] when it lies inside it - the shape the runtime's file read takes -
 * and unchanged otherwise.
 */
fun workspaceRelativePath(
    path: String,
    directory: String?,
): String {
    val root = directory?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return path
    return if (path.startsWith("$root/")) path.removePrefix("$root/") else path
}

/**
 * The directory and path [com.yugahashimoto.andcode.runtime.OpenCodeBackend.readFile] should use
 * for an artifact found at [artifactPath] in a chat working under [workspacePath].
 *
 * Inside the workspace that is ([workspacePath], the relative path), as always. An artifact the
 * agent wrote *outside* it (`/tmp/…`) cannot be read that way: the disk-backed runtimes resolve a
 * path that escapes their root and answer "File not found", and OpenCode's server answers a 500
 * instead of a 404 (issue #36). The file's own folder plus its name is exactly the pair the file
 * explorer sends when it browses that folder, so every backend serves it. A path that is neither
 * inside the workspace nor absolute cannot name a folder, and is passed through untouched.
 */
internal fun artifactReadPair(
    artifactPath: String,
    workspacePath: String,
): Pair<String, String> {
    val relative = workspaceRelativePath(artifactPath, workspacePath)
    val root = workspacePath.trimEnd('/').ifEmpty { "/" }
    if (relative != artifactPath) return root to relative
    if (!artifactPath.startsWith("/")) return root to relative
    val name = artifactPath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return root to relative
    val parent = artifactPath.removeSuffix(name).trimEnd('/').ifEmpty { "/" }
    return parent to name
}

/** The artifact preview, from opening through the file being read. */
sealed interface ArtifactPreviewState {
    val artifact: Artifact.File

    data class Loading(
        override val artifact: Artifact.File,
    ) : ArtifactPreviewState

    data class Loaded(
        override val artifact: Artifact.File,
        val content: String,
        /** True when [content] is base64 - a picture, not text. */
        val base64: Boolean,
    ) : ArtifactPreviewState

    data class Failed(
        override val artifact: Artifact.File,
        /** What the runtime said, or null when there was no workspace to read from. */
        val message: String?,
    ) : ArtifactPreviewState
}

/** The processes AndCode keeps running (`andcode-run`), for the artifacts list; empty where unknown. */
val LocalSupervisedProcesses = staticCompositionLocalOf<List<SupervisedProcess>> { emptyList() }

private val URL_PORT = Regex("""^https?://(?:\[[^\]]+\]|[^/:\[]+):(\d+)""", RegexOption.IGNORE_CASE)

/**
 * [artifacts] with the servers AndCode keeps running first, under their names: each running one
 * with a port, once per port. A server the chat mentioned on the same port is that one, so it is
 * listed once, as the kept one, at the address the chat gave (which keeps an `https` scheme and a
 * path); one never mentioned is at `http://localhost:PORT`. Stopped, exited and crashed processes
 * have nothing to open and are left out.
 */
fun withSupervised(
    artifacts: List<Artifact>,
    processes: List<SupervisedProcess>,
): List<Artifact> {
    val running =
        processes
            .filter { it.status == SupervisedStatus.RUNNING || it.status == SupervisedStatus.RESTARTING }
            .filter { it.port != null }
            // Two processes can report the same port; the list needs one entry (and key) per port.
            .distinctBy { it.port }
    if (running.isEmpty()) return artifacts
    val mentionedByPort =
        artifacts
            .filterIsInstance<Artifact.Server>()
            .mapNotNull { server -> portOf(server.url)?.let { it to server.url } }
            // The list is newest first; the newest mention of a port is the one to open.
            .distinctBy { it.first }
            .toMap()
    val kept =
        running.map { process ->
            val port = requireNotNull(process.port)
            Artifact.Server(mentionedByPort[port] ?: "http://localhost:$port", process.spec.name)
        }
    val keptPorts = running.mapNotNull { it.port }.toSet()
    val others = artifacts.filterNot { it is Artifact.Server && portOf(it.url) in keptPorts }
    return kept + others
}

private fun portOf(url: String): Int? = URL_PORT.find(url)?.groupValues?.get(1)?.toIntOrNull()
