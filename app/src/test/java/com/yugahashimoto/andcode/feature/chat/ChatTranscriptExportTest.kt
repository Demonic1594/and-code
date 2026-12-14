package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Date

class ChatTranscriptExportTest {
    private val labels = TranscriptLabels(user = "You", assistant = "Assistant", tool = "Tool", error = "Error")

    @Test
    fun `renders turns, each tool call with its input and result, reasoning and errors`() {
        val markdown =
            chatTranscriptMarkdown(
                title = "Fix bug",
                messages =
                    listOf(
                        ChatMessage(isUser = true, parts = listOf(ChatPart.Text("a", "Please fix it")), timestamp = 0),
                        ChatMessage(
                            isUser = false,
                            timestamp = 0,
                            model = OpenCodeModelReference("zai", "glm-5.4"),
                            agent = "build",
                            tokens = OpenCodeSessionTokens(input = 120, output = 30),
                            parts =
                                listOf(
                                    ChatPart.Reasoning("r", "check the tests first"),
                                    ChatPart.Tool(
                                        "t",
                                        name = "bash",
                                        status = ToolStatus.COMPLETED,
                                        title = "npm test\nmore",
                                        input = "{\"command\": \"npm test\"}",
                                        output = "1 passing",
                                    ),
                                    ChatPart.Tool("t2", name = "read", status = ToolStatus.ERROR, error = "no such file\ntrace"),
                                    ChatPart.Text("b", "Done."),
                                    ChatPart.Error("e", "rate limited"),
                                ),
                        ),
                    ),
                labels = labels,
                exportedAt = Date(0),
            )
        assertTrue(markdown, markdown.startsWith("# Fix bug\n"))
        assertTrue(markdown, markdown.contains("Messages: 2 · Tool calls: 2 · 120 in · 30 out"))
        assertTrue(markdown, Regex("## You · [0-9-]+ [0-9:]+\n\nPlease fix it").containsMatchIn(markdown))
        assertTrue(markdown, markdown.contains(" · zai/glm-5.4 · build\n"))
        assertTrue(markdown, markdown.contains("<details><summary>Reasoning</summary>\n\ncheck the tests first\n\n</details>"))
        assertTrue(
            markdown,
            markdown.contains("**Tool: `bash`** - npm test _(completed)_\n\nInput:\n\n```\n{\"command\": \"npm test\"}\n```"),
        )
        assertTrue(markdown, markdown.contains("<details><summary>Output</summary>\n\n```\n1 passing\n```\n\n</details>"))
        assertTrue(markdown, markdown.contains("**Tool: `read`** _(error)_\n\n> **Error:** no such file\n"))
        assertTrue(markdown, markdown.contains("Done."))
        assertTrue(markdown, markdown.contains("> **Error:** rate limited"))
    }

    @Test
    fun `a result holding a code fence or too long for the transcript stays readable`() {
        val fenceInside = "before\n```\ninside\n```\nafter"
        assertEquals("````\n$fenceInside\n````", fenced(fenceInside))

        val markdown =
            chatTranscriptMarkdown(
                title = "Log",
                messages =
                    listOf(
                        ChatMessage(
                            isUser = false,
                            parts =
                                listOf(
                                    ChatPart.Tool("t", "bash", ToolStatus.COMPLETED, output = "x".repeat(MAX_TRANSCRIPT_TOOL_CHARS + 5)),
                                ),
                        ),
                    ),
                labels = labels,
                exportedAt = Date(0),
            )
        assertTrue(markdown.contains("… 5 more characters"))
        assertTrue(markdown.length < MAX_TRANSCRIPT_TOOL_CHARS + 1_000)
    }

    @Test
    fun `attached data-url images become placeholders, links stay`() {
        val markdown =
            chatTranscriptMarkdown(
                title = "Pics",
                messages =
                    listOf(
                        ChatMessage(
                            isUser = true,
                            parts =
                                listOf(
                                    ChatPart.Image("i1", "image/jpeg", "data:image/jpeg;base64," + "A".repeat(500_000), "photo.jpg"),
                                    ChatPart.Image("i2", "image/png", "https://example.com/a.png", "a.png"),
                                ),
                        ),
                    ),
                labels = labels,
                exportedAt = Date(0),
            )
        assertTrue(markdown.contains("![photo.jpg](attachment:photo.jpg)"))
        assertTrue(markdown.contains("![a.png](https://example.com/a.png)"))
        assertTrue(markdown.length < 1_000)
    }

    @Test
    fun `file name is a safe slug`() {
        assertEquals("andcode-fix-the-login-bug.md", transcriptFileName("Fix the login bug!"))
        assertEquals("andcode-chat.md", transcriptFileName("ログイン"))
    }

    @Test
    fun `reasoning that holds a closing details tag stays inside its block`() {
        val markdown =
            chatTranscriptMarkdown(
                title = "T",
                messages = listOf(ChatMessage(isUser = false, parts = listOf(ChatPart.Reasoning("r", "a </details> b")))),
                labels = labels,
                exportedAt = Date(0),
            )
        assertTrue(markdown, markdown.contains("a &lt;/details> b\n\n</details>"))
    }

    @Test
    fun `a transcript too long to send inline keeps its title and its latest turns, from a turn's start`() {
        val turn = "\n## You · 2026-01-01 00:00\n\n" + "x".repeat(1_000) + "\n"
        val markdown = "# Long\n\n_2026-01-01 00:00_\n" + turn.repeat(MAX_INLINE_TRANSCRIPT_CHARS / 1_000 + 10)

        val inline = inlineTranscript(markdown, "The start is left out.")

        assertTrue(inline.length <= MAX_INLINE_TRANSCRIPT_CHARS)
        assertTrue(inline, inline.startsWith("# Long\n\n_2026-01-01 00:00_\n\n_The start is left out._\n\n## You"))
        assertTrue(inline.endsWith(turn.drop(1)))
        assertEquals("short", inlineTranscript("short", "unused"))
    }

    @Test
    fun `a transcript up to 500k characters goes inline whole`() {
        val markdown = "# Chat\n" + "y".repeat(499_000)

        assertEquals(500_000, MAX_INLINE_TRANSCRIPT_CHARS)
        assertEquals(markdown, inlineTranscript(markdown, "unused"))
    }

    @Test
    fun `the copy the agent reads is saved whole, read-only, and replaced when asked again`() {
        val attachments = Files.createTempDirectory("transcript").toFile()
        try {
            val long = "# Chat\n" + "z".repeat(MAX_INLINE_TRANSCRIPT_CHARS + 1)

            val first = writeWorkspaceTranscript(attachments, "My chat", long)
            assertEquals(long, first.readText())
            val again = writeWorkspaceTranscript(attachments, "My chat", "# Chat\nnow")

            assertEquals(File(attachments, "transcripts/andcode-my-chat.md"), first)
            assertEquals(first, again)
            assertEquals("# Chat\nnow", again.readText())
            // canWrite() is always true for root, so the permission bits are checked instead.
            assertFalse(PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(again.toPath()))
        } finally {
            attachments.walkBottomUp().forEach {
                it.setWritable(true)
                it.delete()
            }
        }
    }
}
