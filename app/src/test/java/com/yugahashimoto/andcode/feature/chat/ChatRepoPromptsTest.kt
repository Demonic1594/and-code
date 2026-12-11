package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileContent
import com.yugahashimoto.andcode.core.api.OpenCodeFileNode
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.settings.RepoPrompts
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRepoPromptsTest {
    @Test
    fun `the project's prompt files are read through the backend`() =
        runTest {
            val backend =
                FakeFiles(
                    mapOf(
                        "review.md" to "---\ndescription: Review a PR\n---\nReview PR \$1.",
                        "fix.md" to "Fix \$ARGUMENTS",
                        "README.txt" to "not a prompt",
                        "empty.md" to "",
                    ),
                )

            val prompts = ChatRepoPrompts.load(backend, "/workspace/app")

            assertEquals(listOf("/fix", "/review"), prompts.map { it.command })
            assertEquals("Review a PR", prompts.last().description)
            assertEquals(listOf("/workspace/app"), backend.listedDirectories)
            assertTrue(backend.readPaths.none { it.endsWith(".txt") })
        }

    @Test
    fun `a project without the folder, or a backend that cannot list files, has no prompts`() =
        runTest {
            assertEquals(emptyList<Any>(), ChatRepoPrompts.load(FakeFiles(emptyMap(), listFailure = IllegalStateException("404")), "/p"))
        }

    @Test
    fun `a file that cannot be read, or is binary or too large, is skipped`() =
        runTest {
            val backend =
                FakeFiles(
                    mapOf("ok.md" to "fine", "broken.md" to "x", "big.md" to "a".repeat(RepoPrompts.MAX_FILE_BYTES + 1), "bin.md" to "x"),
                    unreadable = setOf("broken.md"),
                    binary = setOf("bin.md"),
                )

            assertEquals(listOf("/ok"), ChatRepoPrompts.load(backend, "/p").map { it.command })
        }

    private class FakeFiles(
        private val files: Map<String, String>,
        private val listFailure: Throwable? = null,
        private val unreadable: Set<String> = emptySet(),
        private val binary: Set<String> = emptySet(),
    ) : OpenCodeBackend {
        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL
        val listedDirectories = mutableListOf<String>()
        val readPaths = mutableListOf<String>()

        override suspend fun listFiles(
            directory: String,
            path: String,
        ): List<OpenCodeFileNode> {
            listFailure?.let { throw it }
            listedDirectories += directory
            assertEquals(RepoPrompts.DIRECTORY, path)
            return files.keys.map { OpenCodeFileNode(name = it, path = "$path/$it", absolute = "$directory/$path/$it", type = "file") } +
                OpenCodeFileNode(name = "nested.md", path = "$path/nested.md", absolute = "", type = "directory")
        }

        override suspend fun readFile(
            directory: String,
            path: String,
        ): OpenCodeFileContent {
            readPaths += path
            val name = path.substringAfterLast('/')
            if (name in unreadable) error("cannot read")
            if (name in binary) return OpenCodeFileContent(type = "binary", content = "")
            return OpenCodeFileContent(type = "text", content = files.getValue(name))
        }

        override suspend fun health() = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders() = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String) = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }
}
