package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeAgent
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeHealth
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeSession
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.BackendKind
import com.yugahashimoto.andcode.runtime.OpenCodeBackend
import com.yugahashimoto.andcode.runtime.PermissionResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class ChatTransientRecoveryTest {
    private val lostConnection = IOException("Failed to connect to /127.0.0.1:4096")

    @Test
    fun `an error that is no lost connection only shows`() =
        runTest {
            val backend = HealthBackend()
            val state = MutableStateFlow(ChatUiState())
            val recovery = ChatTransientRecovery(backend, backgroundScope, state) { true }

            recovery.reportError("Model not found")
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS)
            runCurrent()

            assertEquals("Model not found", state.value.error)
            assertEquals(0, backend.probes)
        }

    @Test
    fun `a lost connection probes after a pause, backs off while the runtime is down, and restores once it is up`() =
        runTest {
            val backend = HealthBackend(healthyAfter = 3)
            val state = MutableStateFlow(ChatUiState())
            var restores = 0
            val recovery =
                ChatTransientRecovery(backend, backgroundScope, state) {
                    restores++
                    state.update { it.copy(error = null) }
                    true
                }

            recovery.reportError(lostConnection)
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS - 1)
            runCurrent()
            assertEquals(0, backend.probes)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, backend.probes)
            // The second probe waits the retry delay, the third twice that.
            advanceTimeBy(TRANSIENT_RECOVERY_RETRY_DELAY_MS)
            runCurrent()
            assertEquals(2, backend.probes)
            advanceTimeBy(TRANSIENT_RECOVERY_RETRY_DELAY_MS * 2 - 1)
            runCurrent()
            assertEquals(2, backend.probes)
            advanceTimeBy(1)
            runCurrent()

            assertEquals(3, backend.probes)
            assertEquals(1, restores)
            assertNull(state.value.error)
        }

    @Test
    fun `recovery ends when something else clears the error, and runs once at a time`() =
        runTest {
            val backend = HealthBackend(healthyAfter = Int.MAX_VALUE)
            val state = MutableStateFlow(ChatUiState())
            val recovery = ChatTransientRecovery(backend, backgroundScope, state) { true }

            recovery.reportError(lostConnection)
            recovery.reportError(lostConnection)
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS)
            runCurrent()
            assertEquals(1, backend.probes)

            // A fresh send or a stream reconnect clears the card. The probe already waiting still
            // runs once, sees the card gone and ends the recovery.
            state.update { it.copy(error = null) }
            advanceTimeBy(TRANSIENT_RECOVERY_RETRY_DELAY_MS)
            runCurrent()
            assertEquals(2, backend.probes)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, backend.probes)

            // The recovery let go of itself, so a later disconnect starts a fresh one.
            recovery.reportError(lostConnection)
            advanceTimeBy(TRANSIENT_RECOVERY_DELAY_MS)
            runCurrent()
            assertEquals(3, backend.probes)
        }

    /** A backend whose health check fails until probe number [healthyAfter]. */
    private class HealthBackend(
        private val healthyAfter: Int = 1,
    ) : OpenCodeBackend {
        override val id = "fake"
        override val displayName = "Fake"
        override val kind = BackendKind.LOCAL
        var probes = 0

        override suspend fun health(): OpenCodeHealth {
            probes++
            if (probes < healthyAfter) throw IOException("Failed to connect to /127.0.0.1:4096")
            return OpenCodeHealth(true, "1.18.5")
        }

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
