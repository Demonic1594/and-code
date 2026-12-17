package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What the chat opens over itself to look at, for [ChatViewModel]: the diff behind a tapped changes
 * card, from the runtime or else from the turn's snapshots in [restorePoints], and the preview of an
 * artifact the agent wrote. Launches on the view model's scope and writes into its state.
 */
internal class ChatPreviews(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    private val turnSnapshots: TurnSnapshots?,
    private val restorePoints: RestorePoints,
) {
    fun openPatchDiff(patch: ChatPart.Patch) {
        uiState.update { it.copy(patchDiff = PatchDiffState.Loading(patch.id, patch.files)) }
        val currentBackend = backend
        val sessionId = uiState.value.sessionId
        val runtime = currentBackend as? RuntimeTarget
        val diffCapable = runtime?.capabilities?.diffCapable == true
        if (sessionId == null || (!diffCapable && turnSnapshots == null)) {
            // With nothing to ask, the edits the agent reported are all there is.
            val reported = reportedEdits(patch)
            uiState.update {
                it.copy(
                    patchDiff =
                        if (reported.isEmpty()) {
                            PatchDiffState.Unavailable(patch.id, patch.files)
                        } else {
                            PatchDiffState.Loaded(patch.id, patch.files, reported)
                        },
                )
            }
            return
        }
        val directory = uiState.value.sessionDirectory
        scope.launch {
            // The runtime's own diff when it has one; otherwise, or when it has nothing to say (a
            // folder that is not a git repository), the turn's snapshots.
            val fromRuntime =
                if (diffCapable) {
                    snapshotCall(emptyList()) { runtime?.sessionDiff(sessionId, directory, patch.messageId).orEmpty() }
                } else {
                    emptyList()
                }
            val recorded = fromRuntime.ifEmpty { restorePoints.snapshotChanges(sessionId, patch) }
            // Files neither had (outside any repository, or in a folder no snapshot covers) come
            // from the edits the agent reported itself, then from the git repository each is in,
            // and last from what an overwrite wrote, which shows the file but not what it replaced.
            val (whole, reported) = reportedEdits(patch).partition { it.status == WRITTEN_WHOLE }
            val withReported = recorded + missingFrom(recorded, reported, patch.files)
            val withRepository =
                withReported +
                    missingFrom(
                        withReported,
                        if (coversAll(
                                withReported,
                                patch.files,
                            )
                        ) {
                            emptyList()
                        } else {
                            currentBackend?.let { repositoryChanges(it, patch.files) }.orEmpty()
                        },
                        patch.files,
                    )
            val changes = withRepository + missingFrom(withRepository, whole, patch.files)
            // A dialog dismissed and reopened on a different patch while this fetch was still in
            // flight must not have its answer land on the wrong card.
            uiState.update {
                if (it.patchDiff?.partId != patch.id) return@update it
                it.copy(
                    patchDiff =
                        if (changes.isEmpty()) {
                            PatchDiffState.Unavailable(patch.id, patch.files)
                        } else {
                            PatchDiffState.Loaded(patch.id, patch.files, changes)
                        },
                )
            }
        }
    }

    /**
     * The edits the agent reported for [patch]'s turn (OpenCode 2.x sends each edited file's text
     * before and after), one change per file: a file edited more than once shows every edit's hunks
     * in order, from the last overwrite on.
     */
    private fun reportedEdits(patch: ChatPart.Patch): List<OpenCodeFileChange> {
        val messages = uiState.value.messages
        val start = messages.indexOfFirst { it.id == patch.messageId }
        if (start < 0) return emptyList()
        val byFile = linkedMapOf<String, OpenCodeFileChange>()
        messages
            .drop(start)
            .takeWhile { !it.isUser }
            .flatMap { it.parts }
            .filterIsInstance<ChatPart.Tool>()
            .flatMap { it.edits }
            .forEach { edit ->
                val earlier = byFile[edit.displayPath]
                byFile[edit.displayPath] =
                    // An overwrite replaces whatever the file had, earlier edits included.
                    if (earlier == null || edit.status == WRITTEN_WHOLE) {
                        edit
                    } else {
                        earlier.copy(
                            patch =
                                earlier.patch.orEmpty() +
                                    edit.patch.orEmpty().lineSequence().dropWhile {
                                        !it.startsWith(
                                            "@@",
                                        )
                                    }.joinToString("\n"),
                            added = earlier.added + edit.added,
                            removed = earlier.removed + edit.removed,
                        )
                    }
            }
        return changesForPatch(byFile.values.toList(), patch.files)
    }

    /**
     * The edited files' changes from the git repository each one is in, for a chat whose folder is
     * not itself a repository but holds one (a clone in `/workspace/deno` of a chat in
     * `/workspace`). Neither the runtime's diff of the chat's folder nor the turn snapshots, which
     * leave nested repositories to their own git, have them. This is the work tree against HEAD,
     * which for a fresh clone is what the agent changed.
     */
    private suspend fun repositoryChanges(
        backend: OpenCodeBackend,
        files: List<String>,
    ): List<OpenCodeFileChange> {
        val folders =
            files
                .filter { it.startsWith("/") }
                .map { it.substringBeforeLast('/').ifEmpty { "/" } }
                .distinct()
                .take(MAX_REPOSITORY_LOOKUPS)
        val found = linkedMapOf<String, OpenCodeFileChange>()
        for (folder in folders) {
            val diff = snapshotCall(emptyList()) { backend.vcsDiff(folder) }
            changesForPatch(diff, files).forEach { change -> found.putIfAbsent(change.displayPath, change) }
            if (found.size >= files.size) break
        }
        return found.values.toList()
    }

    /** Bumped by every [openArtifact], so only the latest read fills the preview. */
    private var artifactRequest = 0L

    fun openArtifact(artifact: Artifact.File) {
        val request = ++artifactRequest
        uiState.update { it.copy(artifactPreview = ArtifactPreviewState.Loading(artifact)) }
        val currentBackend = backend
        val directory = uiState.value.sessionDirectory ?: uiState.value.selectedWorkspacePath
        if (currentBackend == null || directory == null) {
            uiState.update { it.copy(artifactPreview = ArtifactPreviewState.Failed(artifact, null)) }
            return
        }
        scope.launch {
            val read = artifactReadPair(artifact.path, directory)
            val result = runCatching { currentBackend.readFile(read.first, read.second) }
            uiState.update {
                // Dismissed, or another artifact opened, while the file was on its way. An equal
                // one opened since is a newer read's to fill: the same file read again, or another
                // workspace's file at the same relative path.
                if (request != artifactRequest || it.artifactPreview?.artifact != artifact) return@update it
                it.copy(
                    artifactPreview =
                        result.fold(
                            onSuccess = { file ->
                                ArtifactPreviewState.Loaded(
                                    artifact = artifact,
                                    content = file.content,
                                    base64 = file.encoding == "base64" || file.type == "binary",
                                )
                            },
                            // The runtime's own words when it has some; otherwise the screen says it.
                            onFailure = { error -> ArtifactPreviewState.Failed(artifact, error.message?.takeIf { it.isNotBlank() }) },
                        ),
                )
            }
        }
    }

    fun dismissArtifact() {
        uiState.update { it.copy(artifactPreview = null) }
    }

    fun dismissPatchDiff() {
        uiState.update { it.copy(patchDiff = null) }
    }
}

/** At most this many folders of a changes card are asked for their repository's diff: one git call each. */
private const val MAX_REPOSITORY_LOOKUPS = 8

/** Whether [changes] has a change for every one of [files]. */
private fun coversAll(
    changes: List<OpenCodeFileChange>,
    files: List<String>,
): Boolean = files.isNotEmpty() && files.all { file -> changesForPatch(changes, listOf(file)).isNotEmpty() }

/** The changes in [more] for files of [files] that [have] has none for. */
private fun missingFrom(
    have: List<OpenCodeFileChange>,
    more: List<OpenCodeFileChange>,
    files: List<String>,
): List<OpenCodeFileChange> {
    if (more.isEmpty()) return emptyList()
    val missing = files.filter { file -> changesForPatch(have, listOf(file)).isEmpty() }
    val known = have.map { it.displayPath }.toSet()
    return when {
        files.isEmpty() -> more.filter { it.displayPath !in known }
        // Every file is had: an empty list would read as "no filter" and let all of [more] in.
        missing.isEmpty() -> emptyList()
        else -> changesForPatch(more, missing)
    }
}
