package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The read-only subagent view for [ChatViewModel]: opening a subagent (an external Codex thread
 * as its own session, a Claude `Task`/`Agent` run inline from the parent's parts), returning to the
 * parent, and finding the parent of a session opened from anywhere else. Launches on the view
 * model's scope and writes into its state.
 *
 * Opening a session stays in the view model; this calls it through [openSession], and hands a
 * parent idle held back while a subagent was shown inline to [settleIdle].
 */
internal class ChatSubagentView(
    private val backend: OpenCodeBackend?,
    private val scope: CoroutineScope,
    private val uiState: MutableStateFlow<ChatUiState>,
    /** Title of a Claude subagent view whose run names no description or type. */
    private val defaultTitle: String,
    private val openSession: (
        sessionId: String,
        title: String,
        parent: ParentSessionRef?,
        directory: String?,
        readOnly: Boolean,
    ) -> Unit,
    private val settleIdle: (sessionId: String) -> Unit,
) {
    /**
     * Tool call id of the Claude subagent currently shown inline in read-only mode, or null when
     * viewing a normal session or an external Codex subagent thread.
     */
    private var inlineSubagentCallId: String? = null

    /**
     * The parent chat's run state while a Claude subagent is shown inline: whether it was running
     * when the subagent opened, and whether its turn ended meanwhile. The idle is held back until
     * the parent is shown again, since its work (draining queued prompts, refreshing usage) acts
     * on the parent and a read-only view would drop a queued prompt.
     */
    private var parentRunStateBeforeInline: Pair<Boolean, Boolean>? = null
    private var parentIdledWhileInline = false

    /** Whether a Claude subagent is shown inline, drawn from the parent's parts under its id. */
    val isInline: Boolean get() = inlineSubagentCallId != null

    /** Leaves the inline view without returning to the parent: another chat is being opened. */
    fun forgetInline() {
        inlineSubagentCallId = null
    }

    /** Opens a subagent session started by the open chat, remembering the session to return to. */
    fun openSubagentSession(
        sessionId: String,
        title: String,
        directory: String?,
        readOnly: Boolean,
    ) {
        val current = uiState.value
        val parent = current.sessionId?.let { ParentSessionRef(it, current.sessionTitle, current.sessionDirectory) }
        openSession(sessionId, title, parent, directory, readOnly)
    }

    /**
     * Opens any [SubagentMeta] card in the shared read-only subagent view: external Codex threads
     * load via [openSubagentSession], while Claude `Task`/`Agent` runs project their grouped parts
     * inline and stay live while the parent turn streams.
     */
    fun openSubagent(meta: SubagentMeta) {
        when (meta) {
            is SubagentMeta.CodexActivity, is SubagentMeta.CodexCollabCall -> {
                val threadId = meta.targetThreadId ?: return
                openSubagentSession(
                    sessionId = threadId,
                    title = meta.displayTitle ?: threadId,
                    directory = uiState.value.sessionDirectory,
                    readOnly = true,
                )
            }
            is SubagentMeta.ClaudeRun -> openInlineSubagent(meta)
        }
    }

    /**
     * Opens a Claude Code subagent's grouped conversation in the shared read-only chat view,
     * showing [SubagentSessionBanner] to return to the parent chat and updating live as child
     * events arrive on the parent session stream.
     */
    fun openInlineSubagent(meta: SubagentMeta.ClaudeRun) {
        val current = uiState.value
        val parent =
            current.parentSession
                ?: current.sessionId?.let { ParentSessionRef(it, current.sessionTitle, current.sessionDirectory) }
        if (inlineSubagentCallId == null) {
            parentRunStateBeforeInline = current.isRunning to current.isThinking
            parentIdledWhileInline = false
        }
        inlineSubagentCallId = meta.callId
        uiState.update {
            it.copy(
                sessionTitle = meta.displayTitle ?: meta.subagentType ?: defaultTitle,
                parentSession = parent,
                isReadOnly = true,
                isLoadingHistory = false,
                messages = meta.toChatMessages(),
                isRunning = meta.state == SubagentState.STARTED,
                isThinking = false,
                error = null,
            )
        }
    }

    /** Returns from a subagent session to the session that spawned it. */
    fun openParentSession() {
        val parent = uiState.value.parentSession ?: return
        val wasInline = inlineSubagentCallId != null
        inlineSubagentCallId = null
        val savedRunState = parentRunStateBeforeInline
        val idled = parentIdledWhileInline
        parentRunStateBeforeInline = null
        parentIdledWhileInline = false
        openSession(parent.id, parent.title, null, parent.directory, false)
        if (!wasInline) return
        if (idled) {
            settleIdle(parent.id)
        } else if (savedRunState != null) {
            // Reopening the same session keeps the subagent view's run state; put the parent's back.
            uiState.update { it.copy(isRunning = savedRunState.first, isThinking = savedRunState.second) }
        }
    }

    /**
     * Shows a part of the parent's stream while a Claude subagent is shown inline: the subagent's
     * own tool part redraws the view, and every other part is left out of it. False when no
     * subagent is shown inline, for the chat to handle the part itself.
     */
    fun showInlinePart(
        partId: String,
        chatPart: ChatPart,
    ): Boolean {
        val activeInlineCallId = inlineSubagentCallId ?: return false
        if (partId == activeInlineCallId) {
            val run = (chatPart as? ChatPart.Tool)?.subagent as? SubagentMeta.ClaudeRun ?: return true
            uiState.update {
                it.copy(
                    messages = run.toChatMessages(),
                    isRunning = run.state == SubagentState.STARTED,
                    isThinking = false,
                )
            }
        }
        return true
    }

    /**
     * Holds back the parent's idle while a Claude subagent is shown inline, until
     * [openParentSession]. False when no subagent is shown inline, for the chat to settle it now.
     */
    fun holdParentIdle(): Boolean {
        if (inlineSubagentCallId == null) return false
        parentIdledWhileInline = true
        uiState.update { it.copy(isRunning = false, isThinking = false) }
        return true
    }

    /**
     * Asks the backend whether the open session is a subagent session. Failures leave the return
     * affordance hidden rather than surfacing an error the user cannot act on.
     */
    fun resolveParentSession(sessionId: String) {
        val currentBackend = backend ?: return
        val isCodexBackend = (currentBackend as? RuntimeTarget)?.agent == LocalAgent.CODEX
        scope.launch {
            val parentId =
                runCatching { currentBackend.session(sessionId) }.getOrNull()?.parentId
                    ?: return@launch
            val parentSession = runCatching { currentBackend.session(parentId) }.getOrNull()
            val parentTitle = parentSession?.title.orEmpty()
            uiState.update { state ->
                if (state.sessionId != sessionId) {
                    state
                } else {
                    state.copy(
                        parentSession = ParentSessionRef(parentId, parentTitle, parentSession?.directory),
                        isReadOnly = state.isReadOnly || isCodexBackend,
                    )
                }
            }
        }
    }
}
