package com.yugahashimoto.andcode.feature.agentchat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PermissionRequest
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.RuntimeActivityRepository
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.RuntimeConnectionStore
import com.yugahashimoto.andcode.runtime.RuntimeRegistry
import com.yugahashimoto.andcode.runtime.RuntimeState
import com.yugahashimoto.andcode.runtime.RuntimeTarget
import com.yugahashimoto.andcode.runtime.RuntimeType
import com.yugahashimoto.andcode.runtime.WorkspaceRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** An approval the app raised itself in the record of what waits for the user, beside the runtime's own. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentChatActivityTest {
    private class FakeStore(
        override var selectedRuntimeId: String?,
    ) : RuntimeConnectionStore {
        override fun connections(): List<ConnectionProfile> = emptyList()

        override fun upsertConnection(profile: ConnectionProfile) = Unit

        override fun deleteConnection(id: String) = Unit
    }

    private class FakeTarget(
        override val id: String,
    ) : RuntimeTarget {
        override val type: RuntimeType = RuntimeType.LOCAL
        override val displayName: String = id
        override val kind: BackendKind = BackendKind.LOCAL
        override val state = MutableStateFlow<RuntimeState>(RuntimeState.Connected("1.0"))
        val events = MutableSharedFlow<OpenCodeEvent>(extraBufferCapacity = 16)

        override suspend fun connect(): Result<OpenCodeHealth> = Result.success(OpenCodeHealth(true, "1.0"))

        override fun disconnect() = Unit

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("unused")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders(): ProviderCatalog = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun listWorkspaces(): List<WorkspaceRef> = emptyList()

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
        ): Boolean = true

        override fun events(): Flow<OpenCodeEvent> = events
    }

    private class Asked {
        val requests = mutableListOf<Pair<PermissionRequest, String?>>()
        val resolved = mutableListOf<String>()
    }

    private fun repository(
        scope: CoroutineScope,
        registry: RuntimeRegistry,
        asked: Asked,
    ) = RuntimeActivityRepository(
        registry = registry,
        scope = scope,
        onPermissionAsked = { request, title, _ -> asked.requests += request to title },
        onPermissionResolved = { asked.resolved += it },
        keepPermission = { request -> AppApprovals.isAppRaised(request.id) },
    )

    @Test
    fun `it reaches the chat's events and the notification like a runtime's own, and is taken back the same way`() =
        runTest {
            val target = FakeTarget("local-android")
            val registry = RuntimeRegistry(store = FakeStore("local-android"), localTarget = target, remoteFactory = { error("unused") })
            val asked = Asked()
            val repository = repository(backgroundScope, registry, asked)
            val seen = mutableListOf<OpenCodeEvent>()
            val collector =
                backgroundScope.launch {
                    repository.events.forRuntime(target.id).collect { if (it is OpenCodeEvent.PermissionAsked) seen += it }
                }
            runCurrent()
            val request = PermissionRequest(AppApprovals.ID_PREFIX + "9", "ses_a", "Message chat “Docs”")

            repository.raisePermission(request, "Fix login", "local-android")
            runCurrent()

            assertEquals(listOf(request), repository.state.value.permissions)
            assertEquals(listOf(request to "Fix login"), asked.requests)
            assertEquals(listOf<OpenCodeEvent>(OpenCodeEvent.PermissionAsked(request)), seen)

            repository.resolvePermission(request.id)

            assertEquals(emptyList<PermissionRequest>(), repository.state.value.permissions)
            assertEquals(listOf(request.id), asked.resolved)
            collector.cancel()
        }

    @Test
    fun `it outlives a switch of runtime, which takes a runtime's own approvals away`() =
        runTest {
            val first = FakeTarget("local-android")
            val other = FakeTarget("claude-code-local")
            val registry =
                RuntimeRegistry(
                    store = FakeStore("local-android"),
                    localTarget = first,
                    additionalTargets = listOf(other),
                    remoteFactory = { error("unused") },
                )
            val asked = Asked()
            val repository = repository(backgroundScope, registry, asked)
            runCurrent()
            val own = PermissionRequest("perm-1", "ses_a", "bash")
            first.events.emit(OpenCodeEvent.PermissionAsked(own))
            runCurrent()
            val raised = PermissionRequest(AppApprovals.ID_PREFIX + "9", "ses_a", "Message chat “Docs”")
            repository.raisePermission(raised, "Fix login", "local-android")
            assertEquals(listOf(own, raised), repository.state.value.permissions)

            registry.select(other.id)
            runCurrent()

            // Only the stream of the runtime on screen is followed again; the app's approval is nobody's to raise a second time.
            assertEquals(listOf(raised), repository.state.value.permissions)
        }
}
