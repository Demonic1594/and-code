package com.yugahashimoto.andcode.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.util.decodeSampledBitmap
import com.yugahashimoto.andcode.feature.chat.COMPOSER_PREVIEW_MAX_DIMENSION
import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.local.AttachmentImporter
import com.yugahashimoto.andcode.runtime.local.AttachmentSupport
import com.yugahashimoto.andcode.runtime.local.RemoteAttachmentDecision
import com.yugahashimoto.andcode.runtime.local.VideoAttachmentHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** One imported attachment plus the preview bitmap shown in the composer, when it has one. */
internal data class PreparedAttachment(
    val attachment: PromptAttachment,
    val preview: Bitmap?,
)

/** Attachments ready to add and the filenames a remote runtime refused as unreadable. */
internal data class AttachmentImportOutcome(
    val ready: List<PreparedAttachment>,
    val droppedFilenames: List<String>,
    /** Picked documents that could not be read at all. */
    val failedCount: Int = 0,
)

/**
 * Reads what the user picked for the composer, each with an image preview when it is an image.
 *
 * On the on-device runtime every attachment is also copied into the chat's workspace so the agent
 * can open it with its own tools, and a type the model cannot take as a file part is sent only by
 * that path; with no usable session folder it still lands in `/workspace`. A remote runtime has
 * no local mount to copy into, so what a model can read as text is rewritten as text and binaries
 * it cannot read are dropped, rather than failing the whole prompt with "media type ... not
 * supported".
 */
internal suspend fun importComposerAttachments(
    context: Context,
    uris: List<Uri>,
    workspacePath: String?,
    localRuntime: Boolean,
    agent: LocalAgent?,
): AttachmentImportOutcome =
    withContext(Dispatchers.IO) {
        val importer = AttachmentImporter(context)
        val runtimeWorkspaceRoot = File(context.filesDir, "runtime/workspace")
        val workspaceDir =
            if (localRuntime) AttachmentSupport.localAttachmentDirectory(workspacePath, runtimeWorkspaceRoot) else null
        val ready = mutableListOf<PreparedAttachment>()
        val dropped = mutableListOf<String>()
        var failed = 0
        // One unreadable document must not lose the others picked with it.
        val imported =
            uris.flatMap { uri ->
                runCatching { importer.importAll(uri) }
                    .onFailure { error ->
                        failed++
                        android.util.Log.w("ComposerAttachments", "Failed to attach file", error)
                    }.getOrDefault(emptyList())
            }
        imported.forEach { attachment ->
            if (workspaceDir != null) {
                // Every attachment also lands in the workspace so the agent can open it with its own
                // tools: an image it is asked to edit (upstream issue #642), or a PDF the model cannot
                // read inline (upstream issue #644). A MIME the provider rejects as a file part (zip,
                // binaries, ...) is sent only by path; images and PDFs still go inline as well. If the
                // copy fails, fall back to sending the attachment as before.
                val sendInline = AttachmentSupport.isModelSendable(attachment.mime, agent)
                val guestPath =
                    runCatching { importer.writeToWorkspace(attachment, workspaceDir, runtimeWorkspaceRoot) }
                        .getOrNull()
                        ?.let { AttachmentSupport.guestWorkspacePath(it, runtimeWorkspaceRoot) }
                ready +=
                    when {
                        guestPath == null -> PreparedAttachment(attachment, imagePreview(attachment))
                        sendInline ->
                            PreparedAttachment(attachment.copy(workspacePath = guestPath), imagePreview(attachment))
                        else -> PreparedAttachment(attachment.copy(url = "", workspacePath = guestPath), preview = null)
                    }
            } else {
                when (val decision = AttachmentSupport.remoteAttachment(attachment)) {
                    is RemoteAttachmentDecision.SendAsIs ->
                        ready += PreparedAttachment(decision.attachment, imagePreview(decision.attachment))
                    is RemoteAttachmentDecision.SendAsText -> ready += PreparedAttachment(decision.attachment, preview = null)
                    is RemoteAttachmentDecision.Drop -> dropped += decision.filename
                }
            }
        }
        AttachmentImportOutcome(ready, dropped, failed)
    }

/** A small bitmap of an image attachment for the composer, or null for anything else. */
private fun imagePreview(attachment: PromptAttachment): Bitmap? {
    if (!VideoAttachmentHelper.isImageMime(attachment.mime)) return null
    return runCatching {
        val base64 = attachment.url.substringAfter("base64,", missingDelimiterValue = "")
        if (base64.isEmpty()) return@runCatching null
        decodeSampledBitmap(Base64.decode(base64, Base64.DEFAULT), COMPOSER_PREVIEW_MAX_DIMENSION)
    }.getOrNull()
}
