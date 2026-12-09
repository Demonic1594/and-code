package com.yugahashimoto.andcode.feature.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSubagentViewTest {
    private val uiState = MutableStateFlow(ChatUiState(sessionId = "parent", sessionTitle = "Parent chat"))
    private val opened = mutableListOf<Pair<String, ParentSessionRef?>>()
    private val settled = mutableListOf<String>()

    private val view =
        ChatSubagentView(
            backend = null,
            scope = TestScope(),
            uiState = uiState,
            defaultTitle = "Subagent",
            openSession = { sessionId, title, parent, directory, readOnly ->
                opened += sessionId to parent
                uiState.value =
                    uiState.value.copy(
                        sessionId = sessionId,
                        sessionTitle = title,
                        parentSession = parent,
                        sessionDirectory = directory,
                        isReadOnly = readOnly,
                    )
            },
            settleIdle = { settled += it },
        )

    @Test
    fun `the parent's stream draws only the inline subagent's own part`() {
        val part = toolPart("toolu-1", SubagentState.STARTED)
        assertFalse(view.showInlinePart("toolu-1", part))

        view.openInlineSubagent(run("toolu-1", SubagentState.STARTED))
        val shown = uiState.value.messages

        assertTrue(view.showInlinePart("text-1", ChatPart.Text("text-1", "parent reply")))
        assertEquals(shown, uiState.value.messages)

        // The subagent's id on a part that carries no run is kept out too, and redraws nothing.
        assertTrue(view.showInlinePart("toolu-1", ChatPart.Text("toolu-1", "not a run")))
        assertEquals(shown, uiState.value.messages)
        assertTrue(uiState.value.isRunning)

        assertTrue(view.showInlinePart("toolu-1", toolPart("toolu-1", SubagentState.FINISHED)))
        assertFalse(uiState.value.isRunning)
    }

    @Test
    fun `a parent idle while a subagent is shown is settled on the way back`() {
        uiState.value = uiState.value.copy(isRunning = true, isThinking = true)
        assertFalse(view.holdParentIdle())

        view.openInlineSubagent(run("toolu-1", SubagentState.STARTED))
        assertTrue(view.isInline)
        assertTrue(view.holdParentIdle())
        assertTrue(settled.isEmpty())

        view.openParentSession()

        assertFalse(view.isInline)
        assertEquals(listOf("parent" to null), opened)
        assertEquals(listOf("parent"), settled)
    }

    @Test
    fun `a second subagent keeps the parent's run state from before the first`() {
        uiState.value = uiState.value.copy(isRunning = true, isThinking = true)
        view.openInlineSubagent(run("toolu-1", SubagentState.FINISHED))
        view.openInlineSubagent(run("toolu-2", SubagentState.FINISHED))
        assertFalse(uiState.value.isRunning)

        view.openParentSession()

        assertTrue(uiState.value.isRunning)
        assertTrue(uiState.value.isThinking)
        assertTrue(settled.isEmpty())
    }

    @Test
    fun `opening another chat leaves the inline view without settling anything`() {
        view.openInlineSubagent(run("toolu-1", SubagentState.STARTED))
        view.holdParentIdle()

        view.forgetInline()

        assertFalse(view.isInline)
        assertFalse(view.holdParentIdle())
        assertTrue(settled.isEmpty())
    }

    @Test
    fun `a Codex thread opens as its own read-only session under the open chat`() {
        view.openSubagent(
            SubagentMeta.CodexActivity(
                agentName = "helper_alpha",
                agentPath = null,
                kind = "spawned",
                state = SubagentState.STARTED,
                model = null,
                reasoningEffort = null,
                targetThreadId = "thread-9",
            ),
        )

        assertEquals(listOf("thread-9" to ParentSessionRef("parent", "Parent chat")), opened)
        assertTrue(uiState.value.isReadOnly)
        assertFalse(view.isInline)
    }

    private fun run(
        callId: String,
        state: SubagentState,
    ) = SubagentMeta.ClaudeRun(
        callId = callId,
        subagentType = "Explore",
        description = "Count lines",
        prompt = "Count lines",
        state = state,
    )

    private fun toolPart(
        callId: String,
        state: SubagentState,
    ) = ChatPart.Tool(id = callId, name = "Task", status = ToolStatus.RUNNING, subagent = run(callId, state))
}
