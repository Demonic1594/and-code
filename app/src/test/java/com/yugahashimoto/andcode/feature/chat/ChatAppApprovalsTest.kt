package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.feature.agentchat.AppApprovals
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the open chat treats an approval the app raised itself (an agent asking to message another chat). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAppApprovalsTest {
    private val dispatcher = StandardTestDispatcher()

    private class FakeAppApprovals : AppApprovals {
        val answered = mutableListOf<Pair<String, PermissionResponse>>()

        override fun owns(permissionId: String): Boolean = AppApprovals.isAppRaised(permissionId)

        val remembered = mutableListOf<Boolean>()

        override suspend fun respond(
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean {
            answered += permissionId to response
            remembered += remember
            return true
        }
    }

    private class FakeBackend : OpenCodeBackend {
        override val id: String = "local-android"
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        val answers = mutableListOf<Pair<String, PermissionResponse>>()

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) = Unit

        override suspend fun abortSession(sessionId: String): Boolean = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ): Boolean {
            answers += permissionId to response
            return true
        }

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }

    @Test
    fun `under auto-accept it is still shown as a card, and the answer goes to the service`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val approvals = FakeAppApprovals()
            val state = MutableStateFlow(ChatUiState(sessionId = "s1"))
            val resolved = mutableListOf<String>()
            val permissions =
                ChatPermissions(
                    backend = backend,
                    scope = this,
                    uiState = state,
                    onPermissionResolved = { resolved += it },
                    notAppliedMessage = { "not applied" },
                    appApprovals = approvals,
                    shouldAutoAccept = { true },
                )
            val request = PermissionRequest(id = AppApprovals.ID_PREFIX + "1", sessionId = "s1", permission = "Message chat “Docs”")

            permissions.onPermissionAsked(OpenCodeEvent.PermissionAsked(request), activeSession = "s1")

            // Auto-accept covers this chat's own tool calls, not a message going to another chat.
            assertEquals(listOf(request), state.value.permissions)
            assertTrue(backend.answers.isEmpty())

            permissions.respondToPermission(request.id, PermissionResponse.ONCE, remember = false)
            advanceUntilIdle()

            assertEquals(listOf(request.id to PermissionResponse.ONCE), approvals.answered)
            assertTrue(backend.answers.isEmpty())
            assertTrue(state.value.permissions.isEmpty())
            assertEquals(listOf(request.id), resolved)
        }

    @Test
    fun `a runtime's own approval is auto-accepted and answered by the runtime, as before`() =
        runTest(dispatcher) {
            val backend = FakeBackend()
            val approvals = FakeAppApprovals()
            val state = MutableStateFlow(ChatUiState(sessionId = "s1"))
            val permissions =
                ChatPermissions(
                    backend = backend,
                    scope = this,
                    uiState = state,
                    onPermissionResolved = {},
                    notAppliedMessage = { "not applied" },
                    appApprovals = approvals,
                    shouldAutoAccept = { true },
                )
            val request = PermissionRequest(id = "perm-7", sessionId = "s1", permission = "bash")

            permissions.onPermissionAsked(OpenCodeEvent.PermissionAsked(request), activeSession = "s1")
            advanceUntilIdle()

            assertEquals(listOf("perm-7" to PermissionResponse.ONCE), backend.answers)
            assertTrue(approvals.answered.isEmpty())
            assertTrue(state.value.permissions.isEmpty())
        }
}
