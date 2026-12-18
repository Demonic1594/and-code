package com.yugahashimoto.andcode.feature.watch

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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatWakerTest {
    /** A backend with no transcript, which only records the chats it is asked to send to. */
    private class Backend : OpenCodeBackend {
        val sent = mutableListOf<String>()

        override val id = CLAUDE

        override val displayName = "Claude Code"

        override val kind = BackendKind.LOCAL

        override suspend fun health(): OpenCodeHealth = OpenCodeHealth(true, "1.0")

        override suspend fun listSessions(directory: String?): List<OpenCodeSession> = emptyList()

        override suspend fun createSession(
            title: String?,
            directory: String?,
        ): OpenCodeSession = error("a watch never creates a chat")

        override suspend fun listMessages(sessionId: String): List<OpenCodeMessage> = emptyList()

        override suspend fun listProviders() = ProviderCatalog()

        override suspend fun listAgents(): List<OpenCodeAgent> = emptyList()

        override suspend fun sendMessage(
            sessionId: String,
            request: PromptRequest,
        ) {
            sent += sessionId
        }

        override suspend fun abortSession(sessionId: String) = true

        override suspend fun respondToPermission(
            sessionId: String,
            permissionId: String,
            response: PermissionResponse,
            remember: Boolean,
        ) = true

        override fun events(): Flow<OpenCodeEvent> = emptyFlow()
    }

    @Test
    fun `a follow-up goes to the chat's own runtime, and marks the chat as running there`() =
        runBlocking {
            val backend = Backend()
            val asked = mutableListOf<String?>()
            val marked = mutableListOf<Pair<String, String?>>()
            val waker =
                ChatWaker(
                    backendFor = {
                        asked += it
                        backend
                    },
                    busySessions = { emptySet() },
                    markRunning = { sessionId, runtimeId -> marked += sessionId to runtimeId },
                )

            val result = waker.wake(WatchSession(CHAT, CLAUDE), "[AndCode watch update] It ended.")

            assertEquals(WakeResult.SENT, result)
            assertEquals(listOf(CLAUDE), asked)
            assertEquals(listOf(CHAT), backend.sent)
            assertEquals(listOf(CHAT to CLAUDE), marked)
        }

    @Test
    fun `a chat that is working is left for a later round, and one whose runtime is gone is given up`() =
        runBlocking {
            val backend = Backend()
            var marked = 0
            val busy = ChatWaker({ backend }, { setOf(CHAT) }, { _, _ -> marked++ })
            val gone = ChatWaker({ null }, { emptySet() }, { _, _ -> marked++ })

            assertEquals(WakeResult.BUSY, busy.wake(WatchSession(CHAT, CLAUDE), "It ended."))
            assertEquals(WakeResult.GONE, gone.wake(WatchSession(CHAT, null), "It ended."))
            assertEquals(emptyList<String>(), backend.sent)
            assertEquals(0, marked)
        }

    private companion object {
        const val CLAUDE = "claude-code-local"

        /** The chat that set up the watch. */
        const val CHAT = "ses_a"
    }
}
