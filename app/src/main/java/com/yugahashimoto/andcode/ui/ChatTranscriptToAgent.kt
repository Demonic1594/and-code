package com.yugahashimoto.andcode.ui

import android.content.Context
import android.widget.Toast
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.feature.chat.ChatMessage
import com.yugahashimoto.andcode.feature.chat.TranscriptChat
import com.yugahashimoto.andcode.feature.chat.TranscriptToAgent
import com.yugahashimoto.andcode.feature.chat.chatTranscriptMarkdown
import com.yugahashimoto.andcode.feature.chat.inlineTranscript
import com.yugahashimoto.andcode.feature.chat.transcriptLabels
import com.yugahashimoto.andcode.feature.chat.writeChatTranscript
import com.yugahashimoto.andcode.feature.chat.writeWorkspaceTranscript
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.local.AttachmentSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The chat menu's two ways to give the agent the chat's transcript, for the chat whose workspace is
 * [workspacePath] on [runtime]. Both build and write it off the main thread: with every tool result
 * in it, a long chat runs to megabytes.
 *
 * Attached, it goes the way a picked file does: a copy in the chat's workspace on this phone, text
 * (cut to its latest part) for a remote runtime. Read by the agent itself, the whole of it is saved
 * in the workspace and the composer gets a prompt that names the file; offered only on this phone,
 * where the agent can open what the app writes.
 */
internal fun transcriptToAgent(
    context: Context,
    scope: CoroutineScope,
    runtime: RuntimeTarget?,
    workspacePath: String?,
    addAttachment: (PromptAttachment) -> Unit,
): TranscriptToAgent {
    val local = runtime?.kind == BackendKind.LOCAL
    return TranscriptToAgent(
        attach = { title, messages ->
            scope.launch {
                runCatching {
                    val uri =
                        withContext(Dispatchers.IO) {
                            val markdown = chatTranscriptMarkdown(title, messages, transcriptLabels(context))
                            val sent =
                                if (local) markdown else inlineTranscript(markdown, context.getString(R.string.transcript_start_left_out))
                            writeChatTranscript(context, title, sent)
                        }
                    importComposerAttachments(context, listOf(uri), workspacePath, local, runtime?.agent)
                }.onSuccess { outcome ->
                    outcome.ready.forEach { addAttachment(it.attachment) }
                    toast(context, if (outcome.ready.isEmpty()) R.string.attachment_load_failed else R.string.chat_transcript_attached)
                }.onFailure { toast(context, R.string.attachment_load_failed) }
            }
        },
        agentReads =
            { chat: TranscriptChat, messages: List<ChatMessage>, onSaved: (String) -> Boolean ->
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val root = File(context.filesDir, "runtime/workspace")
                            val project = AttachmentSupport.localAttachmentDirectory(workspacePath, root)
                            val markdown = chatTranscriptMarkdown(chat.title, messages, transcriptLabels(context))
                            val file = writeWorkspaceTranscript(root, project, chat, markdown)
                            checkNotNull(AttachmentSupport.guestWorkspacePath(file, root))
                        }
                    }.onSuccess { path ->
                        // No toast once the user has moved to another chat: the prompt it
                        // describes did not go into that chat's message.
                        if (onSaved(context.getString(R.string.chat_transcript_read_prompt, path))) {
                            toast(context, R.string.chat_transcript_saved_for_agent)
                        }
                    }.onFailure { toast(context, R.string.attachment_load_failed) }
                }
                Unit
            }.takeIf { local },
    )
}

private fun toast(
    context: Context,
    message: Int,
) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
