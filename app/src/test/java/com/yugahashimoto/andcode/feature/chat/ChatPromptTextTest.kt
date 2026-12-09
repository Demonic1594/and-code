package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeCommand
import com.yugahashimoto.andcode.core.api.OpenCodeSkill
import com.yugahashimoto.andcode.core.api.PromptAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [appendWorkspaceAttachmentRefs] and [matchSlashCommand]: the text a prompt goes out with. */
class ChatPromptTextTest {
    private val template = "[Attached file available in the workspace: %s]"
    private val state =
        ChatUiState(
            slashCommands = listOf(OpenCodeCommand(name = "review")),
            slashSkills = listOf(OpenCodeSkill(name = "pdf")),
        )

    @Test
    fun `text goes out unchanged when no attachment lives only in the workspace`() {
        assertEquals("fix it", appendWorkspaceAttachmentRefs("fix it", emptyList(), template))
    }

    @Test
    fun `each workspace copy is named after a blank line, or alone when there is no text`() {
        val attachments =
            listOf(
                PromptAttachment("a.zip", "application/zip", "", workspacePath = "/w/a.zip"),
                PromptAttachment("b.bin", "application/octet-stream", "", workspacePath = "/w/b.bin"),
            )
        val refs = "[Attached file available in the workspace: /w/a.zip]\n[Attached file available in the workspace: /w/b.bin]"

        assertEquals("fix it\n\n$refs", appendWorkspaceAttachmentRefs("fix it", attachments, template))
        assertEquals(refs, appendWorkspaceAttachmentRefs("  ", attachments, template))
    }

    @Test
    fun `a known command or skill is matched with the rest of the input as its arguments`() {
        assertEquals("review" to "", state.matchSlashCommand("/review"))
        assertEquals("review" to "the parser", state.matchSlashCommand("/review the parser"))
        assertEquals("review" to "the parser\nand its tests", state.matchSlashCommand("/review the parser\nand its tests"))
        assertEquals("review" to "only this", state.matchSlashCommand("/review\nonly this"))
        assertEquals("pdf" to "report.pdf", state.matchSlashCommand("/pdf report.pdf"))
    }

    @Test
    fun `plain text, a bare slash and a command the backend does not know are not matched`() {
        assertNull(state.matchSlashCommand("review this"))
        assertNull(state.matchSlashCommand("/"))
        assertNull(state.matchSlashCommand("/ review"))
        assertNull(state.matchSlashCommand("/new"))
    }
}
