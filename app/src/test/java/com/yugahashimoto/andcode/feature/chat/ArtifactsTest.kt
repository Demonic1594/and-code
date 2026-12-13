package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.isLocalServerUrl
import com.yugahashimoto.andcode.core.localServerUrls
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactsTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun assistant(vararg parts: ChatPart) = ChatMessage(isUser = false, parts = parts.toList())

    @Test
    fun `previewable files are recognised by their extension`() {
        assertEquals(ArtifactKind.HTML, artifactKindOf("site/index.HTML"))
        assertEquals(ArtifactKind.SVG, artifactKindOf("logo.svg"))
        assertEquals(ArtifactKind.MARKDOWN, artifactKindOf("README.md"))
        assertEquals(ArtifactKind.IMAGE, artifactKindOf("shot.webp"))
        assertNull(artifactKindOf("Main.kt"))
        assertNull(artifactKindOf("Makefile"))
    }

    @Test
    fun `files come from patches and from the paths file tools wrote, newest first and once each`() {
        val artifacts =
            collectArtifacts(
                listOf(
                    assistant(
                        ChatPart.Patch("p1", listOf("/w/app/index.html", "/w/app/Main.kt"), "a1"),
                        ChatPart.Tool("t1", "Write", ToolStatus.COMPLETED, filePaths = listOf("/w/docs/plan.md")),
                    ),
                    assistant(ChatPart.Tool("t2", "edit", ToolStatus.COMPLETED, filePaths = listOf("/w/app/index.html"))),
                ),
            )

        assertEquals(
            listOf(Artifact.File("/w/app/index.html", ArtifactKind.HTML), Artifact.File("/w/docs/plan.md", ArtifactKind.MARKDOWN)),
            artifacts,
        )
    }

    @Test
    fun `local servers come from the agent's words and tool output, not the user's`() {
        val artifacts =
            collectArtifacts(
                listOf(
                    ChatMessage(isUser = true, parts = listOf(ChatPart.Text("u", "see http://localhost:9999"))),
                    assistant(
                        ChatPart.Tool(
                            "t1",
                            "bash",
                            ToolStatus.COMPLETED,
                            output = "  VITE ready\n  ➜  Local:   http://localhost:5173/\n  ➜  Network: http://0.0.0.0:5173/",
                        ),
                        ChatPart.Text("x", "The app is running at http://127.0.0.1:8000. Open https://example.com for docs."),
                    ),
                ),
            )

        assertEquals(
            listOf("http://127.0.0.1:8000", "http://127.0.0.1:5173/", "http://localhost:5173/"),
            artifacts.filterIsInstance<Artifact.Server>().map { it.url },
        )
    }

    @Test
    fun `local server urls are told apart from the internet`() {
        assertTrue(isLocalServerUrl("http://localhost:3000/app"))
        assertTrue(isLocalServerUrl("http://127.0.0.1"))
        assertFalse(isLocalServerUrl("https://localhost.example.com"))
        assertFalse(isLocalServerUrl("https://github.com"))
        assertEquals(listOf("http://localhost:3000"), localServerUrls("open http://localhost:3000, then reload."))
    }

    @Test
    fun `only real local hosts are taken, whatever their case or query`() {
        assertEquals(
            emptyList<String>(),
            localServerUrls("see https://localhost.example.com/docs and http://127.0.0.1.nip.io and http://localhost:123456"),
        )
        assertTrue(isLocalServerUrl("HTTP://LOCALHOST:8080"))
        assertTrue(isLocalServerUrl("http://localhost:3000?x=1"))
        // Only the host moves to 127.0.0.1; a path that happens to say 0.0.0.0 is left alone.
        assertEquals(listOf("http://127.0.0.1:8000/0.0.0.0"), localServerUrls("http://0.0.0.0:8000/0.0.0.0"))
    }

    @Test
    fun `a tool's files are read from each runtime's input`() {
        // OpenCode's write and edit, and Claude Code's Write.
        assertEquals(listOf("/w/index.html"), toolFilePaths(json("""{"filePath":"/w/index.html","content":"<p>"}""")))
        assertEquals(listOf("C:\\proj\\a.md"), toolFilePaths(json("""{"file_path":"C:\\proj\\a.md"}""")))
        // Antigravity's write_to_file.
        assertEquals(listOf("/w/logo.svg"), toolFilePaths(json("""{"TargetFile":"/w/logo.svg","CodeContent":"<svg/>"}""")))
        // Codex's file change list.
        assertEquals(
            listOf("/w/a.html", "/w/b.kt"),
            toolFilePaths(json("""[{"path":"/w/a.html","kind":"add"},{"path":"/w/b.kt","kind":"update"}]""")),
        )
        // A file Codex deleted is gone, and one it moved is where it went.
        assertEquals(
            listOf("/w/new.md"),
            toolFilePaths(
                json(
                    """[{"path":"/w/gone.html","kind":{"type":"delete"}},{"path":"/w/old.md","kind":{"type":"update","move_path":"/w/new.md"}}]""",
                ),
            ),
        )
        // OpenCode's apply_patch.
        assertEquals(
            listOf("site/index.html", "README.md", "docs/a.md"),
            toolFilePaths(
                json(
                    """{"patchText":"*** Begin Patch\n*** Add File: site/index.html\n+<p>\n*** Update File: README.md\n*** Update File: a.md\n*** Move to: docs/a.md\n*** Delete File: old.md\n*** End Patch"}""",
                ),
            ),
        )
        assertEquals(emptyList<String>(), toolFilePaths(json("""{"command":"ls"}""")))
        assertEquals(emptyList<String>(), toolFilePaths(null))
    }

    private fun openCodeTool(
        tool: String,
        input: String,
    ) = OpenCodePart(
        id = "t-$tool",
        type = "tool",
        tool = tool,
        state = mapOf("status" to JsonPrimitive("completed"), "input" to json(input)),
    ).toChatPart("m1")!!

    @Test
    fun `a write that failed is not an artifact`() {
        val failed =
            OpenCodePart(
                id = "w1",
                sessionId = "s1",
                messageId = "m1",
                type = "tool",
                tool = "Write",
                state =
                    mapOf(
                        "status" to JsonPrimitive("error"),
                        "input" to json("""{"file_path":"/workspace/denied.html"}"""),
                    ),
            ).toChatPart("m1")!!

        assertTrue(collectArtifacts(listOf(assistant(failed))).isEmpty())
    }

    @Test
    fun `a file an OpenCode write made is an artifact, though its input is shown as text`() {
        val artifacts =
            collectArtifacts(
                listOf(
                    assistant(
                        openCodeTool("write", """{"filePath":"/workspace/game/index.html","content":"<html></html>"}"""),
                        // A file read is not something the agent made.
                        openCodeTool("read", """{"filePath":"/workspace/other.svg"}"""),
                    ),
                ),
            )

        assertEquals(listOf(Artifact.File("/workspace/game/index.html", ArtifactKind.HTML)), artifacts)
    }

    @Test
    fun `a path inside the workspace is read relative to it`() {
        assertEquals("app/index.html", workspaceRelativePath("/w/proj/app/index.html", "/w/proj/"))
        assertEquals("/elsewhere/a.md", workspaceRelativePath("/elsewhere/a.md", "/w/proj"))
        assertEquals("a.md", workspaceRelativePath("a.md", null))
    }

    @Test
    fun `an artifact inside the workspace is read relative to it`() {
        assertEquals("/w/proj" to "app/index.html", artifactReadPair("/w/proj/app/index.html", "/w/proj/"))
        assertEquals("/w/proj" to "a.md", artifactReadPair("/w/proj/a.md", "/w/proj"))
    }

    @Test
    fun `an artifact outside the workspace is read from its own folder`() {
        assertEquals(
            "/tmp/opencode" to "words-overhaul.html",
            artifactReadPair("/tmp/opencode/words-overhaul.html", "/workspace/solo-learning"),
        )
        assertEquals("/tmp" to "a.html", artifactReadPair("/tmp/a.html", "/workspace/proj/"))
    }

    @Test
    fun `an artifact directly under the guest root is read from the root`() {
        assertEquals("/" to "page.html", artifactReadPair("/page.html", "/workspace/proj"))
    }

    @Test
    fun `a path that names no folder is passed through untouched`() {
        assertEquals("/w/proj" to "notes.md", artifactReadPair("notes.md", "/w/proj"))
        assertEquals("/w/proj" to "/tmp/", artifactReadPair("/tmp/", "/w/proj"))
    }
}

class SupervisedArtifactsTest {
    private fun process(
        name: String,
        port: Int?,
        status: com.yugahashimoto.andcode.runtime.local.SupervisedStatus =
            com.yugahashimoto.andcode.runtime.local.SupervisedStatus.RUNNING,
    ) = com.yugahashimoto.andcode.runtime.local.SupervisedProcess(
        spec = com.yugahashimoto.andcode.runtime.local.SupervisedProcessSpec(name = name, command = "npm run dev"),
        status = status,
        startedAtMillis = 0,
        port = port,
    )

    @Test
    fun `kept servers come first under their names, and a mention of the same port is not listed twice`() {
        val page = Artifact.File("/workspace/index.html", ArtifactKind.HTML)
        val mentioned =
            listOf(
                Artifact.Server("http://127.0.0.1:5173/"),
                page,
                Artifact.Server("http://[::1]:5173"),
                Artifact.Server("HTTPS://localhost:5173/app"),
                Artifact.Server("http://localhost:8000"),
            )

        val listed = withSupervised(mentioned, listOf(process("web", 5173)))

        // The first mention on the port is the address it opens at.
        org.junit.Assert.assertEquals(
            listOf(Artifact.Server("http://127.0.0.1:5173/", "web"), page, Artifact.Server("http://localhost:8000")),
            listed,
        )
    }

    @Test
    fun `a kept server keeps the https address it announced, and is listed once per port`() {
        val mentioned = listOf<Artifact>(Artifact.Server("https://localhost:8443/"))

        val listed = withSupervised(mentioned, listOf(process("api", 8443), process("api-copy", 8443), process("web", 5173)))

        org.junit.Assert.assertEquals(
            listOf(Artifact.Server("https://localhost:8443/", "api"), Artifact.Server("http://localhost:5173", "web")),
            listed,
        )
        org.junit.Assert.assertEquals(listed.size, listed.map { it.key }.toSet().size)
    }

    @Test
    fun `stopped, crashed and portless processes have nothing to open`() {
        val stopped = process("api", 3000, com.yugahashimoto.andcode.runtime.local.SupervisedStatus.STOPPED)
        val crashed = process("db", 5432, com.yugahashimoto.andcode.runtime.local.SupervisedStatus.CRASHED)
        val watcher = process("watch", null)
        val mentioned = listOf<Artifact>(Artifact.Server("http://localhost:3000"))

        org.junit.Assert.assertEquals(mentioned, withSupervised(mentioned, listOf(stopped, crashed, watcher)))
    }
}

class ClaudeArtifactsTest {
    @Test
    fun `a file Claude wrote is listed once its tool has finished`() {
        val parser =
            com.yugahashimoto.andcode.runtime.local.ClaudeStreamJsonParser(
                "session-1",
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
            )
        parser.parse(
            """{"type":"assistant","message":{"id":"m","content":[{"type":"tool_use","id":"t1","name":"Edit",""" +
                """"input":{"file_path":"/workspace/site/index.html","old_string":"a","new_string":"b"}}]}}""",
        )
        val finished =
            parser.parse(
                """{"type":"user","message":{"id":"r","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}""",
            ).messages.single()

        val message = ChatMessage(isUser = false, parts = finished.parts.mapNotNull { it.toChatPart(finished.info.id) })

        org.junit.Assert.assertEquals(
            listOf(Artifact.File("/workspace/site/index.html", ArtifactKind.HTML)),
            collectArtifacts(listOf(message)),
        )
    }

    @Test
    fun `the built-in files_edit names each edited file once, under any agent's prefix`() {
        val input =
            Json.parseToJsonElement(
                """{"edits":[{"path":"app/A.kt","old_text":"a","new_text":"b"},""" +
                    """{"path":"app/B.kt","old_text":"c","new_text":"d"},{"path":"app/A.kt","old_text":"e","new_text":"f"}]}""",
            )

        for (name in listOf("files_edit", "and-code-files_files_edit", "mcp__and-code-files__files_edit")) {
            assertEquals(name, listOf("app/A.kt", "app/B.kt"), writtenFilePaths(name, input))
        }
    }

    @Test
    fun `the built-in files_apply_patch names the files its diff writes and deletes, not its folder`() {
        val patch =
            listOf(
                "diff --git a/src/Old.kt b/src/Old.kt",
                "--- a/src/Old.kt",
                "+++ /dev/null",
                "@@ -1 +0,0 @@",
                "-gone",
                "--- /dev/null",
                "+++ b/src/New.kt",
                "@@ -0,0 +1,2 @@",
                "+--- not a header",
                "++++ nor this",
                "--- a/README.md\t2026-01-01",
                "+++ b/README.md\t2026-01-02",
                "@@ -1 +1 @@",
                "-x",
                "+y",
            ).joinToString("\n")
        val input = JsonObject(mapOf("patch" to JsonPrimitive(patch), "path" to JsonPrimitive("/repo")))

        assertEquals(
            listOf("/repo/src/Old.kt", "/repo/src/New.kt", "/repo/README.md"),
            writtenFilePaths("mcp__and-code-files__files_apply_patch", input),
        )
    }

    @Test
    fun `a patch without git's a and b prefixes keeps its real a and b folders`() {
        val patch =
            listOf("--- a/x.kt", "+++ a/x.kt", "@@ -1 +1 @@", "-1", "+2", "--- docs/y.md", "+++ docs/y.md", "@@ -1 +1 @@", "-1", "+2")
        val input = JsonObject(mapOf("patch" to JsonPrimitive(patch.joinToString("\n"))))

        assertEquals(listOf("a/x.kt", "docs/y.md"), writtenFilePaths("files_apply_patch", input))
    }

    @Test
    fun `a dry run of the built-in edit tools writes nothing`() {
        val edit = Json.parseToJsonElement("""{"dry_run":true,"edits":[{"path":"a.kt","old_text":"a","new_text":"b"}]}""")
        val patch = JsonObject(mapOf("dry_run" to JsonPrimitive("true"), "patch" to JsonPrimitive("--- a/x\n+++ b/x\n@@ -1 +1 @@\n-1\n+2")))

        assertTrue(writtenFilePaths("and-code-files_files_edit", edit).isEmpty())
        assertTrue(writtenFilePaths("files_apply_patch", patch).isEmpty())
    }

    @Test
    fun `another server's tool of the same name is not taken for AndCode's`() {
        val input = Json.parseToJsonElement("""{"edits":[{"path":"a.kt","old_text":"a","new_text":"b"}]}""")

        assertTrue(writtenFilePaths("other-server_files_edit", input).isEmpty())
    }

    @Test
    fun `scoped rewrites and read-only tools report no written files`() {
        val input = Json.parseToJsonElement("""{"path":"src","pattern":"a","rewrite":"b","language":"kotlin"}""")

        assertTrue(writtenFilePaths("and-code-files_files_structural_replace", input).isEmpty())
        assertTrue(writtenFilePaths("read", Json.parseToJsonElement("""{"filePath":"a.kt"}""")).isEmpty())
        assertEquals(listOf("a.kt"), writtenFilePaths("Edit", Json.parseToJsonElement("""{"file_path":"a.kt"}""")))
    }
}
