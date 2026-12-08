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
)

/**
 * Reads what the user picked for the composer, each with an image preview when it is an image.
 *
 * On the on-device runtime a type the model cannot take as a file part is copied into the chat's
 * workspace for the agent to read from disk; with no usable session folder it still lands in
 * `/workspace`. A remote runtime has no local mount to copy into, so what a model can read as text
 * is rewritten as text and binaries it cannot read are dropped, rather than failing the whole
 * prompt with "media type ... not supported".
 */
internal suspend fun importComposerAttachments(
    context: Context,
    uri: Uri,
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
        importer.importAll(uri).forEach { attachment ->
            if (workspaceDir != null) {
                // If the copy fails, fall back to sending the attachment as before.
                val guestPath =
                    workspaceDir
                        .takeIf { !AttachmentSupport.isModelSendable(attachment.mime, agent) }
                        ?.let { directory ->
                            runCatching { importer.writeToWorkspace(attachment, directory, runtimeWorkspaceRoot) }
                                .getOrNull()
                                ?.let { AttachmentSupport.guestWorkspacePath(it, runtimeWorkspaceRoot) }
                        }
                ready +=
                    if (guestPath != null) {
                        PreparedAttachment(attachment.copy(url = "", workspacePath = guestPath), preview = null)
                    } else {
                        PreparedAttachment(attachment, imagePreview(attachment))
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
        AttachmentImportOutcome(ready, dropped)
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
