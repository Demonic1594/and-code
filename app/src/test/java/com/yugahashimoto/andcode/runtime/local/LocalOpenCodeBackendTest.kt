package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.acp.AcpProtocolCodec
import com.yugahashimoto.andcode.core.acp.AcpRpcException
import com.yugahashimoto.andcode.core.api.ContextUsage
import com.yugahashimoto.andcode.core.api.OpenCodeApi
import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.core.api.OpenCodeEvent
import com.yugahashimoto.andcode.core.api.OpenCodeFileChange
import com.yugahashimoto.andcode.core.api.OpenCodeMessage
import com.yugahashimoto.andcode.core.api.OpenCodeMessageInfo
import com.yugahashimoto.andcode.core.api.OpenCodeModelReference
import com.yugahashimoto.andcode.core.api.OpenCodePart
import com.yugahashimoto.andcode.core.api.OpenCodeSessionTokens
import com.yugahashimoto.andcode.core.api.OpenCodeTime
import com.yugahashimoto.andcode.core.api.OpenCodeTodo
import com.yugahashimoto.andcode.core.api.OpenCodeV2ApiClient
import com.yugahashimoto.andcode.core.api.PromptAttachment
import com.yugahashimoto.andcode.core.api.PromptRequest
import com.yugahashimoto.andcode.core.api.sessionIdOrNull
import com.yugahashimoto.andcode.core.diagnostics.inspectRun
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import com.yugahashimoto.andcode.data.repository.transportResumePlan
import com.yugahashimoto.andcode.runtime.PermissionResponse
import com.yugahashimoto.andcode.runtime.PromptStoppedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Suppress("LargeClass")
class LocalOpenCodeBackendTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val runtimes = mutableListOf<LocalOpenCodeAcpRuntime>()
    private val serverThreads = mutableListOf<Thread>()

    @After
    fun tearDown() {
        runBlocking { runtimes.forEach { runCatching { it.stop() } } }
        serverThreads.forEach { it.interrupt() }
    }

    @Test
    fun `listSessions and listArchivedSessions paginate across cursors`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> {
                            val cursor = (params?.get("cursor") as? JsonPrimitive)?.contentOrNull
                            val page =
                                if (cursor == null) {
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_1", "/workspace/app", "First"))
                                        }
                                        put("nextCursor", "page-2")
                                    }
                                } else {
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_2", "/workspace/app", "Second"))
                                            add(sessionObj("ses_3", "/workspace/app", "Archived on page 2"))
                                        }
                                    }
                                }
                            send(rpcResult(id, page))
                        }
                    }
                }

            backend.archiveSession("ses_3")

            val active = backend.listSessions()
            val archived = backend.listArchivedSessions()
            val single = backend.session("ses_3")

            assertEquals(listOf("ses_1", "ses_2"), active.map { it.id })
            assertEquals(listOf("ses_3"), archived.map { it.id })
            assertEquals("ses_3", single.id)
            assertTrue(single.time.archived != null)
        }

    @Test
    fun `archiveSession for unknown session does not pollute archived store`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_1", "/workspace/app", "First"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val result = runCatching { backend.archiveSession("foreign_claude_session") }

            assertTrue(result.isFailure)
            val archivedFile = File(runtimeDir, "opencode-archived-sessions.json")
            assertTrue(!archivedFile.exists() || !archivedFile.readText().contains("foreign_claude_session"))
        }

    @Test
    fun `unarchiveSession keeps archived state when session lookup fails`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val failList = AtomicBoolean(false)
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            if (failList.get()) {
                                send(rpcError(id, -32000, "temporary lookup error"))
                            } else {
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_1", "/workspace/app", "First"))
                                            }
                                        },
                                    ),
                                )
                            }
                    }
                }

            backend.archiveSession("ses_1")
            failList.set(true)

            val result = runCatching { backend.unarchiveSession("ses_1") }

            assertTrue(result.isFailure)
            failList.set(false)
            assertEquals(listOf("ses_1"), backend.listArchivedSessions().map { it.id })
        }

    @Test
    fun `concurrent cold-start callers wait for initialize before sending session requests`() =
        runBlocking {
            val initializeReceived = CompletableDeferred<Unit>()
            val releaseInitialize = CompletableDeferred<Unit>()
            val initializeResponseSent = AtomicBoolean(false)
            val requestsBeforeInitializeResponse = CopyOnWriteArrayList<String>()
            val backend =
                createBackend(
                    onStdinLine = { line ->
                        val method =
                            runCatching {
                                Json.parseToJsonElement(line).jsonObject["method"]?.jsonPrimitive?.content
                            }.getOrNull()
                        if (method != null && !initializeResponseSent.get()) {
                            requestsBeforeInitializeResponse += method
                        }
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> {
                            initializeReceived.complete(Unit)
                            runBlocking { releaseInitialize.await() }
                            initializeResponseSent.set(true)
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        }

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            val first = async(Dispatchers.IO) { backend.listSessions() }
            withTimeout(5_000) { initializeReceived.await() }
            val second = async(Dispatchers.IO) { backend.listSessions() }
            delay(300)

            assertTrue(
                "session request reached the process before initialize completed: $requestsBeforeInitializeResponse",
                requestsBeforeInitializeResponse.none { it == "session/list" },
            )

            releaseInitialize.complete(Unit)
            assertTrue(withTimeout(5_000) { first.await() }.isEmpty())
            assertTrue(withTimeout(5_000) { second.await() }.isEmpty())
        }

    @Test
    fun `failed initialize does not leave a usable client and the next call relaunches`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val (backend, runtime) =
                createBackendWithRuntime(
                    onSpawn = { spawnCount.incrementAndGet() },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            if (spawnCount.get() == 1) {
                                send(rpcError(id, -32000, "initialize exploded"))
                            } else {
                                send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            }

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            val firstError = runCatching { backend.listSessions() }.exceptionOrNull()

            assertTrue(firstError is AcpRpcException)
            assertTrue(firstError?.message?.contains("initialize exploded") == true)
            assertFalse(runtime.isProcessRunning())
            assertEquals(1, spawnCount.get())
            assertTrue(withTimeout(5_000) { backend.listSessions() }.isEmpty())
            assertEquals(2, spawnCount.get())
        }

    @Test
    fun `sendMessage fails without sending a prompt when the model config option is rejected`() =
        runBlocking {
            val promptRequests = AtomicInteger(0)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_model") }))

                        SET_CONFIG_OPTION ->
                            if ((params?.get("configId") as? JsonPrimitive)?.contentOrNull == MODEL_CONFIG_ID) {
                                send(rpcError(id, -32602, "Model not found: removed/model"))
                            } else {
                                send(rpcResult(id, buildJsonObject {}))
                            }

                        "session/prompt" -> {
                            promptRequests.incrementAndGet()
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Model", directory = "/workspace/app")
            val error =
                runCatching {
                    backend.sendMessage(
                        sessionId = "ses_model",
                        request =
                            PromptRequest(
                                text = "hi",
                                providerId = "removed",
                                modelId = "model",
                            ),
                    )
                }.exceptionOrNull()

            assertTrue(error is AcpRpcException)
            assertTrue(error?.message?.contains("Model not found: removed/model") == true)
            assertEquals(0, promptRequests.get())
            assertTrue(backend.storedMessages("ses_model").isEmpty())
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `the context the server reports in usage_update is what the chat reads`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_usage") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(usageUpdate(sid, used = 41_000L, size = 200_000L, cost = 0.5))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Usage", directory = "/workspace/app")
            assertNull(backend.contextUsage("ses_usage"))
            sendAndAwaitIdle(backend, "ses_usage", PromptRequest(text = "hi"))

            assertEquals(ContextUsage(usedTokens = 41_000L, windowTokens = 200_000L), backend.contextUsage("ses_usage"))
        }

    @Test
    fun `summarizeSession returns only after the compaction turn ends`() =
        runBlocking {
            val compactStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_compact") }))
                        "session/prompt" -> {
                            compactStarted.countDown()
                            // The compaction turn ends only once the test lets it.
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Compact", directory = "/workspace/app")
            val summarize = async(Dispatchers.IO) { backend.summarizeSession("ses_compact", "p", "m") }
            assertTrue(compactStarted.await(5, TimeUnit.SECONDS))
            delay(NO_DIFF_TIMEOUT_MILLIS)
            assertFalse(summarize.isCompleted)

            release.countDown()
            assertTrue(withTimeout(5_000) { summarize.await() })
        }

    @Test
    fun `each assistant turn stores the model it ran on`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_models") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Models", directory = "/workspace/app")
            sendAndAwaitIdle(
                backend,
                "ses_models",
                PromptRequest(text = "first", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                backend,
                "ses_models",
                PromptRequest(text = "second", providerId = "openai", modelId = "gpt-5"),
            )

            val assistantModels =
                backend.storedMessages("ses_models")
                    .filter { it.info.role == "assistant" }
                    .map { it.info.model }
            assertEquals(
                listOf(
                    OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                    OpenCodeModelReference("openai", "gpt-5"),
                ),
                assistantModels,
            )
        }

    @Test
    fun `an assistant turn without a prompt model uses the session config model`() =
        runBlocking {
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("sessionId", "ses_config_model")
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("anthropic", "claude-sonnet-4-5"))
                                        }
                                    },
                                ),
                            )
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Config Model", directory = "/workspace/app")
            sendAndAwaitIdle(backend, "ses_config_model", PromptRequest(text = "hi"))

            val assistant = backend.storedMessages("ses_config_model").single { it.info.role == "assistant" }
            assertEquals(
                OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                assistant.info.model,
            )
        }

    @Test
    fun `a model switch survives reopening a session after an app restart`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val firstHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_models") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir, handler = firstHandler)

            firstBackend.createSession(title = "Models", directory = "/workspace/app")
            sendAndAwaitIdle(
                firstBackend,
                "ses_models",
                PromptRequest(text = "first", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                firstBackend,
                "ses_models",
                PromptRequest(text = "second", providerId = "openai", modelId = "gpt-5"),
            )
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_models", "/workspace/app", "Models"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "user_message_chunk", "first"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(sessionUpdateText(sid, "user_message_chunk", "second"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("openai", "gpt-5"))
                                        }
                                    },
                                ),
                            )
                        }
                    }
                }

            val messages = reopened.listMessages("ses_models")
            assertEquals(
                listOf(
                    OpenCodeModelReference("anthropic", "claude-sonnet-4-5"),
                    OpenCodeModelReference("openai", "gpt-5"),
                ),
                messages.filter { it.info.role == "assistant" }.map { it.info.model },
            )
            assertEquals(messages, reopened.storedMessages("ses_models"))
        }

    @Test
    fun `a failed turn in the cache does not shift models on replay`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            var prompts = 0
            val firstHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_retry") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" ->
                            if (prompts++ == 0) {
                                send(rpcError(id, -32603, "provider failed"))
                            } else {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                    }
                }
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir, handler = firstHandler)

            firstBackend.createSession(title = "Retry", directory = "/workspace/app")
            sendAndAwaitIdle(
                firstBackend,
                "ses_retry",
                PromptRequest(text = "retry me", providerId = "anthropic", modelId = "claude-sonnet-4-5"),
            )
            sendAndAwaitIdle(
                firstBackend,
                "ses_retry",
                PromptRequest(text = "retry me", providerId = "openai", modelId = "gpt-5"),
            )
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_retry", "/workspace/app", "Retry"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "user_message_chunk", "retry me"))
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("configOptions") {
                                            add(modelConfigOption("openai", "gpt-5"))
                                        }
                                    },
                                ),
                            )
                        }
                    }
                }

            val messages = reopened.listMessages("ses_retry")
            assertEquals(
                listOf(OpenCodeModelReference("openai", "gpt-5")),
                messages.filter { it.info.role == "assistant" }.map { it.info.model },
            )
            assertEquals(messages, reopened.storedMessages("ses_retry"))
        }

    @Test
    fun `reopening history does not revive interrupted tools or change completed ones`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))
                        "session/load" -> {
                            for (status in listOf("completed", "in_progress", "pending")) {
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "session/update")
                                        putJsonObject("params") {
                                            put("sessionId", "ses_hist")
                                            putJsonObject("update") {
                                                put("sessionUpdate", "tool_call")
                                                put("toolCallId", status)
                                                put("title", "Check")
                                                put("status", status)
                                            }
                                        }
                                    },
                                )
                            }
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            backend.createSession(title = "History", directory = "/workspace/app")
            val messages = backend.listMessages("ses_hist")
            assertEquals(
                listOf("completed", "error", "error"),
                messages.single().parts.map { it.state?.get("status")?.jsonPrimitive?.content },
            )
            assertNull(inspectRun(messages).runningTool)
            assertEquals(messages, backend.storedMessages("ses_hist"))
        }

    @Test
    fun `concurrent history loads for one session replay once and share the transcript`() =
        runBlocking {
            val loadCount = AtomicInteger(0)
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            loadCount.incrementAndGet()
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            backend.createSession(title = "History", directory = "/workspace/app")
            val first = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
            assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
            val second = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
            delay(200)
            releaseReplay.countDown()

            val firstMessages = withTimeout(5_000) { first.await() }
            val secondMessages = withTimeout(5_000) { second.await() }

            assertEquals(1, loadCount.get())
            assertEquals(firstMessages, secondMessages)
            assertEquals(
                listOf("hello", "world"),
                firstMessages.flatMap { message -> message.parts.mapNotNull { it.text } },
            )
            val storedTexts =
                backend.storedMessages("ses_hist").flatMap { message -> message.parts.mapNotNull { it.text } }
            assertEquals(1, storedTexts.count { it == "hello" })
            assertEquals(1, storedTexts.count { it == "world" })
        }

    @Test
    fun `a history load the chat gives up on still finishes without leaking into the live chat`() =
        runBlocking {
            val loadCount = AtomicInteger(0)
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            loadCount.incrementAndGet()
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }
            val events = CopyOnWriteArrayList<OpenCodeEvent>()
            val collector =
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    backend.events().collect { events += it }
                }
            try {
                backend.createSession(title = "History", directory = "/workspace/app")
                val gaveUp = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
                assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
                gaveUp.cancelAndJoin()
                releaseReplay.countDown()

                withTimeout(5_000) {
                    while (backend.storedMessages("ses_hist").size < 2) {
                        delay(20)
                    }
                }
                assertEquals(
                    listOf("hello", "world"),
                    backend.listMessages("ses_hist").flatMap { message -> message.parts.mapNotNull { it.text } },
                )
                assertEquals(1, loadCount.get())
                assertTrue(events.none { it is OpenCodeEvent.MessagePartUpdated })
            } finally {
                releaseReplay.countDown()
                collector.cancel()
            }
        }

    @Test
    fun `a prompt waits for a running history replay and stopping the chat drops it`() =
        runBlocking {
            val replayStarted = CountDownLatch(1)
            val releaseReplay = CountDownLatch(1)
            val prompts = AtomicInteger(0)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_hist") }))

                        "session/load" -> {
                            send(sessionUpdateText("ses_hist", "user_message_chunk", "hello"))
                            replayStarted.countDown()
                            assertTrue(releaseReplay.await(5, TimeUnit.SECONDS))
                            send(sessionUpdateText("ses_hist", "agent_message_chunk", "world"))
                            send(rpcResult(id, buildJsonObject {}))
                        }

                        "session/prompt" -> {
                            prompts.incrementAndGet()
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            try {
                backend.createSession(title = "History", directory = "/workspace/app")
                val load = async(Dispatchers.IO) { backend.listMessages("ses_hist") }
                assertTrue(replayStarted.await(5, TimeUnit.SECONDS))
                val sent = async(Dispatchers.IO) { runCatching { backend.sendMessage("ses_hist", PromptRequest(text = "next")) } }
                delay(200)
                assertFalse(sent.isCompleted)

                assertTrue(backend.abortSession("ses_hist"))
                assertTrue(withTimeout(5_000) { sent.await() }.exceptionOrNull() is PromptStoppedException)
                releaseReplay.countDown()
                assertEquals(
                    listOf("hello", "world"),
                    withTimeout(5_000) { load.await() }.flatMap { message -> message.parts.mapNotNull { it.text } },
                )
                delay(200)
                assertEquals(0, prompts.get())
            } finally {
                releaseReplay.countDown()
            }
        }

    @Test
    fun `a failed history replay shows the chat's saved messages`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            val (firstBackend, firstRuntime) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_saved") }))
                        "session/set_config_option" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "reply"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }
            firstBackend.createSession(title = "Saved", directory = "/workspace/app")
            sendAndAwaitIdle(firstBackend, "ses_saved", PromptRequest(text = "keep me"))
            val saved = firstBackend.storedMessages("ses_saved")
            firstRuntime.stop()

            val (reopened, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_saved", "/workspace/app", "Saved"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> send(rpcError(id, -32603, "session/load failed"))
                    }
                }

            val messages = reopened.listMessages("ses_saved")
            assertEquals(
                listOf("keep me", "reply"),
                messages.flatMap { message -> message.parts.mapNotNull { it.text } },
            )
            assertEquals(saved, reopened.storedMessages("ses_saved"))
        }

    @Test
    fun `history loads for different sessions do not block each other`() =
        runBlocking {
            val slowLoadStarted = CountDownLatch(1)
            val releaseSlowLoad = CountDownLatch(1)
            val sessionNumber = AtomicInteger(0)
            val replayExecutor = Executors.newSingleThreadExecutor()
            try {
                val backend =
                    createBackend { method, id, params, send ->
                        when (method) {
                            "initialize" ->
                                send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                            "session/new" -> {
                                val sessionId =
                                    if (sessionNumber.incrementAndGet() == 1) "ses_slow" else "ses_fast"
                                send(rpcResult(id, buildJsonObject { put("sessionId", sessionId) }))
                            }

                            "session/load" ->
                                if ((params?.get("sessionId") as? JsonPrimitive)?.contentOrNull == "ses_slow") {
                                    replayExecutor.execute {
                                        slowLoadStarted.countDown()
                                        releaseSlowLoad.await(5, TimeUnit.SECONDS)
                                        send(sessionUpdateText("ses_slow", "user_message_chunk", "slow"))
                                        send(rpcResult(id, buildJsonObject {}))
                                    }
                                } else {
                                    send(sessionUpdateText("ses_fast", "user_message_chunk", "fast"))
                                    send(rpcResult(id, buildJsonObject {}))
                                }
                        }
                    }

                backend.createSession(title = "Slow", directory = "/workspace/app")
                backend.createSession(title = "Fast", directory = "/workspace/app")
                val slow = async(Dispatchers.IO) { backend.listMessages("ses_slow") }
                assertTrue(slowLoadStarted.await(5, TimeUnit.SECONDS))

                val fastMessages = withTimeout(2_000) { backend.listMessages("ses_fast") }
                assertEquals(
                    listOf("fast"),
                    fastMessages.flatMap { message -> message.parts.mapNotNull { it.text } },
                )

                releaseSlowLoad.countDown()
                assertEquals(
                    listOf("slow"),
                    withTimeout(5_000) { slow.await() }.flatMap { message -> message.parts.mapNotNull { it.text } },
                )
            } finally {
                releaseSlowLoad.countDown()
                replayExecutor.shutdownNow()
            }
        }

    @Test
    fun `beforeLaunch runs before each ACP launch and is skipped when the process is reused`() =
        runBlocking {
            val lifecycle = CopyOnWriteArrayList<String>()
            val spawnCount = AtomicInteger(0)
            val closeStdoutRef = AtomicReference<(() -> Unit)?>(null)
            val (backend, runtime) =
                createBackendWithRuntime(
                    beforeLaunch = { lifecycle += "beforeLaunch" },
                    onSpawn = { closeStdout ->
                        spawnCount.incrementAndGet()
                        lifecycle += "spawn"
                        closeStdoutRef.set(closeStdout)
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            backend.listSessions()
            assertEquals(listOf("beforeLaunch", "spawn"), lifecycle)
            assertEquals(1, spawnCount.get())

            backend.listSessions()
            assertEquals(listOf("beforeLaunch", "spawn"), lifecycle)
            assertEquals(1, spawnCount.get())

            closeStdoutRef.get()?.invoke()
            withTimeout(5_000) {
                while (runtime.isProcessRunning()) {
                    delay(10)
                }
            }
            backend.listSessions()

            assertEquals(listOf("beforeLaunch", "spawn", "beforeLaunch", "spawn"), lifecycle)
            assertEquals(2, spawnCount.get())
        }

    @Test
    fun `throwing beforeLaunch does not prevent the ACP launch`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val (backend, _) =
                createBackendWithRuntime(
                    beforeLaunch = { error("recovery failed") },
                    onSpawn = { spawnCount.incrementAndGet() },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" ->
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))

                        "session/list" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                    }
                }

            assertTrue(withTimeout(5_000) { backend.listSessions() }.isEmpty())
            assertEquals(1, spawnCount.get())
        }

    @Test
    fun `prompt streams text and handles permission and elicitation requests over ACP stdio`() =
        runBlocking {
            val recordedResponses = CopyOnWriteArrayList<JsonObject>()
            val permissionResponseReceived = CompletableDeferred<JsonObject>()
            val pendingPromptId = AtomicReference<JsonPrimitive?>()
            val sendFrame = AtomicReference<(JsonObject) -> Unit>()
            val backend =
                createBackend(
                    onClientResponse = { frame ->
                        recordedResponses += frame
                        if (frame["id"]?.jsonPrimitive?.content == "perm-1") {
                            permissionResponseReceived.complete(frame)
                            sendFrame.get()?.let { send ->
                                send(sessionUpdateText("ses_live", "agent_message_chunk", "Hello over ACP"))
                                send(rpcResult(pendingPromptId.get(), buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_live") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            sendFrame.set(send)
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", "perm-1")
                                    put("method", "session/request_permission")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_live")
                                        putJsonObject("toolCall") {
                                            put("toolCallId", "tc-1")
                                            put("title", "Bash")
                                        }
                                        putJsonArray("options") {
                                            add(
                                                buildJsonObject {
                                                    put("optionId", "opt-allow")
                                                    put("name", "Allow once")
                                                    put("kind", "allow_once")
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }

            val session = backend.createSession(title = "ACP Chat", directory = "/workspace/app")
            assertEquals("ses_live", session.id)

            val permissionDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionAsked } as OpenCodeEvent.PermissionAsked
                    }
                }
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_live" }
                    }
                }

            backend.sendMessage(
                sessionId = "ses_live",
                request = PromptRequest(text = "hi"),
            )

            val asked = permissionDeferred.await()
            assertTrue(backend.respondToPermission("ses_live", asked.request.id, PermissionResponse.ONCE, remember = false))
            withTimeout(5_000) { permissionResponseReceived.await() }
            idleDeferred.await()

            val stored = backend.storedMessages("ses_live")
            assertTrue(stored.any { msg -> msg.parts.any { it.text?.contains("Hello over ACP") == true } })
            assertTrue(recordedResponses.any { it["id"]?.jsonPrimitive?.content == "perm-1" })
            assertFalse(backend.health().version.isNullOrBlank())
        }

    @Test
    fun `forkSession directory mismatch retry updates returned directory and sessionDirectories`() =
        runBlocking {
            val forkCwds = CopyOnWriteArrayList<Pair<String, String>>()
            val backend =
                createBackend { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        "session/fork" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            val cwd = params?.get("cwd")?.jsonPrimitive?.content.orEmpty()
                            forkCwds += sid to cwd
                            if (sid == "ses_orig" && cwd != "/workspace/real-repo") {
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        if (id != null) put("id", id)
                                        putJsonObject("error") {
                                            put("code", -32000)
                                            put("message", "Directory mismatch")
                                            putJsonObject("data") {
                                                put("directory", "/workspace/real-repo")
                                            }
                                        }
                                    },
                                )
                            } else {
                                val nextId = if (sid == "ses_orig") "ses_forked" else "ses_forked_2"
                                send(rpcResult(id, buildJsonObject { put("sessionId", nextId) }))
                            }
                        }
                    }
                }

            val forked = backend.forkSession("ses_orig")
            assertEquals("ses_forked", forked.id)
            assertEquals("/workspace/real-repo", forked.directory)

            val secondFork = backend.forkSession("ses_forked")
            assertEquals("ses_forked_2", secondFork.id)
            assertEquals("/workspace/real-repo", secondFork.directory)
            assertEquals("ses_forked" to "/workspace/real-repo", forkCwds.last())
        }

    @Test
    fun `abortSession and cancelled stopReason emit MessageAbortedError and clear needsForeground`() =
        runBlocking {
            val pendingPromptId = AtomicReference<JsonPrimitive?>(null)
            val promptStarted = CountDownLatch(1)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_abort") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            send(elicitationRequest("q", "ses_abort", "target", "Target"))
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", "p")
                                    put("method", "session/request_permission")
                                    putJsonObject("params") { put("sessionId", "ses_abort") }
                                },
                            )
                            promptStarted.countDown()
                        }
                        "session/cancel" -> {
                            pendingPromptId.getAndSet(null)?.let { promptId ->
                                send(rpcResult(promptId, buildJsonObject { put("stopReason", "cancelled") }))
                            }
                        }
                    }
                }

            backend.createSession(title = "Abort Test", directory = "/workspace/app")

            val permission =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionAsked } as OpenCodeEvent.PermissionAsked
                    }
                }
            val expired =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.PermissionReplied } as OpenCodeEvent.PermissionReplied
                    }
                }
            val abortedDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first {
                            it is OpenCodeEvent.SessionError &&
                                it.sessionId == "ses_abort" &&
                                it.name == "MessageAbortedError"
                        } as OpenCodeEvent.SessionError
                    }
                }
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_abort" }
                    }
                }

            backend.sendMessage("ses_abort", PromptRequest(text = "long task"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.needsForeground.value)

            val pending = permission.await().request
            assertEquals(1, backend.pendingQuestions(directory = null).size)
            assertTrue(backend.abortSession("ses_abort"))
            assertEquals(pending.id, expired.await().requestId)
            assertTrue(backend.pendingQuestions(directory = null).isEmpty())
            assertFalse(backend.respondToPermission("ses_abort", pending.id, PermissionResponse.ONCE, remember = false))

            val aborted = abortedDeferred.await()
            assertEquals("MessageAbortedError", aborted.name)
            idleDeferred.await()

            withTimeout(5_000) {
                while (runtime.needsForeground.value) {
                    delay(10)
                }
            }
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `elicitation round trip answers and rejects questions over ACP`() =
        runBlocking {
            val recordedResponses = CopyOnWriteArrayList<JsonObject>()
            val pendingPromptId = AtomicReference<JsonPrimitive?>(null)
            val sendRef = AtomicReference<((JsonObject) -> Unit)?>(null)
            val remaining = AtomicInteger(2)
            val backend =
                createBackend(
                    onClientResponse = { frame ->
                        recordedResponses += frame
                        if (remaining.decrementAndGet() == 0) {
                            val promptId = pendingPromptId.getAndSet(null)
                            if (promptId != null) {
                                sendRef.get()?.invoke(rpcResult(promptId, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    },
                ) { method, id, _, send ->
                    sendRef.set(send)
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_elicit") }))
                        "session/prompt" -> {
                            pendingPromptId.set(id)
                            send(elicitationRequest("elicit-1", "ses_elicit", "target", "Target"))
                            send(elicitationRequest("elicit-2", "ses_elicit", "confirm", "Confirm"))
                        }
                    }
                }

            backend.createSession(title = "Elicit", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_elicit" }
                    }
                }

            backend.sendMessage("ses_elicit", PromptRequest(text = "ask me"))

            val pending =
                withTimeout(5_000) {
                    while (backend.pendingQuestions(directory = null).size < 2) {
                        delay(10)
                    }
                    backend.pendingQuestions(directory = null)
                }
            val firstQuestion = pending.first { it.questions.firstOrNull()?.question == "Target" }
            val secondQuestion = pending.first { it.questions.firstOrNull()?.question == "Confirm" }

            assertTrue(backend.answerQuestion(firstQuestion.id, listOf(listOf("staging")), directory = null))
            assertTrue(backend.rejectQuestion(secondQuestion.id, directory = null))
            idleDeferred.await()

            val acceptResp = recordedResponses.first { it["id"]?.jsonPrimitive?.content == "elicit-1" }
            val acceptResult = acceptResp["result"]?.jsonObject
            assertEquals("accept", acceptResult?.get("action")?.jsonPrimitive?.content)
            assertEquals("staging", acceptResult?.get("content")?.jsonObject?.get("target")?.jsonPrimitive?.content)

            val rejectResp = recordedResponses.first { it["id"]?.jsonPrimitive?.content == "elicit-2" }
            val rejectAction = rejectResp["result"]?.jsonObject?.get("action")?.jsonPrimitive?.content
            assertTrue(rejectAction == "decline" || rejectAction == "cancel")
        }

    @Test
    fun `process stdout EOF triggers handleProcessEnded cleanly and respawns lazily on next call`() =
        runBlocking {
            val spawnCount = AtomicInteger(0)
            val closeStdoutRef = AtomicReference<(() -> Unit)?>(null)
            val (backend, runtime) =
                createBackendWithRuntime(
                    onSpawn = { closeStdout ->
                        spawnCount.incrementAndGet()
                        closeStdoutRef.set(closeStdout)
                    },
                ) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_spawn_${spawnCount.get()}", "/workspace/app", "Live"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val firstList = backend.listSessions()
            assertEquals(listOf("ses_spawn_1"), firstList.map { it.id })
            assertEquals(1, spawnCount.get())

            // Simulate sudden stdout EOF without explicit stop().
            closeStdoutRef.get()?.invoke()

            withTimeout(5_000) {
                while (runtime.isProcessRunning()) {
                    delay(10)
                }
            }

            // Next call lazily spawns a fresh ACP process.
            val secondList = backend.listSessions()
            assertEquals(listOf("ses_spawn_2"), secondList.map { it.id })
            assertEquals(2, spawnCount.get())
            assertEquals(1, runtime.metrics()?.restartCount)
        }

    @Test
    fun `listProviders lists every CLI model before any session exists and keeps them when the CLI fails`() =
        runBlocking {
            // A new chat has no ACP session, so the picker depends on `opencode models --verbose`
            // alone; its output runs well past the command runner's default 4,000-character cap.
            val verbose =
                buildString {
                    repeat(300) { index ->
                        appendLine("anthropic/model-$index")
                        appendLine("{")
                        appendLine("  \"id\": \"model-$index\",")
                        appendLine("  \"providerID\": \"anthropic\",")
                        appendLine("  \"name\": \"Model $index\",")
                        appendLine("  \"api\": { \"url\": \"https://api.anthropic.com/v1\", \"npm\": \"@ai-sdk/anthropic\" },")
                        appendLine("  \"limit\": { \"context\": 200000, \"output\": 16384 }")
                        appendLine("}")
                    }
                }
            assertTrue(verbose.length in 4_001 until LocalOpenCodeAcpRuntime.CLI_OUTPUT_LIMIT_CHARS)
            val calls = AtomicInteger()
            val runtime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = temporaryFolder.newFolder("models-before-session"),
                    installedRuntimeProvider = { null },
                    processStarter = { error("listing models must not launch ACP") },
                    commandRunner = { command, _, _ ->
                        if (command.contains("models --verbose") && calls.getAndIncrement() == 0) {
                            LocalRuntimeCommandResult(exitCode = 0, output = verbose)
                        } else {
                            LocalRuntimeCommandResult(exitCode = 124, output = "timed out")
                        }
                    },
                )

            val first = runtime.listProviders().all.single { it.id == ANTHROPIC }
            assertEquals(300, first.models.size)
            assertEquals("Model 0", first.models["model-0"]?.name)

            val second = runtime.listProviders().all.single { it.id == ANTHROPIC }
            assertEquals(300, second.models.size)
        }

    @Test
    fun `providerDirectory lists providers that are not connected yet and reuses the auth methods it read`() =
        runBlocking {
            // `opencode models` names only connected providers, so the settings screen needs the
            // server's `/provider` catalogue to offer anything to connect.
            val server = MockWebServer()
            server.start()
            try {
                server.enqueue(
                    MockResponse().setBody(
                        """
                        {"all":[
                          {"id":"anthropic","name":"Anthropic","models":{"claude-x":{"id":"claude-x","name":"Claude X"}}},
                          {"id":"openai","name":"OpenAI","models":{"gpt-x":{"id":"gpt-x","name":"GPT X"}}}
                        ],"default":{"anthropic":"claude-x"},"connected":["anthropic"]}
                        """.trimIndent(),
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"openai":[{"type":"oauth","label":"ChatGPT Plus/Pro"}]}"""))
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = temporaryFolder.newFolder("provider-directory"),
                        installedRuntimeProvider = { null },
                        processStarter = { error("listing providers must not launch ACP") },
                        commandRunner = { command, _, _ ->
                            if (command.contains("models --verbose")) {
                                LocalRuntimeCommandResult(
                                    exitCode = 0,
                                    output = "anthropic/claude-x\n{\n  \"id\": \"claude-x\",\n  \"name\": \"Claude X (CLI)\"\n}\n",
                                )
                            } else {
                                LocalRuntimeCommandResult(exitCode = 1, output = "")
                            }
                        },
                        ephemeralHttp = mockBridge(server),
                    )

                // The chat's list stays what the CLI says can be used.
                assertEquals(listOf(ANTHROPIC), runtime.listProviders().all.map { it.id })

                val directory = runtime.providerDirectory()
                assertEquals(setOf(ANTHROPIC, OPENAI), directory.all.map { it.id }.toSet())
                assertEquals(listOf(ANTHROPIC), directory.connected)
                val anthropic = directory.all.single { it.id == ANTHROPIC }
                assertEquals("Anthropic", anthropic.name)
                assertEquals("Claude X (CLI)", anthropic.models["claude-x"]?.name)
                // Providers nobody can use yet are listed by name only.
                assertTrue(directory.all.single { it.id == OPENAI }.models.isEmpty())

                // The auth methods came back with the same server start; no second one is needed.
                assertEquals("ChatGPT Plus/Pro", runtime.providerAuthMethods()[OPENAI]?.single()?.label)
                assertEquals(2, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `providerDirectory keeps the last catalogue when the server cannot start, and uses listProviders before one`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val serverStarts = mockBridge(server)
                var serverUp = false
                var failedStarts = 0
                val bridge =
                    object : EphemeralOpenCodeHttpBridge by serverStarts {
                        override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T {
                            if (!serverUp) {
                                failedStarts++
                                error("opencode serve exited early")
                            }
                            return serverStarts.withClient(block)
                        }
                    }
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = temporaryFolder.newFolder("provider-directory-fallback"),
                        installedRuntimeProvider = { null },
                        processStarter = { error("listing providers must not launch ACP") },
                        ephemeralHttp = bridge,
                    )

                // No catalogue yet: only what listProviders knows, which here is nothing.
                assertTrue(runtime.providerDirectory().all.isEmpty())

                serverUp = true
                server.enqueue(MockResponse().setBody("""{"all":[{"id":"openai","name":"OpenAI"}],"connected":[]}"""))
                server.enqueue(MockResponse().setBody("{}"))
                assertEquals(listOf(OPENAI), runtime.providerDirectory().all.map { it.id })

                serverUp = false
                assertEquals(listOf(OPENAI), runtime.providerDirectory().all.map { it.id })
                assertEquals(2, failedStarts)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `listProviders on OpenCode 2 reads plain model lines and counts every listed provider as connected`() =
        runBlocking {
            // 2.x has no `models --verbose`: it prints bare `provider/model` lines, and only for the
            // providers it can use, including ones connected by OAuth that never touch auth.json.
            val commands = CopyOnWriteArrayList<String>()
            val installed = createFakeInstalledRuntime(temporaryFolder.newFolder("models-two"), OPENCODE_TWO)
            val runtime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = temporaryFolder.newFolder("models-two-runtime"),
                    installedRuntimeProvider = { installed },
                    processStarter = { error("listing models must not launch ACP") },
                    commandRunner = { command, _, _ ->
                        commands += command
                        if (command.contains(MODELS_TWO)) {
                            LocalRuntimeCommandResult(
                                exitCode = 0,
                                output = "INFO service=plugin path=/root/.config/opencode loaded\n$ZAI/glm-4.6\nopencode/big-pickle\n",
                            )
                        } else {
                            LocalRuntimeCommandResult(exitCode = 1, output = "unknown flag")
                        }
                    },
                )

            val catalog = runtime.listProviders()

            assertTrue(commands.single().contains(MODELS_TWO))
            assertEquals(setOf(ZAI, "opencode"), catalog.all.map { it.id }.toSet())
            assertEquals(setOf(GLM), catalog.all.single { it.id == ZAI }.models.keys)
            assertTrue(ZAI in catalog.connected)
        }

    @Test
    fun `listProviders on OpenCode 2 takes context limits and thinking levels from the server, once`() =
        runBlocking {
            // `models --standalone` names models only; without the server's catalog the composer had
            // no context window and the run settings no thinking levels.
            val commands = CopyOnWriteArrayList<String>()
            val runtimeDir = temporaryFolder.newFolder("models-two-http")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val server = MockWebServer()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body =
                            when (request.path.orEmpty().substringBefore('?')) {
                                "/api/integration" -> """{"data":[]}"""
                                "/api/provider" -> """{"data":[{"id":"$ZAI","name":"Z.AI Coding Plan","activation":"enabled"}]}"""
                                "/api/model" ->
                                    """{"data":[{"id":"$GLM","providerID":"$ZAI","name":"GLM","enabled":true,""" +
                                        """"limit":{"context":200000,"output":32000},""" +
                                        """"variants":[{"id":"high","settings":{"thinking":true}}]}]}"""
                                "/api/model/default" -> """{"data":{"id":"$GLM","providerID":"$ZAI"}}"""
                                else -> return MockResponse().setResponseCode(404)
                            }
                        return MockResponse().setHeader(CONTENT_TYPE, JSON_TYPE).setBody(body)
                    }
                }
            server.start()
            try {
                val serverStarts = mockBridge(server, openCodeTwo = true)
                var starts = 0
                val bridge =
                    object : EphemeralOpenCodeHttpBridge by serverStarts {
                        override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T {
                            starts++
                            return serverStarts.withClient(block)
                        }
                    }
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { command, _, _ ->
                            commands += command
                            LocalRuntimeCommandResult(exitCode = 1, output = "")
                        },
                        ephemeralHttp = bridge,
                    )

                val catalog = runtime.listProviders()
                val glm = catalog.all.single { it.id == ZAI }.models.getValue(GLM)
                assertEquals(200_000L, glm.limit?.context)
                assertEquals(setOf("high"), glm.variants.keys)
                assertTrue(ZAI in catalog.connected)
                assertEquals(mapOf(ZAI to GLM), catalog.default)
                // The CLI adds nothing the catalog lacks, so it is not started too.
                assertTrue(commands.isEmpty())

                // A second listing reuses the reading instead of starting the server again.
                runtime.listProviders()
                assertEquals(1, starts)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `listProviders on OpenCode 2 reads the server again once a key is saved`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("models-two-forget")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val sentKeys = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = openCodeTwoServer(sentKeys)
            server.start()
            try {
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error("listing models must not launch ACP") },
                        commandRunner = { _, _, _ -> LocalRuntimeCommandResult(exitCode = 1, output = "") },
                        ephemeralHttp = mockBridge(server, openCodeTwo = true),
                        providerCredentials = memoryCredentials(keys = emptyMap(), managed = emptySet()),
                        providerCatalogReadyTimeoutMillis = 0L,
                    )

                assertTrue(runtime.listProviders().all.none { it.id == ZAI })

                assertTrue(runtime.setProviderApiKey(ZAI, "zk"))

                // The catalog read before the key had nothing connected; the new key must show at once.
                assertEquals(setOf(GLM), runtime.listProviders().all.single { it.id == ZAI }.models.keys)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `providerDirectory on OpenCode 2 hands over only the keys the app manages, once`() =
        runBlocking {
            // 2.x keeps keys in its own database; a key saved here before an update to 2.x never
            // reached it, so the provider showed connected here but had no models there.
            val runtimeDir = temporaryFolder.newFolder("directory-two")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            // A key another tool put in auth.json is not the app's to hand over.
            File(installed.rootfs, AUTH_JSON).apply {
                parentFile?.mkdirs()
                writeText(
                    """{"$ANTHROPIC":{"type":"api","key":"$FOREIGN_KEY"},""" +
                        """"$OPENAI":{"type":"oauth","refresh":"r","access":"a","expires":1}}""",
                )
            }
            val credentials =
                memoryCredentials(
                    keys = mapOf(ZAI to "zk", CUSTOM_PROVIDER to "ck", OPENAI to "old-key"),
                    // OpenAI was switched to sign-in, so its old key is no longer managed.
                    managed = setOf(ZAI, CUSTOM_PROVIDER),
                )
            val customProviders =
                CustomProviderStore(
                    load = {
                        listOf(
                            CustomProviderDefinition(
                                id = CUSTOM_PROVIDER,
                                name = "Acme",
                                baseUrl = "https://acme.test/v1",
                                models = emptyList(),
                            ),
                        )
                    },
                    save = {},
                )
            val sentKeys = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = openCodeTwoServer(sentKeys)
            server.start()
            try {
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error("listing providers must not launch ACP") },
                        commandRunner = { _, _, _ -> LocalRuntimeCommandResult(exitCode = 1, output = "") },
                        ephemeralHttp = mockBridge(server, openCodeTwo = true),
                        providerCredentials = credentials,
                        customProviders = customProviders,
                    )

                val directory = runtime.providerDirectory()

                // Only the managed key of a built-in provider goes over: not the custom provider's,
                // not the unmanaged old key, not the key in auth.json.
                assertEquals(listOf("$ZAI=zk"), sentKeys)
                assertTrue(ZAI in directory.connected)
                assertEquals(setOf(GLM), directory.all.single { it.id == ZAI }.models.keys)

                runtime.providerDirectory()
                assertEquals(1, sentKeys.size)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `providerDirectory on OpenCode 2 does not offer a refused key again`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("directory-two-refused")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val credentials = memoryCredentials(keys = mapOf(ANTHROPIC to "ak"), managed = setOf(ANTHROPIC))
            val sentKeys = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = openCodeTwoServer(sentKeys)
            server.start()
            try {
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error("listing providers must not launch ACP") },
                        commandRunner = { _, _, _ -> LocalRuntimeCommandResult(exitCode = 1, output = "") },
                        ephemeralHttp = mockBridge(server, openCodeTwo = true),
                        providerCredentials = credentials,
                    )

                runtime.providerDirectory()
                runtime.providerDirectory()

                // The server has no such integration and answers 404: offered once, not on every listing.
                assertEquals(listOf("$ANTHROPIC=ak"), sentKeys)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `setProviderApiKey on OpenCode 2 saves the key through the server too`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("set-key-two")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val sentKeys = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = openCodeTwoServer(sentKeys)
            server.start()
            try {
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error(NO_ACP_FOR_KEYS) },
                        ephemeralHttp = mockBridge(server, openCodeTwo = true),
                    )

                assertTrue(runtime.setProviderApiKey(ZAI, "zk"))

                assertEquals(listOf("$ZAI=zk"), sentKeys)
                // auth.json is still written, for a rollback to 1.x.
                assertTrue(File(installed.rootfs, AUTH_JSON).readText().contains("zk"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `setProviderApiKey on OpenCode 2 reports a key the server refuses`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("set-key-two-refused")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val sentKeys = CopyOnWriteArrayList<String>()
            val server = MockWebServer()
            server.dispatcher = openCodeTwoServer(sentKeys)
            server.start()
            try {
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        processStarter = { error(NO_ACP_FOR_KEYS) },
                        ephemeralHttp = mockBridge(server, openCodeTwo = true),
                    )

                assertFalse(runtime.setProviderApiKey(ANTHROPIC, "ak"))
                assertEquals(listOf("$ANTHROPIC=ak"), sentKeys)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `setProviderApiKey on OpenCode 1 writes auth json without starting a server`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("set-key-one")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val runtime =
                LocalOpenCodeAcpRuntime(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    processStarter = { error(NO_ACP_FOR_KEYS) },
                    ephemeralHttp =
                        object : EphemeralOpenCodeHttpBridge {
                            override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T = error(NO_SERVER_ON_ONE)

                            override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T = error(NO_SERVER_ON_ONE)

                            override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T = error(NO_SERVER_ON_ONE)

                            override suspend fun resetAuthSession() = Unit

                            override fun close() = Unit
                        },
                )

            assertTrue(runtime.setProviderApiKey(ZAI, "zk"))
            assertTrue(File(installed.rootfs, AUTH_JSON).readText().contains("zk"))
        }

    /** A credential store held in memory, managing [managed] among [keys]. */
    private fun memoryCredentials(
        keys: Map<String, String>,
        managed: Set<String>,
    ): LocalProviderCredentialStore {
        val stored = keys.toMutableMap()
        val managedIds = managed.toMutableSet()
        return LocalProviderCredentialStore(
            load = { stored.toMap() },
            save = {
                stored.clear()
                stored.putAll(it)
            },
            loadManagedProviderIds = { managedIds.toSet() },
            saveManagedProviderIds = {
                managedIds.clear()
                managedIds.addAll(it)
            },
        )
    }

    /**
     * A minimal OpenCode 2.x server: [ZAI] is a key integration that becomes connected, with one
     * model, once a key is posted to it; it has no other integration, so a key posted for any other
     * provider is refused with 404. Each posted key is recorded as `provider=key`, refused or not.
     */
    private fun openCodeTwoServer(sentKeys: MutableList<String>): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val connected = sentKeys.any { it.startsWith("$ZAI=") }
                val path = request.path.orEmpty().substringBefore('?')
                val keyFor = KEY_POST_PATH.matchEntire(path)?.groupValues?.get(1)
                val body =
                    when {
                        request.method == "POST" && keyFor != null -> {
                            val key = Json.parseToJsonElement(request.body.readUtf8()).jsonObject.getValue("key").jsonPrimitive.content
                            sentKeys += "$keyFor=$key"
                            return MockResponse().setResponseCode(if (keyFor == ZAI) 204 else 404)
                        }
                        request.method == "POST" -> return MockResponse().setResponseCode(404)
                        path == "/api/integration" ->
                            """{"data":[{"id":"$ZAI","name":"Z.AI Coding Plan","methods":[{"type":"key"}],""" +
                                """"connections":${if (connected) "[{\"id\":\"c1\"}]" else "[]"}}]}"""
                        path == "/api/provider" -> {
                            val activation = if (connected) "enabled" else "disabled"
                            """{"data":[{"id":"$ZAI","name":"Z.AI Coding Plan","activation":"$activation"}]}"""
                        }
                        path == "/api/model" ->
                            if (connected) {
                                """{"data":[{"id":"$GLM","providerID":"$ZAI","name":"GLM 4.6","enabled":true}]}"""
                            } else {
                                """{"data":[]}"""
                            }
                        path == "/api/model/default" -> """{"data":null}"""
                        else -> return MockResponse().setResponseCode(404)
                    }
                return MockResponse().setHeader(CONTENT_TYPE, JSON_TYPE).setBody(body)
            }
        }

    @Test
    fun `on OpenCode 2 a custom provider key goes into opencode json instead of the integration API`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val runtimeDir = temporaryFolder.newFolder("v2-custom-key")
                val installed = createFakeInstalledRuntime(runtimeDir, openCodeVersion = "2.5.1")
                val keys = mutableMapOf<String, String>()
                val definitions =
                    mutableListOf(CustomProviderDefinition("acme", "Acme", "https://acme.example/v1", listOf("m1")))
                val credentials =
                    LocalProviderCredentialStore(
                        load = { keys.toMap() },
                        save = {
                            keys.clear()
                            keys.putAll(it)
                        },
                    )
                val custom =
                    CustomProviderStore(
                        load = { definitions.toList() },
                        save = {
                            definitions.clear()
                            definitions.addAll(it)
                        },
                        loadApiKeys = { keys.toMap() },
                    )
                val runtime =
                    LocalOpenCodeAcpRuntime(
                        runtimeDirectory = runtimeDir,
                        installedRuntimeProvider = { installed },
                        ephemeralHttp = mockBridge(server),
                        processStarter = { error("storing a key must not launch ACP") },
                        providerCredentials = credentials,
                        customProviders = custom,
                    )
                val configFile = File(installed.rootfs, "root/.config/opencode/opencode.json")

                fun acmeOptions() =
                    Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!
                        .jsonObject["acme"]!!.jsonObject["options"]!!.jsonObject

                assertTrue(runtime.setProviderApiKey("acme", "sk-acme"))
                assertEquals("sk-acme", acmeOptions()["apiKey"]!!.jsonPrimitive.content)

                // The config screen never shows the key, and saving what it shows keeps the real one.
                val shown = runtime.config().jsonObject
                val shownOptions = shown["provider"]!!.jsonObject["acme"]!!.jsonObject["options"]!!.jsonObject
                assertEquals(LocalOpenCodeAcpRuntime.REDACTED_API_KEY, shownOptions["apiKey"]!!.jsonPrimitive.content)
                runtime.updateConfig(shown)
                assertEquals("sk-acme", acmeOptions()["apiKey"]!!.jsonPrimitive.content)

                assertTrue(runtime.removeProviderAuth("acme"))
                assertFalse("apiKey" in acmeOptions())
                // OpenCode 2.x has no integration for a provider defined in opencode.json.
                assertEquals(0, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `parseModelsVerboseOutput parses JSON metadata blocks cleanly`() {
        val sample =
            """
            anthropic/claude-sonnet-4-5
            {
              "id": "claude-sonnet-4-5",
              "providerID": "anthropic",
              "name": "Claude Sonnet 4.5",
              "status": "active",
              "limit": {
                "context": 200000,
                "output": 16384
              },
              "variants": {
                "high": {
                  "thinking": true
                }
              }
            }
            openai/gpt-5
            """.trimIndent()

        val parsed = LocalOpenCodeAcpRuntime.parseModelsVerboseOutput(sample)
        val claude = parsed["anthropic"]?.get("claude-sonnet-4-5")
        assertEquals("Claude Sonnet 4.5", claude?.name)
        assertEquals("active", claude?.status)
        assertEquals(200_000L, claude?.limit?.context)
        assertEquals(16_384L, claude?.limit?.output)
        assertTrue(claude?.variants?.containsKey("high") == true)

        val gpt = parsed["openai"]?.get("gpt-5")
        assertEquals("gpt-5", gpt?.id)
        assertEquals("openai", gpt?.providerId)
    }

    @Test
    fun `renameSession persists custom title across listSessions and runtime restart`() =
        runBlocking {
            val sharedDir = temporaryFolder.newFolder("rename-persist")
            val serverHandler: (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit =
                { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_rename", "/workspace/app", "Original Server Title"))
                                        }
                                    },
                                ),
                            )
                    }
                }

            val (firstBackend, _) = createBackendWithRuntime(runtimeDir = sharedDir, handler = serverHandler)
            val renamed = firstBackend.renameSession("ses_rename", "My Custom Title")
            assertEquals("My Custom Title", renamed.title)
            assertEquals("My Custom Title", firstBackend.listSessions().single().title)
            assertEquals("My Custom Title", firstBackend.session("ses_rename").title)
            firstBackend.stopProcess()

            // Fresh runtime pointing at the same runtimeDirectory simulates an app restart.
            val (restartedBackend, _) = createBackendWithRuntime(runtimeDir = sharedDir, handler = serverHandler)
            assertEquals("My Custom Title", restartedBackend.listSessions().single().title)
            assertEquals("My Custom Title", restartedBackend.session("ses_rename").title)
        }

    @Test
    fun `listMessages preserves saved file attachments when session load replays text only`() =
        runBlocking {
            val sharedDir = temporaryFolder.newFolder("attachments-persist")
            val (firstBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_att") }))
                        "session/prompt" -> {
                            send(sessionUpdateText("ses_att", "agent_message_chunk", "Looks good"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            firstBackend.createSession(title = "Attach Test", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        firstBackend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_att" }
                    }
                }
            firstBackend.sendMessage(
                sessionId = "ses_att",
                request =
                    PromptRequest(
                        text = "Inspect this screenshot",
                        attachments =
                            listOf(
                                PromptAttachment(
                                    filename = "screen.png",
                                    mime = "image/png",
                                    url = "data:image/png;base64,iVBORw0KGgo=",
                                    workspacePath = "/workspace/screen.png",
                                ),
                            ),
                    ),
            )
            idleDeferred.await()
            firstBackend.stopProcess()

            val (restartedBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") {
                                            add(sessionObj("ses_att", "/workspace/app", "Attach Test"))
                                        }
                                    },
                                ),
                            )
                        "session/load" -> {
                            send(sessionUpdateText("ses_att", "user_message_chunk", "Inspect this screenshot"))
                            send(sessionUpdateText("ses_att", "agent_message_chunk", "Looks good"))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            val messages = restartedBackend.listMessages("ses_att")
            val fileParts = messages.first { it.info.role == "user" }.parts.filter { it.type == "file" }
            assertEquals(1, fileParts.size)
            assertEquals("screen.png", fileParts.single().filename)
            assertEquals("image/png", fileParts.single().mime)

            val persistedUser = restartedBackend.storedMessages("ses_att").first { it.info.role == "user" }
            assertEquals(1, persistedUser.parts.count { it.type == "file" })
        }

    @Test
    fun `replies keep their model and usage, also after session load replays them`() =
        runBlocking {
            val sharedDir = temporaryFolder.newFolder("reply-model")
            val sessionId = "ses_model_usage"
            val prompt = "Explain the build"
            val reply = "It uses Gradle"
            val (firstBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", sessionId) }))
                        SET_CONFIG_OPTION -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            send(sessionUpdateText(sessionId, "agent_message_chunk", reply))
                            // OpenCode 2.x reports the window's fill and the session's cost as the turn settles.
                            send(usageUpdate(sessionId, used = 5000, size = 200000, cost = 0.25))
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("stopReason", "end_turn")
                                        put("usage", Json.parseToJsonElement(PROMPT_USAGE))
                                    },
                                ),
                            )
                        }
                    }
                }

            firstBackend.createSession(title = "Usage", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        firstBackend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == sessionId }
                    }
                }
            firstBackend.sendMessage(
                sessionId = sessionId,
                request = PromptRequest(text = prompt, providerId = ZAI, modelId = GLM_5_4),
            )
            idleDeferred.await()

            val expected = OpenCodeModelReference(providerId = ZAI, modelId = GLM_5_4)
            val saved = firstBackend.storedMessages(sessionId).single { it.info.role == ROLE_ASSISTANT_NAME }
            assertEquals(expected, saved.info.effectiveModel)
            assertEquals(1200L, saved.info.tokens?.input)
            assertEquals(40L, saved.info.tokens?.reasoning)
            assertEquals(7800L, saved.info.tokens?.cache?.read)
            assertEquals(0.25, saved.info.cost ?: 0.0, 1e-9)
            // The turn's summed tokens would read about one window per step; the measured fill is kept instead.
            assertEquals(5000L, saved.info.tokens?.contextUsed)
            // The meter reads the window as OpenCode measured it, not the turn's summed tokens.
            assertEquals(ContextUsage(usedTokens = 5000L, windowTokens = 200000L), firstBackend.contextUsage(sessionId))
            firstBackend.stopProcess()

            val (restartedBackend, _) =
                createBackendWithRuntime(runtimeDir = sharedDir) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        putJsonArray("sessions") { add(sessionObj(sessionId, "/workspace/app", "Usage")) }
                                    },
                                ),
                            )
                        "session/load" -> {
                            send(sessionUpdateText(sessionId, "user_message_chunk", prompt))
                            send(sessionUpdateText(sessionId, "agent_message_chunk", reply))
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            val replayed = restartedBackend.listMessages(sessionId).single { it.info.role == ROLE_ASSISTANT_NAME }
            assertEquals(expected, replayed.info.effectiveModel)
            assertEquals(saved.info.tokens, replayed.info.tokens)
            assertEquals(saved.info.time, replayed.info.time)
            val persisted = restartedBackend.storedMessages(sessionId).single { it.info.role == ROLE_ASSISTANT_NAME }
            assertEquals(expected, persisted.info.effectiveModel)
            assertEquals(saved.info.tokens, persisted.info.tokens)
        }

    @Test
    fun `carryAssistantInfo matches repeated prompts from the newest and falls back to position only when counts agree`() {
        val first = OpenCodeModelReference(providerId = ZAI, modelId = GLM_5_4)
        val second = OpenCodeModelReference(providerId = "openrouter", modelId = "anthropic/claude")
        val again = "again"
        val one = "one"
        val two = "two"

        val saved =
            listOf(
                message("u1", ROLE_USER_NAME, again, created = 10L),
                message("a1", ROLE_ASSISTANT_NAME, one, first, created = 11L),
                message("u2", ROLE_USER_NAME, again, created = 20L),
                message("a2", ROLE_ASSISTANT_NAME, two, second, created = 21L),
            )
        // The replay also holds an older turn the saved list lacks: occurrences count from the newest.
        val replayed =
            listOf(
                message("r0", ROLE_USER_NAME, again),
                message("r1", ROLE_ASSISTANT_NAME, "zero"),
                message("r2", ROLE_USER_NAME, again),
                message("r3", ROLE_ASSISTANT_NAME, one),
                message("r4", ROLE_USER_NAME, again),
                message("r5", ROLE_ASSISTANT_NAME, two),
            )
        val carried = LocalOpenCodeAcpRuntime.carryAssistantInfo(replayed, saved)
        assertNull(carried[1].info.effectiveModel)
        assertEquals(first, carried[3].info.effectiveModel)
        assertEquals(11L, carried[3].info.time.created)
        assertEquals(10L, carried[2].info.time.created)
        assertEquals(OpenCodeSessionTokens(input = 11L), carried[3].info.tokens)
        assertEquals(second, carried[5].info.effectiveModel)

        val unmatched = listOf(message("r0", ROLE_USER_NAME, "other"), message("r1", ROLE_ASSISTANT_NAME, one))
        assertNull(LocalOpenCodeAcpRuntime.carryAssistantInfo(unmatched, saved)[1].info.effectiveModel)

        val oneSaved = saved.take(2)
        assertEquals(first, LocalOpenCodeAcpRuntime.carryAssistantInfo(unmatched, oneSaved)[1].info.effectiveModel)

        // The newest "again" matches by text, so position may not hand that saved reply to "edited" too.
        val editedNewest =
            listOf(
                message("r0", ROLE_USER_NAME, again),
                message("r1", ROLE_ASSISTANT_NAME, one),
                message("r2", ROLE_USER_NAME, "edited"),
                message("r3", ROLE_ASSISTANT_NAME, two),
            )
        val noDoubleCount = LocalOpenCodeAcpRuntime.carryAssistantInfo(editedNewest, saved)
        assertEquals(second, noDoubleCount[1].info.effectiveModel)
        assertNull(noDoubleCount[3].info.tokens)
        assertNull(LocalOpenCodeAcpRuntime.modelReferenceOf("no-slash"))
        assertEquals(second, LocalOpenCodeAcpRuntime.modelReferenceOf("openrouter/anthropic/claude"))
    }

    @Test
    fun `a prompt that names no model saves its own chat's model, not the one another chat set last`() =
        runBlocking {
            val first = "ses_first_model"
            val second = "ses_second_model"
            val newSessions = ArrayDeque(listOf(first to "$ZAI/$GLM_5_4", second to "$ANTHROPIC/claude-test"))
            val (backend, _) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        SET_CONFIG_OPTION -> send(rpcResult(id, buildJsonObject {}))
                        "session/new" -> {
                            val (sessionId, model) = newSessions.removeFirst()
                            if (sessionId == second) {
                                // OpenCode also reports a model change on its own, for that session only.
                                send(configOptionUpdate(sessionId, "$ANTHROPIC/claude-other"))
                            }
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("sessionId", sessionId)
                                        putJsonArray("configOptions") { add(modelOption(model)) }
                                    },
                                ),
                            )
                        }
                        "session/prompt" -> {
                            val sessionId = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sessionId, "agent_message_chunk", "done"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "First", directory = "/workspace/app")
            backend.createSession(title = "Second", directory = "/workspace/app")
            val idleDeferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == first }
                    }
                }
            // A reply from a notification, like a slash command, names no model.
            backend.sendMessage(sessionId = first, request = PromptRequest(text = "Go on"))
            idleDeferred.await()

            val saved = backend.storedMessages(first).single { it.info.role == ROLE_ASSISTANT_NAME }
            assertEquals(OpenCodeModelReference(providerId = ZAI, modelId = GLM_5_4), saved.info.effectiveModel)

            // A model the chat picks stays the session's, though setting it answers with no options.
            val picked = OpenCodeModelReference(providerId = ANTHROPIC, modelId = "claude-picked")
            sendAndWait(backend, first, PromptRequest(text = "Use this", providerId = picked.providerId, modelId = picked.modelId))
            sendAndWait(backend, first, PromptRequest(text = "Go on again"))
            val replies = backend.storedMessages(first).filter { it.info.role == ROLE_ASSISTANT_NAME }
            assertEquals(listOf(picked, picked), replies.drop(1).map { it.info.effectiveModel })
        }

    private suspend fun sendAndWait(
        backend: LocalOpenCodeBackend,
        sessionId: String,
        request: PromptRequest,
    ) = coroutineScope {
        val idle =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) { backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == sessionId } }
            }
        backend.sendMessage(sessionId = sessionId, request = request)
        idle.await()
    }

    @Test
    fun `carryAssistantInfo counts a prompt saved without a reply and keeps the replay in time order`() {
        val model = OpenCodeModelReference(providerId = ZAI, modelId = GLM_5_4)
        val again = "continue"
        // The app was stopped in the last turn: its prompt was saved, its reply was not.
        val saved =
            listOf(
                message("u1", ROLE_USER_NAME, "fix", created = 10L),
                message("a1", ROLE_ASSISTANT_NAME, "fixed", model, created = 11L),
                message("u2", ROLE_USER_NAME, again, created = 20L),
                message("a2", ROLE_ASSISTANT_NAME, "went on", model, created = 21L),
                message("u3", ROLE_USER_NAME, "add a test", created = 30L),
                message("a3", ROLE_ASSISTANT_NAME, "added", model, created = 31L),
                message("u4", ROLE_USER_NAME, again, created = 40L),
            )
        // The replay also holds an older turn the saved list lacks, and every time in it is made up.
        val replayed =
            listOf("older", "old reply", "fix", "fixed", again, "went on", "add a test", "added", again, "went on again")
                .mapIndexed { index, text ->
                    message("r$index", if (index % 2 == 0) ROLE_USER_NAME else ROLE_ASSISTANT_NAME, text, created = 1_000L + index)
                }

        val carried = LocalOpenCodeAcpRuntime.carryAssistantInfo(replayed, saved)
        assertEquals(OpenCodeSessionTokens(input = 21L), carried[5].info.tokens)
        assertNull(carried[9].info.tokens)
        assertNull(carried[9].info.effectiveModel)
        assertNull(carried[1].info.effectiveModel)
        val times = carried.map { it.info.time.created }
        assertEquals(times.sorted(), times)
        assertEquals(10L, times[2])
        assertTrue(times[1] < times[2])
    }

    @Test
    fun `abortSession waits for cancelled turn and replacement prompt reply is preserved`() =
        runBlocking {
            val promptCount = AtomicInteger(0)
            val firstPromptStarted = CountDownLatch(1)
            val pendingFirstId = AtomicReference<JsonPrimitive?>(null)
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_race") }))
                        "session/prompt" -> {
                            if (promptCount.incrementAndGet() == 1) {
                                pendingFirstId.set(id)
                                firstPromptStarted.countDown()
                            } else {
                                send(sessionUpdateText("ses_race", "agent_message_chunk", "Replacement reply"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                        "session/cancel" -> {
                            pendingFirstId.getAndSet(null)?.let { promptId ->
                                Thread.sleep(50)
                                send(rpcResult(promptId, buildJsonObject { put("stopReason", "cancelled") }))
                            }
                        }
                    }
                }

            backend.createSession(title = "Race Test", directory = "/workspace/app")
            backend.sendMessage("ses_race", PromptRequest(text = "first"))
            assertTrue(firstPromptStarted.await(5, TimeUnit.SECONDS))

            assertTrue(backend.abortSession("ses_race"))

            val secondIdle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_race" }
                    }
                }
            backend.sendMessage("ses_race", PromptRequest(text = "second"))
            secondIdle.await()

            val stored = backend.storedMessages("ses_race")
            assertTrue(
                stored.any { msg ->
                    msg.info.role == "assistant" && msg.parts.any { it.text == "Replacement reply" }
                },
            )
        }

    @Test
    fun `stop reports interruption instead of idle and clears needsForeground for running turn`() =
        runBlocking {
            val promptStarted = CountDownLatch(1)
            val (backend, runtime) =
                createBackendWithRuntime { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_stop") }))
                        "session/prompt" -> promptStarted.countDown()
                    }
                }

            backend.createSession(title = "Stop Test", directory = "/workspace/app")
            val terminal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle || it is OpenCodeEvent.SessionError }
                    }
                }

            backend.sendMessage("ses_stop", PromptRequest(text = "hang forever"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.needsForeground.value)

            backend.stopProcess()
            val error = terminal.await() as OpenCodeEvent.SessionError
            assertEquals("ses_stop", error.sessionId)
            assertEquals("RuntimeRestarted", error.name)
            assertFalse(runtime.needsForeground.value)
        }

    @Test
    fun `stdout EOF during a prompt reports a runtime restart`() =
        runBlocking {
            val promptStarted = CountDownLatch(1)
            val closeStdout = AtomicReference<() -> Unit>()
            val (backend, _) =
                createBackendWithRuntime(onSpawn = { closeStdout.set(it) }) { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_eof") }))
                        "session/prompt" -> promptStarted.countDown()
                    }
                }

            backend.createSession(title = "EOF Test", directory = "/workspace/app")
            val terminal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle || it is OpenCodeEvent.SessionError }
                    }
                }

            backend.sendMessage("ses_eof", PromptRequest(text = "hang forever"))
            assertTrue(promptStarted.await(5, TimeUnit.SECONDS))

            closeStdout.get().invoke()
            val error = terminal.await() as OpenCodeEvent.SessionError
            assertEquals("ses_eof", error.sessionId)
            assertEquals("RuntimeRestarted", error.name)
        }

    @Test
    fun `skills scans OpenCode rootfs and workspace skill directories`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("skills-runtime")
            val rootfs = File(runtimeDir, "environment/rootfs")
            val workspace = File(runtimeDir, "workspace")
            File(rootfs, "root/.config/opencode/skills/code-review/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: code-review\ndescription: Review diffs\n---\n")
            }
            File(rootfs, "root/.agents/skills/agent-helper/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: agent-helper\ndescription: Helper\n---\n")
            }
            File(workspace, ".claude/skills/repo-lint/SKILL.md").apply {
                parentFile?.mkdirs()
                writeText("---\nname: repo-lint\ndescription: Lint workspace\n---\n")
            }

            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    if (method == "initialize") {
                        send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                    }
                }

            val names = backend.skills().map { it.name }
            assertEquals(listOf("agent-helper", "code-review", "repo-lint"), names)
        }

    @Test
    fun `sessionTodo tracks plan updates and todowrite tool calls`() =
        runBlocking {
            val (backend, _) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        "session/new" ->
                            send(rpcResult(id, buildJsonObject { put("sessionId", "ses_todo") }))
                        "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", sid)
                                        putJsonObject("update") {
                                            put("sessionUpdate", "plan")
                                            putJsonArray("entries") {
                                                add(
                                                    buildJsonObject {
                                                        put("content", "Step 1")
                                                        put("status", "completed")
                                                        put("priority", "high")
                                                    },
                                                )
                                                add(
                                                    buildJsonObject {
                                                        put("content", "Step 2")
                                                        put("status", "in_progress")
                                                        put("priority", "medium")
                                                    },
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            backend.createSession(title = "Todo", directory = "/workspace")
            val idle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5_000) {
                        backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_todo" }
                    }
                }
            backend.sendMessage("ses_todo", PromptRequest(text = "make a plan"))
            idle.await()

            assertEquals(
                listOf(
                    OpenCodeTodo(content = "Step 1", status = "completed", priority = "high"),
                    OpenCodeTodo(content = "Step 2", status = "in_progress", priority = "medium"),
                ),
                backend.sessionTodo("ses_todo"),
            )
        }

    @Test
    fun `deleteMessage and message-scoped forkSession use ephemeral HTTP bridge`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                var loadCount = 0

                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_1", "/workspace/app", "Chat"))
                                            }
                                        },
                                    ),
                                )
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_1") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/load" -> {
                                loadCount++
                                send(rpcResult(id, buildJsonObject {}))
                            }
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hello"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "Chat", directory = "/workspace/app")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_1" }
                        }
                    }
                backend.sendMessage("ses_1", PromptRequest(text = "hi"))
                idle.await()

                val messagesBefore = backend.listMessages("ses_1")
                assertTrue(messagesBefore.isNotEmpty())
                val msgIdToDelete = messagesBefore.first().info.id

                val remoteList =
                    """[{"info":{"id":"$msgIdToDelete","sessionID":"ses_1","role":"user",""" +
                        """"time":{"created":1}},"parts":[{"type":"text","text":"hi"}]}]"""
                // One list to resolve the boundary, one for the truncation itself.
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody("true"))

                assertTrue(backend.deleteMessage("ses_1", msgIdToDelete))
                assertEquals("GET", server.takeRequest().method)
                assertEquals("GET", server.takeRequest().method)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_1/message/$msgIdToDelete", deleteReq.path)

                // Deleting detached the session so listMessages triggers ACP session/load again.
                backend.listMessages("ses_1")
                assertEquals(1, loadCount)

                server.enqueue(MockResponse().setBody("[]"))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_forked","directory":"/workspace/app","title":"Forked","time":{"created":1,"updated":2}}""",
                    ),
                )
                val forked = backend.forkSession("ses_1", messageId = "msg_boundary")
                assertEquals("ses_forked", forked.id)
                val forkListReq = server.takeRequest()
                assertEquals("GET", forkListReq.method)
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertEquals("/session/ses_1/fork", forkReq.path)
                assertTrue(forkReq.body.readUtf8().contains("msg_boundary"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff with a message id asks the HTTP API for that message's diff`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (_, runtime) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_1") }))
                            "session/prompt" -> {
                                send(sessionUpdateText("ses_1", "agent_message_chunk", "hello"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }
                var workspaceDiffCalls = 0
                val backend =
                    LocalOpenCodeBackend(
                        acpRuntime = runtime,
                        runInWorkspace = { _, _ ->
                            workspaceDiffCalls++
                            null
                        },
                    )

                backend.createSession(title = "Chat", directory = "/workspace/app")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_1" }
                        }
                    }
                backend.sendMessage("ses_1", PromptRequest(text = "hi"))
                idle.await()
                val message = backend.listMessages("ses_1").first()

                server.enqueue(
                    MockResponse().setBody(
                        "[${remoteMessageJson(message.info.id, "ses_1", message.info.role)}]",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """[{"file":"src/a.kt","patch":"@@ -1 +1 @@","additions":1,""" +
                            """"deletions":2,"status":"modified"}]""",
                    ),
                )

                val changes = backend.sessionDiff("ses_1", "/workspace/app", message.info.id)

                assertEquals(
                    listOf(
                        OpenCodeFileChange(
                            file = "src/a.kt",
                            patch = "@@ -1 +1 @@",
                            additions = 1.0,
                            deletions = 2.0,
                            status = "modified",
                        ),
                    ),
                    changes,
                )
                assertEquals("message-scoped diffs must not run a workspace git diff", 0, workspaceDiffCalls)
                val listRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/message", listRequest.requestUrl?.encodedPath)
                val diffRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/diff", diffRequest.requestUrl?.encodedPath)
                assertEquals(message.info.id, diffRequest.requestUrl?.queryParameter("messageID"))
                assertEquals("/workspace/app", diffRequest.requestUrl?.queryParameter("directory"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff with an unknown message id returns nothing and asks for no diff`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        if (method == "initialize") {
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        }
                    }
                server.enqueue(MockResponse().setBody("[]"))

                val changes = backend.sessionDiff("ses_1", "/workspace/app", "missing-message")

                assertTrue(changes.isEmpty())
                val listRequest =
                    requireNotNull(server.takeRequest(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals("/session/ses_1/message", listRequest.requestUrl?.encodedPath)
                assertNull(
                    "an unresolved message id must not request a diff",
                    server.takeRequest(NO_DIFF_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                )
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `sessionDiff without a message id still runs the workspace diff`() =
        runBlocking {
            val (_, runtime) = createBackendWithRuntime { _, _, _, _ -> }
            val scripts = mutableListOf<String>()
            val backend =
                LocalOpenCodeBackend(
                    acpRuntime = runtime,
                    runInWorkspace = { directory, script ->
                        scripts += "$directory::$script"
                        null
                    },
                )

            val changes = backend.sessionDiff("ses_1", "/workspace/app", messageId = null)

            assertTrue(changes.isEmpty())
            assertEquals(listOf("/workspace/app::${WorkspaceGit.diffScript(3)}"), scripts)
        }

    @Test
    fun `provider OAuth and MCP OAuth use ephemeral HTTP auth session and stop idle ACP runtime`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                server.enqueue(
                    MockResponse().setBody(
                        """{"anthropic":[{"type":"oauth","label":"Claude Pro/Max"},{"type":"api","label":"API key"}]}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"url":"https://claude.ai/oauth","method":"code","instructions":"Paste code"}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("""{"authorizationUrl":"https://mcp.example/auth","oauthState":"state-1"}"""))
                server.enqueue(MockResponse().setBody("""{"status":"connected"}"""))
                server.enqueue(MockResponse().setBody("""{"success":true}"""))

                val bridge = mockBridge(server)
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        if (method == "initialize") {
                            send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        } else if (method == "session/list") {
                            send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        }
                    }

                // Spin up ACP process so we can verify completeProviderOAuth stops it when idle.
                backend.listSessions()
                assertTrue(runtime.isProcessRunning())

                val methods = backend.providerAuthMethods()
                assertEquals(2, methods["anthropic"]?.size)

                val auth = backend.authorizeProvider("anthropic", 0)
                assertEquals("https://claude.ai/oauth", auth.url)

                assertTrue(backend.completeProviderOAuth("anthropic", 0, code = "abc123"))
                assertFalse(runtime.isProcessRunning())

                val mcpStart = backend.mcpAuth("linear")
                assertEquals("https://mcp.example/auth", mcpStart.authorizationUrl)
                val mcpStatus = backend.mcpAuthCallback("linear", "code-xyz")
                assertEquals("connected", mcpStatus.status)
                val mcpRemoved = backend.removeMcpAuth("linear")
                assertTrue(mcpRemoved.success)
            } finally {
                server.shutdown()
            }
        }

    /** One health check against a spawned 1.x server, which the bridge asks at `global/health`. */
    private fun enqueueLegacyHealth(server: MockWebServer) {
        server.enqueue(MockResponse().setBody("""{"healthy":true,"version":"1.0.0"}"""))
    }

    private fun mockBridge(
        server: MockWebServer,
        openCodeTwo: Boolean = false,
    ): EphemeralOpenCodeHttpBridge {
        val profile = ConnectionProfile(name = "test", baseUrl = server.url("/").toString())
        val api: OpenCodeApi = if (openCodeTwo) OpenCodeV2ApiClient(profile) else OpenCodeApiClient(profile)
        return object : EphemeralOpenCodeHttpBridge {
            override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T = block(api)

            override suspend fun resetAuthSession() = Unit

            override fun close() = Unit
        }
    }

    @Test
    fun `sessionTodo tracks todowrite tool calls and deleteMessage clears cached todos`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_todowrite") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "session/update")
                                        putJsonObject("params") {
                                            put("sessionId", sid)
                                            putJsonObject("update") {
                                                put("sessionUpdate", "tool_call")
                                                put("toolCallId", "tc_todo")
                                                put("title", "todowrite")
                                                put("status", "completed")
                                                putJsonObject("rawInput") {
                                                    putJsonArray("todos") {
                                                        add(
                                                            buildJsonObject {
                                                                put("content", "Write tests")
                                                                put("status", "in_progress")
                                                                put("priority", "high")
                                                            },
                                                        )
                                                        add(
                                                            buildJsonObject {
                                                                put("content", "Run detekt")
                                                                put("status", "pending")
                                                                put("priority", "medium")
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "TodoWrite", directory = "/workspace")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_todowrite" }
                        }
                    }
                backend.sendMessage("ses_todowrite", PromptRequest(text = "track todos"))
                idle.await()

                assertEquals(
                    listOf(
                        OpenCodeTodo(content = "Write tests", status = "in_progress", priority = "high"),
                        OpenCodeTodo(content = "Run detekt", status = "pending", priority = "medium"),
                    ),
                    backend.sessionTodo("ses_todowrite"),
                )

                val assistantMsgId = backend.listMessages("ses_todowrite").last { it.info.role == "assistant" }.info.id
                val remoteList = "[${remoteMessageJson(assistantMsgId, "ses_todowrite", "assistant")}]"
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody(remoteList))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_todowrite", assistantMsgId))
                assertTrue(backend.sessionTodo("ses_todowrite").isEmpty())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge TTL timeout destroys idle auth server`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-ttl")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 80L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                // Spawn #1: awaitHealth + beginAuthSession block
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.beginAuthSession { it.health().healthy })
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                // Wait for TTL timeout to destroy the idle auth server.
                withTimeout(5_000) {
                    while (spawnedProcesses[0].isAlive) {
                        delay(10)
                    }
                }
                assertFalse(spawnedProcesses[0].isAlive)

                // Subsequent finishAuthSession spawns a fresh server since #1 expired.
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.finishAuthSession { it.health().healthy })
                assertEquals(2, spawnedProcesses.size)
                assertFalse(spawnedProcesses[1].isAlive)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge waits for the 2_x health check when OpenCode 2 is installed`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-two")
            val installed = createFakeInstalledRuntime(runtimeDir, OPENCODE_TWO)
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    httpClient = OkHttpClient.Builder().build(),
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess() },
                )
            try {
                server.enqueue(MockResponse().setHeader(CONTENT_TYPE, JSON_TYPE).setBody("""{"version":"$OPENCODE_TWO"}"""))
                server.enqueue(MockResponse().setHeader(CONTENT_TYPE, JSON_TYPE).setBody("""{"version":"$OPENCODE_TWO"}"""))

                assertEquals(OPENCODE_TWO, bridge.withClient { it.health().version })
                assertEquals("/api/info", server.takeRequest().path)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    /** Diagnostics shows this log: it has to say how long the server took to start. */
    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge notes in its log how long the server took to answer`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-start-log")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    httpClient = OkHttpClient.Builder().build(),
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess() },
                )
            try {
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)

                assertTrue(bridge.withClient { it.health().healthy })
                val log = File(runtimeDir, EPHEMERAL_LOG_PATH).readText()
                assertTrue(log, Regex("""\[AndCode] opencode serve answered after \d+ ms""").containsMatchIn(log))
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    /** A start that never answers says so in the log, instead of leaving the provider list short with no reason. */
    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge notes in its log a server that never answered`() =
        runBlocking {
            val server = MockWebServer()
            server.dispatcher =
                object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setResponseCode(503)
                }
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-start-timeout")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val process = FakeBridgeProcess()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    httpClient = OkHttpClient.Builder().build(),
                    portProvider = { server.port },
                    processStarter = { process },
                    startupTimeoutMillis = 300L,
                )
            try {
                val failure = runCatching { bridge.withClient { it.health() } }.exceptionOrNull()

                assertTrue(failure?.message.orEmpty(), failure?.message.orEmpty().contains("Timed out"))
                assertFalse(process.isAlive)
                val log = File(runtimeDir, EPHEMERAL_LOG_PATH).readText()
                assertTrue(log, log.contains("[AndCode] opencode serve did not start after"))
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    /** A start given up by its caller still ends the process, and is not logged as a failed start. */
    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge ends a cancelled start without logging it as failed`() =
        runBlocking {
            val server = MockWebServer()
            server.dispatcher =
                object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setResponseCode(503)
                }
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-start-cancel")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val process = FakeBridgeProcess()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    httpClient = OkHttpClient.Builder().build(),
                    portProvider = { server.port },
                    processStarter = { process },
                    startupTimeoutMillis = 60_000L,
                )
            try {
                val call = launch(Dispatchers.IO) { bridge.withClient { it.health() } }
                withTimeout(5_000) { while (server.requestCount == 0) delay(10) }
                call.cancelAndJoin()

                assertFalse(process.isAlive)
                val logFile = File(runtimeDir, EPHEMERAL_LOG_PATH)
                val log = if (logFile.exists()) logFile.readText() else ""
                assertFalse(log, log.contains("did not start"))
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `DefaultEphemeralOpenCodeHttpBridge close destroys active auth server, shuts down shared OkHttpClient, and rejects new calls`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("bridge-close")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 60_000L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.beginAuthSession { it.health().healthy })
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                // withClient spawns its own independent server and does not disturb activeAuthServer.
                enqueueLegacyHealth(server)
                enqueueLegacyHealth(server)
                assertTrue(bridge.withClient { it.health().healthy })
                assertEquals(2, spawnedProcesses.size)
                assertFalse(spawnedProcesses[1].isAlive)
                assertTrue(spawnedProcesses[0].isAlive)

                bridge.close()
                assertFalse(spawnedProcesses[0].isAlive)
                assertTrue(sharedClient.dispatcher.executorService.isShutdown)

                val withClientAfterClose = runCatching { bridge.withClient { it.health() } }
                assertTrue(withClientAfterClose.exceptionOrNull() is IllegalStateException)
                val beginAuthAfterClose = runCatching { bridge.beginAuthSession { it.health() } }
                assertTrue(beginAuthAfterClose.exceptionOrNull() is IllegalStateException)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `ephemeralHttp recovers after runtime stop and updateConfig idle stop`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            val runtimeDir = temporaryFolder.newFolder("ephemeral-recover")
            val installed = createFakeInstalledRuntime(runtimeDir)
            val spawnedProcesses = CopyOnWriteArrayList<FakeBridgeProcess>()
            val sharedClient = OkHttpClient.Builder().build()
            val bridge =
                DefaultEphemeralOpenCodeHttpBridge(
                    runtimeDirectory = runtimeDir,
                    installedRuntimeProvider = { installed },
                    authTimeoutMillis = 60_000L,
                    httpClient = sharedClient,
                    portProvider = { server.port },
                    processStarter = { FakeBridgeProcess().also(spawnedProcesses::add) },
                )
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(
                        runtimeDir = runtimeDir,
                        ephemeralHttp = bridge,
                    ) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_rec") }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                        }
                    }

                // Spin up ACP and an in-flight OAuth server, then stop() the runtime.
                backend.createSession(title = "Recover", directory = "/workspace")
                enqueueLegacyHealth(server)
                server.enqueue(MockResponse().setBody("""{"url":"https://claude.ai/oauth","method":"code","instructions":"code"}"""))
                backend.authorizeProvider("anthropic", 0)
                assertEquals(1, spawnedProcesses.size)
                assertTrue(spawnedProcesses[0].isAlive)

                runtime.stop()
                assertFalse(spawnedProcesses[0].isAlive)

                // After runtime.stop(), providerAuthMethods, deleteMessage, and forkSession still succeed.
                enqueueLegacyHealth(server)
                server.enqueue(MockResponse().setBody("""{"anthropic":[{"type":"oauth","label":"OAuth"}]}"""))
                val methods = backend.providerAuthMethods()
                assertEquals(1, methods["anthropic"]?.size)

                // Trigger stopIfIdle() via updateConfig, then verify deleteMessage and forkSession still work.
                backend.updateConfig(buildJsonObject { put("theme", "dark") })

                enqueueLegacyHealth(server)
                val recList =
                    """[{"info":{"id":"msg_real_1","sessionID":"ses_rec","role":"user",""" +
                        """"time":{"created":1}},"parts":[{"type":"text","text":"hi"}]}]"""
                server.enqueue(MockResponse().setBody(recList))
                server.enqueue(MockResponse().setBody(recList))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_rec", "msg_real_1"))

                enqueueLegacyHealth(server)
                server.enqueue(
                    MockResponse().setBody(
                        """[{"info":{"id":"msg_real_2","sessionID":"ses_rec","role":"assistant",""" +
                            """"time":{"created":2}},"parts":[{"type":"text","text":"ok"}]}]""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_rec_fork","directory":"/workspace","title":"Forked","time":{"created":3,"updated":4}}""",
                    ),
                )
                val forked = backend.forkSession("ses_rec", messageId = "msg_real_2")
                assertEquals("ses_rec_fork", forked.id)
            } finally {
                bridge.close()
                server.shutdown()
            }
        }

    @Test
    fun `deleteMessage and forkSession map synthetic local UUIDs to real OpenCode server message IDs`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" -> send(rpcResult(id, buildJsonObject { putJsonArray("sessions") {} }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_uuid") }))
                            "session/resume" -> send(rpcResult(id, buildJsonObject {}))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi there"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                        }
                    }

                backend.createSession(title = "UUID Map", directory = "/workspace")
                val idle =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000) {
                            backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == "ses_uuid" }
                        }
                    }
                backend.sendMessage("ses_uuid", PromptRequest(text = "hello world"))
                idle.await()

                val localMessages = backend.listMessages("ses_uuid")
                val localUserId = localMessages.first { it.info.role == "user" }.info.id
                val localAssistantId = localMessages.first { it.info.role == "assistant" }.info.id

                val remotePayload =
                    """
                    [
                      {"info":{"id":"msg_srv_user_1","sessionID":"ses_uuid","role":"user","time":{"created":1}},"parts":[{"type":"text","text":"hello world"}]},
                      {"info":{"id":"msg_srv_asst_1","sessionID":"ses_uuid","role":"assistant","time":{"created":2}},"parts":[{"type":"text","text":"hi there"}]}
                    ]
                    """.trimIndent()

                // Fork first: the chat never forks at a reply whose prompt it already deleted.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_uuid_fork","directory":"/workspace","title":"Fork","time":{"created":3,"updated":4}}""",
                    ),
                )
                val forked = backend.forkSession("ses_uuid", messageId = localAssistantId)
                assertEquals("ses_uuid_fork", forked.id)
                server.takeRequest() // GET messages
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertTrue(forkReq.body.readUtf8().contains("msg_srv_asst_1"))

                // Deleting the user message truncates its whole turn, newest first.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_uuid", localUserId))
                server.takeRequest() // GET messages (boundary)
                server.takeRequest() // GET messages (truncation)
                assertEquals("/session/ses_uuid/message/msg_srv_asst_1", server.takeRequest().path)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_uuid/message/msg_srv_user_1", deleteReq.path)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteMessage and forkSession map replay-session-n IDs to real OpenCode server message IDs`() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val bridge = mockBridge(server)
                val (backend, _) =
                    createBackendWithRuntime(ephemeralHttp = bridge) { method, id, _, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/list" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            putJsonArray("sessions") {
                                                add(sessionObj("ses_replay", "/workspace", "Replay"))
                                            }
                                        },
                                    ),
                                )
                            "session/load" -> {
                                send(sessionUpdateText("ses_replay", "user_message_chunk", "same prompt"))
                                send(sessionUpdateText("ses_replay", "agent_message_chunk", "reply one"))
                                send(sessionUpdateText("ses_replay", "user_message_chunk", "same prompt"))
                                send(sessionUpdateText("ses_replay", "agent_message_chunk", "reply two"))
                                send(rpcResult(id, buildJsonObject {}))
                            }
                        }
                    }

                val replayed = backend.listMessages("ses_replay")
                assertEquals(
                    listOf("replay-ses_replay-0", "replay-ses_replay-1", "replay-ses_replay-2", "replay-ses_replay-3"),
                    replayed.map { it.info.id },
                )

                val remotePayload =
                    """
                    [
                      {"info":{"id":"msg_real_0","sessionID":"ses_replay","role":"user","time":{"created":1}},"parts":[{"type":"text","text":"same prompt"}]},
                      {"info":{"id":"msg_real_1","sessionID":"ses_replay","role":"assistant","time":{"created":2}},"parts":[{"type":"text","text":"reply one"}]},
                      {"info":{"id":"msg_real_2","sessionID":"ses_replay","role":"user","time":{"created":3}},"parts":[{"type":"text","text":"same prompt"}]},
                      {"info":{"id":"msg_real_3","sessionID":"ses_replay","role":"assistant","time":{"created":4}},"parts":[{"type":"text","text":"reply two"}]}
                    ]
                    """.trimIndent()

                // Fork first: the chat never forks at a reply whose prompt it already deleted.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(
                    MockResponse().setBody(
                        """{"id":"ses_replay_fork","directory":"/workspace","title":"Fork","time":{"created":5,"updated":6}}""",
                    ),
                )
                val forked = backend.forkSession("ses_replay", messageId = "replay-ses_replay-3")
                assertEquals("ses_replay_fork", forked.id)
                server.takeRequest() // GET messages
                val forkReq = server.takeRequest()
                assertEquals("POST", forkReq.method)
                assertTrue(forkReq.body.readUtf8().contains("msg_real_3"))

                // Two turns share the same prompt text; the turn order picks the second one.
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody(remotePayload))
                server.enqueue(MockResponse().setBody("true"))
                server.enqueue(MockResponse().setBody("true"))
                assertTrue(backend.deleteMessage("ses_replay", "replay-ses_replay-2"))
                server.takeRequest() // GET messages (boundary)
                server.takeRequest() // GET messages (truncation)
                assertEquals("/session/ses_replay/message/msg_real_3", server.takeRequest().path)
                val deleteReq = server.takeRequest()
                assertEquals("DELETE", deleteReq.method)
                assertEquals("/session/ses_replay/message/msg_real_2", deleteReq.path)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `updateConfig deep-merges nested provider objects without wiping existing providers`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder("deep-merge-config")
            val (backend, _) =
                createBackendWithRuntime(runtimeDir = runtimeDir) { method, id, _, send ->
                    if (method == "initialize") {
                        send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                    }
                }

            val configFile = File(runtimeDir, "environment/rootfs/root/.config/opencode/opencode.json")
            configFile.parentFile?.mkdirs()
            configFile.writeText(
                """
                {
                  "theme": "dark",
                  "provider": {
                    "anthropic": {
                      "options": {
                        "apiKey": "sk-ant-123"
                      }
                    },
                    "openai": {
                      "options": {
                        "apiKey": "sk-oai-456"
                      }
                    }
                  }
                }
                """.trimIndent(),
            )

            val updated =
                backend.updateConfig(
                    buildJsonObject {
                        putJsonObject("provider") {
                            putJsonObject("anthropic") {
                                putJsonObject("options") {
                                    put("baseURL", "https://proxy.example.com")
                                }
                            }
                        }
                    },
                ).jsonObject

            assertEquals("dark", updated["theme"]?.jsonPrimitive?.content)
            // The returned config is shown on screen, so its keys are hidden; the file keeps them.
            val shownAnthropic = updated["provider"]!!.jsonObject["anthropic"]!!.jsonObject["options"]!!.jsonObject
            assertEquals(LocalOpenCodeAcpRuntime.REDACTED_API_KEY, shownAnthropic["apiKey"]?.jsonPrimitive?.content)
            val providers = Json.parseToJsonElement(configFile.readText()).jsonObject["provider"]!!.jsonObject
            assertTrue(providers.containsKey("openai"))
            assertEquals(
                "sk-oai-456",
                providers["openai"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
            )
            val anthropicOptions = providers["anthropic"]!!.jsonObject["options"]!!.jsonObject
            assertEquals("sk-ant-123", anthropicOptions["apiKey"]?.jsonPrimitive?.content)
            assertEquals("https://proxy.example.com", anthropicOptions["baseURL"]?.jsonPrimitive?.content)
        }

    private fun createFakeInstalledRuntime(
        runtimeDir: File,
        openCodeVersion: String = OPENCODE_ONE,
    ): LocalRuntimeInstaller.InstalledRuntime {
        val rootfs = File(runtimeDir, "environment/rootfs").apply { mkdirs() }
        return LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = openCodeVersion, installedAt = 123L),
            commandSuite =
                EmbeddedCommandSuite.Paths(
                    home = rootfs,
                    tmp = rootfs,
                    nativeLibraryDirectory = rootfs,
                    proot = rootfs,
                    loader = rootfs,
                    loader32 = rootfs,
                ),
            rootfs = rootfs,
            openCode =
                File(rootfs, "usr/local/bin/opencode").apply {
                    parentFile?.mkdirs()
                    writeText("bin")
                },
        )
    }

    private class FakeBridgeProcess : Process() {
        private val alive = AtomicBoolean(true)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int = 0

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = !alive.get()

        override fun exitValue(): Int = 0

        override fun destroy() {
            alive.set(false)
        }

        override fun destroyForcibly(): Process {
            alive.set(false)
            return this
        }

        override fun isAlive(): Boolean = alive.get()
    }

    @Test
    fun `listMessages includes in-flight assistant text and running tool during an active turn`() =
        runBlocking {
            val promptStarted = CompletableDeferred<Unit>()
            val emitUpdates = CompletableDeferred<Unit>()
            val finishPrompt = CompletableDeferred<Unit>()
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_live") }))
                        "session/prompt" -> {
                            promptStarted.complete(Unit)
                            runBlocking { emitUpdates.await() }
                            send(sessionUpdateText("ses_live", "agent_message_chunk", "Running checks..."))
                            send(
                                buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("method", "session/update")
                                    putJsonObject("params") {
                                        put("sessionId", "ses_live")
                                        putJsonObject("update") {
                                            put("sessionUpdate", "tool_call")
                                            put("toolCallId", "call_1")
                                            put("title", "Run gradle test")
                                            put("status", "in_progress")
                                        }
                                    }
                                },
                            )
                            runBlocking { finishPrompt.await() }
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                    }
                }

            val session = backend.createSession("/workspace/app", "Live turn")
            val toolPartSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.MessagePartUpdated &&
                            event.part.sessionId == session.id &&
                            event.part.type == "tool"
                    }
                }
            val idleSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.SessionIdle && event.sessionId == session.id
                    }
                }

            backend.sendMessage(session.id, PromptRequest(text = "Run tests"))
            withTimeout(5_000) { promptStarted.await() }

            val beforeUpdates = backend.listMessages(session.id)
            assertEquals(listOf("user"), beforeUpdates.map { it.info.role })

            emitUpdates.complete(Unit)
            withTimeout(5_000) { toolPartSeen.await() }

            val midTurn = backend.listMessages(session.id)
            assertEquals(listOf("user", "assistant"), midTurn.map { it.info.role })
            val liveAssistant = midTurn.last()
            assertNull(liveAssistant.info.time.completed)
            assertTrue("the runtime marks the reply it is still writing", liveAssistant.info.inFlight)
            assertTrue(liveAssistant.parts.any { it.type == "text" && it.text == "Running checks..." })
            val signals = inspectRun(midTurn)
            assertEquals("Run gradle test", signals.runningTool)
            assertFalse(signals.turnCompleted)

            finishPrompt.complete(Unit)
            withTimeout(5_000) { idleSeen.await() }

            val afterTurn = backend.listMessages(session.id)
            assertEquals(listOf("user", "assistant"), afterTurn.map { it.info.role })
            assertTrue(afterTurn.last().info.time.completed != null)
            assertFalse(afterTurn.last().info.inFlight)
        }

    @Test
    fun `assistant message preserves provider, model, and agent for transport auto-resume`() =
        runBlocking {
            val backend =
                createBackend { method, id, _, send ->
                    when (method) {
                        "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_meta") }))
                        "session/set_config_option", "session/set_mode" ->
                            send(rpcResult(id, buildJsonObject { putJsonArray("configOptions") {} }))
                        "session/prompt" ->
                            send(
                                rpcError(
                                    id,
                                    code = -32603,
                                    message = "ECONNRESET: The socket connection was closed unexpectedly",
                                ),
                            )
                    }
                }

            val session = backend.createSession("/workspace/app", "Meta test")
            val idleSeen =
                async(start = CoroutineStart.UNDISPATCHED) {
                    backend.events().first { event ->
                        event is OpenCodeEvent.SessionIdle && event.sessionId == session.id
                    }
                }

            backend.sendMessage(
                session.id,
                PromptRequest(
                    text = "Check logs",
                    providerId = "anthropic",
                    modelId = "claude-sonnet-4-6",
                    agent = "build",
                ),
            )
            withTimeout(5_000) { idleSeen.await() }

            val messages = backend.listMessages(session.id)
            val assistant = messages.last()
            assertEquals("assistant", assistant.info.role)
            assertEquals("build", assistant.info.agent)
            assertEquals("anthropic", assistant.info.effectiveModel?.providerId)
            assertEquals("claude-sonnet-4-6", assistant.info.effectiveModel?.modelId)

            val plan = requireNotNull(transportResumePlan(messages))
            assertEquals("anthropic", plan.providerId)
            assertEquals("claude-sonnet-4-6", plan.modelId)
            assertEquals("build", plan.agent)
        }

    /** Forwards every byte to [target] and reports each completed line, so tests can see what the client wrote. */
    private class LineRecordingOutputStream(
        private val target: OutputStream,
        private val onLine: (String) -> Unit,
    ) : OutputStream() {
        private val line = StringBuilder()

        override fun write(b: Int) {
            target.write(b)
            if (b == '\n'.code) {
                onLine(line.toString())
                line.setLength(0)
            } else {
                line.append(b.toChar())
            }
        }

        override fun flush() = target.flush()

        override fun close() {
            runCatching { target.close() }
        }
    }

    private suspend fun sendAndAwaitIdle(
        backend: LocalOpenCodeBackend,
        sessionId: String,
        request: PromptRequest,
    ) = coroutineScope {
        val idle =
            async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(5_000) {
                    backend.events().first { it is OpenCodeEvent.SessionIdle && it.sessionId == sessionId }
                }
            }
        backend.sendMessage(sessionId, request)
        idle.await()
        Unit
    }

    @Test
    fun `deleteSession falls back to ephemeral HTTP when initialize omits sessionCapabilities delete`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(200).setBody("false"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
            server.start()
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = mockBridge(server)) { method, id, params, send ->
                        when (method) {
                            "initialize" ->
                                send(
                                    rpcResult(
                                        id,
                                        buildJsonObject {
                                            put("protocolVersion", 1)
                                            put(
                                                "agentCapabilities",
                                                buildJsonObject {
                                                    put(
                                                        "sessionCapabilities",
                                                        buildJsonObject {
                                                            put("close", buildJsonObject {})
                                                            put("fork", buildJsonObject {})
                                                            put("list", buildJsonObject {})
                                                            put("resume", buildJsonObject {})
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    ),
                                )
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_v1") }))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                            "session/delete" -> {
                                acpDeleteCalls.incrementAndGet()
                                send(rpcError(id, -32601, "Method not found"))
                            }
                        }
                    }

                val session = backend.createSession(title = "V1 chat", directory = "/workspace/app")
                sendAndAwaitIdle(backend, session.id, PromptRequest(text = "hello"))
                assertTrue(runtime.storedMessages(session.id).isNotEmpty())

                // HTTP returning false must preserve local state and return false.
                assertFalse(backend.deleteSession(session.id))
                assertTrue(runtime.storedMessages(session.id).isNotEmpty())

                assertTrue(backend.deleteSession(session.id))
                assertEquals(0, acpDeleteCalls.get())
                val firstRequest = server.takeRequest()
                assertEquals("DELETE", firstRequest.method)
                assertTrue(firstRequest.path.orEmpty().startsWith("/session/ses_v1"))
                val secondRequest = server.takeRequest()
                assertEquals("DELETE", secondRequest.method)
                assertTrue(secondRequest.path.orEmpty().startsWith("/session/ses_v1"))
                assertTrue(runtime.storedMessages(session.id).isEmpty())
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteSession uses ACP directly when initialize advertises sessionCapabilities delete`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val httpCalls = AtomicInteger(0)
            val unusedBridge =
                object : EphemeralOpenCodeHttpBridge {
                    override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T {
                        httpCalls.incrementAndGet()
                        error("HTTP bridge should not be called")
                    }

                    override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T = error("unused")

                    override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T = error("unused")

                    override suspend fun resetAuthSession() = Unit

                    override fun close() = Unit
                }

            val (backend, runtime) =
                createBackendWithRuntime(ephemeralHttp = unusedBridge) { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("protocolVersion", 1)
                                        put(
                                            "agentCapabilities",
                                            buildJsonObject {
                                                put(
                                                    "sessionCapabilities",
                                                    buildJsonObject {
                                                        put("delete", buildJsonObject {})
                                                    },
                                                )
                                            },
                                        )
                                    },
                                ),
                            )
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_v2") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                        "session/delete" -> {
                            acpDeleteCalls.incrementAndGet()
                            send(rpcResult(id, buildJsonObject {}))
                        }
                    }
                }

            val session = backend.createSession(title = "V2 chat", directory = "/workspace/app")
            sendAndAwaitIdle(backend, session.id, PromptRequest(text = "hello"))
            assertTrue(runtime.storedMessages(session.id).isNotEmpty())

            assertTrue(backend.deleteSession(session.id))
            assertEquals(1, acpDeleteCalls.get())
            assertEquals(0, httpCalls.get())
            assertTrue(runtime.storedMessages(session.id).isEmpty())
        }

    @Test
    fun `deleteSession falls back on JSON-RPC method not found and caches unsupported capability`() =
        runBlocking {
            val acpDeleteCalls = AtomicInteger(0)
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not found"}"""))
            server.start()
            try {
                val (backend, runtime) =
                    createBackendWithRuntime(ephemeralHttp = mockBridge(server)) { method, id, params, send ->
                        when (method) {
                            "initialize" -> send(rpcResult(id, buildJsonObject { put("protocolVersion", 1) }))
                            "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_ghost") }))
                            "session/prompt" -> {
                                val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                                send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                                send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                            }
                            "session/delete" -> {
                                acpDeleteCalls.incrementAndGet()
                                send(rpcError(id, -32601, "Method not found"))
                            }
                        }
                    }

                val ghost = backend.createSession(title = "Ghost", directory = "/workspace/app")
                sendAndAwaitIdle(backend, ghost.id, PromptRequest(text = "hello"))
                assertTrue(runtime.storedMessages(ghost.id).isNotEmpty())

                assertTrue(backend.deleteSession("ses_first"))
                assertEquals(1, acpDeleteCalls.get())
                // Subsequent deletes skip ACP because -32601 marked session/delete unsupported.
                // HTTP 404 returns true and clears local state for a local ghost session...
                assertTrue(backend.deleteSession(ghost.id))
                assertTrue(runtime.storedMessages(ghost.id).isEmpty())
                // ...and returns false for an unknown session owned by another runtime.
                assertFalse(backend.deleteSession("ses_other_runtime"))
                assertEquals(1, acpDeleteCalls.get())
                assertEquals(3, server.requestCount)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `deleteSession handles ACP session not found by local state and propagates server errors`() =
        runBlocking {
            val (backend, runtime) =
                createBackendWithRuntime { method, id, params, send ->
                    when (method) {
                        "initialize" ->
                            send(
                                rpcResult(
                                    id,
                                    buildJsonObject {
                                        put("protocolVersion", 1)
                                        put(
                                            "agentCapabilities",
                                            buildJsonObject {
                                                put(
                                                    "sessionCapabilities",
                                                    buildJsonObject {
                                                        put("delete", buildJsonObject {})
                                                    },
                                                )
                                            },
                                        )
                                    },
                                ),
                            )
                        "session/new" -> send(rpcResult(id, buildJsonObject { put("sessionId", "ses_ghost") }))
                        "session/prompt" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            send(sessionUpdateText(sid, "agent_message_chunk", "hi"))
                            send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") }))
                        }
                        "session/delete" -> {
                            val sid = params?.get("sessionId")?.jsonPrimitive?.content.orEmpty()
                            when (sid) {
                                "ses_ghost", "ses_other_runtime" -> send(rpcError(id, -32000, "Session not found"))
                                else -> send(rpcError(id, -32000, "database locked"))
                            }
                        }
                    }
                }

            val ghost = backend.createSession(title = "Ghost", directory = "/workspace/app")
            sendAndAwaitIdle(backend, ghost.id, PromptRequest(text = "hello"))
            assertTrue(runtime.storedMessages(ghost.id).isNotEmpty())

            assertTrue(backend.deleteSession(ghost.id))
            assertTrue(runtime.storedMessages(ghost.id).isEmpty())
            assertFalse(backend.deleteSession("ses_other_runtime"))

            val failure = runCatching { backend.deleteSession("ses_locked") }.exceptionOrNull()
            assertTrue(failure is AcpRpcException)
        }

    @Test
    fun `a side question runs on a fork in plan mode, keeps the fork and its asking out of the chat, and deletes the fork`() =
        runBlocking {
            val runtimeDir = temporaryFolder.newFolder()
            // A fork a killed app left behind: the next start deletes it, and crosses it out though the agent
            // says it never knew it.
            File(runtimeDir, SIDE_FORKS_FILE).writeText("""["ses_leftover"]""")
            // The agent says it can fork, and not that it can delete over ACP: both forks are deleted
            // through the short-lived server instead, which knows the one and not the other.
            val server = MockWebServer()
            server.start()
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(200).setBody("true"))
            val calls = CopyOnWriteArrayList<String>()
            val answersToAsking = CopyOnWriteArrayList<JsonObject>()
            val endTheTurn = AtomicReference<(() -> Unit)?>(null)
            val (backend, runtime) =
                createBackendWithRuntime(
                    runtimeDir = runtimeDir,
                    ephemeralHttp = mockBridge(server),
                    onClientResponse = { answersToAsking += it },
                    handler = sideQuestionAgent(calls, endTheTurn),
                )
            try {
                // Offered only once the agent has said it can fork.
                assertFalse(runtime.supportsSideQuestions())
                val seen = CopyOnWriteArrayList<OpenCodeEvent>()
                val watching = launch(Dispatchers.IO) { backend.events().collect { seen += it } }
                backend.listSessions()
                assertTrue(runtime.supportsSideQuestions())
                // The fork left behind is deleted first, and crossed out though the agent says it never knew it.
                awaitSideForksFile(runtimeDir)

                val asking = async { backend.askAside("ses_orig", "Why?") }
                withTimeout(5_000) { while (endTheTurn.get() == null) delay(20) }
                // The fork exists and the agent lists it: the chat list does not have it.
                assertEquals(listOf("ses_orig"), backend.listSessions().map { it.id })
                endTheTurn.get()?.invoke()

                assertEquals("It depends.", asking.await())
                assertEquals(listOf("fork:ses_orig", "mode:$FORK:plan", "prompt:$FORK"), calls)
                // Both forks, the one left behind and the one just made, are deleted and crossed out.
                val deleted =
                    List(2) {
                        withTimeout(5_000) { async(Dispatchers.IO) { server.takeRequest() }.await() }?.requestUrl?.encodedPath
                    }
                assertEquals(setOf("/session/ses_leftover", "/session/$FORK"), deleted.toSet())
                awaitSideForksFile(runtimeDir)
                // Nothing of the fork, nor of its subagent, reached the chat's events; their asking was answered no.
                assertTrue(seen.toString(), seen.none { it.sessionIdOrNull() == FORK || it.sessionIdOrNull() == CHILD })
                val answering = setOf(ASKING_TO_RUN, ASKING_FOR_CHILD, ASKING_THE_USER)
                withTimeout(5_000) {
                    while (answering.any { wanted -> answersToAsking.none { it.text("id") == wanted } }) delay(20)
                }
                val toPermission = answersToAsking.first { it.text("id") == ASKING_TO_RUN }
                val toSubagent = answersToAsking.first { it.text("id") == ASKING_FOR_CHILD }
                val toQuestion = answersToAsking.first { it.text("id") == ASKING_THE_USER }
                assertTrue(toPermission.toString(), toPermission.toString().contains("deny"))
                assertTrue(toSubagent.toString(), toSubagent.toString().contains("deny"))
                assertTrue(toQuestion.toString(), toQuestion.toString().contains("decline"))
                watching.cancelAndJoin()
            } finally {
                server.shutdown()
            }
        }

    /** Waits until no fork is written down as left over in [runtimeDir]: each was deleted, or crossed out. */
    private suspend fun awaitSideForksFile(runtimeDir: File) {
        withTimeout(5_000) { while (File(runtimeDir, SIDE_FORKS_FILE).readText() != "[]") delay(20) }
    }

    /**
     * The agent the side question test talks to: it says it can fork and not that it can delete over ACP,
     * lists the fork once it has made it, has the fork start a subagent and ask for things, and ends the
     * fork's turn when [endTheTurn] is set to.
     */
    private fun sideQuestionAgent(
        calls: MutableList<String>,
        endTheTurn: AtomicReference<(() -> Unit)?>,
    ): (String, JsonPrimitive?, JsonObject?, (JsonObject) -> Unit) -> Unit {
        var forked = false
        return { method, id, params, send ->
            when (method) {
                "initialize" ->
                    send(
                        rpcResult(
                            id,
                            buildJsonObject {
                                put("protocolVersion", 1)
                                putJsonObject("agentCapabilities") {
                                    putJsonObject("sessionCapabilities") { putJsonObject("fork") {} }
                                }
                            },
                        ),
                    )
                "session/fork" -> {
                    forked = true
                    calls += "fork:${params.text("sessionId")}"
                    send(rpcResult(id, buildJsonObject { put("sessionId", FORK) }))
                }
                "session/set_mode" -> {
                    calls += "mode:${params.text("sessionId")}:${params.text("modeId")}"
                    send(rpcResult(id, buildJsonObject {}))
                }
                "session/prompt" -> {
                    calls += "prompt:${params.text("sessionId")}"
                    // The fork starts a subagent: its session, what it says, and its asking to run a tool.
                    send(childUpdate("status", status = "running"))
                    send(childUpdate("update", text = "Looking into it."))
                    send(permissionRequest(CHILD, ASKING_FOR_CHILD))
                    send(childUpdate("status", status = "completed"))
                    send(sessionUpdateText(FORK, "agent_message_chunk", "It depends."))
                    // The fork asks to run a tool, and asks the user something: neither reaches anyone.
                    send(permissionRequest(FORK))
                    send(elicitationRequest(ASKING_THE_USER, FORK, "target", "Which file?"))
                    endTheTurn.set { send(rpcResult(id, buildJsonObject { put("stopReason", "end_turn") })) }
                }
                "session/list" ->
                    send(
                        rpcResult(
                            id,
                            buildJsonObject {
                                putJsonArray("sessions") {
                                    add(buildJsonObject { put("sessionId", "ses_orig") })
                                    if (forked) add(buildJsonObject { put("sessionId", FORK) })
                                }
                            },
                        ),
                    )
            }
        }
    }

    private fun createBackend(
        onClientResponse: (JsonObject) -> Unit = {},
        onStdinLine: (String) -> Unit = {},
        beforeLaunch: suspend () -> Unit = {},
        handler: (method: String, id: JsonPrimitive?, params: JsonObject?, send: (JsonObject) -> Unit) -> Unit,
    ): LocalOpenCodeBackend =
        createBackendWithRuntime(
            onClientResponse = onClientResponse,
            onStdinLine = onStdinLine,
            beforeLaunch = beforeLaunch,
            handler = handler,
        ).first

    private fun createBackendWithRuntime(
        runtimeDir: File = temporaryFolder.newFolder(),
        onClientResponse: (JsonObject) -> Unit = {},
        onSpawn: ((closeStdout: () -> Unit) -> Unit)? = null,
        ephemeralHttp: EphemeralOpenCodeHttpBridge? = null,
        onStdinLine: (String) -> Unit = {},
        beforeLaunch: suspend () -> Unit = {},
        handler: (method: String, id: JsonPrimitive?, params: JsonObject?, send: (JsonObject) -> Unit) -> Unit,
    ): Pair<LocalOpenCodeBackend, LocalOpenCodeAcpRuntime> {
        val rootfs = File(runtimeDir, "environment/rootfs").apply { mkdirs() }
        val installed =
            LocalRuntimeInstaller.InstalledRuntime(
                metadata = LocalRuntimeMetadata(version = OPENCODE_ONE, installedAt = 123L),
                commandSuite =
                    EmbeddedCommandSuite.Paths(
                        home = rootfs,
                        tmp = rootfs,
                        nativeLibraryDirectory = rootfs,
                        proot = rootfs,
                        loader = rootfs,
                        loader32 = rootfs,
                    ),
                rootfs = rootfs,
                openCode =
                    File(rootfs, "usr/local/bin/opencode").apply {
                        parentFile?.mkdirs()
                        writeText("bin")
                    },
            )

        val acpRuntime =
            LocalOpenCodeAcpRuntime(
                runtimeDirectory = runtimeDir,
                installedRuntimeProvider = { installed },
                beforeLaunch = beforeLaunch,
                ephemeralHttp =
                    ephemeralHttp
                        ?: DefaultEphemeralOpenCodeHttpBridge(
                            runtimeDirectory = runtimeDir,
                            installedRuntimeProvider = { installed },
                        ),
                processStarter = {
                    val clientToServerIn = PipedInputStream(64 * 1024)
                    val clientToServerOut = PipedOutputStream(clientToServerIn)
                    val serverToClientIn = PipedInputStream(64 * 1024)
                    val serverToClientOut = PipedOutputStream(serverToClientIn)
                    val alive = AtomicBoolean(true)
                    val writeLock = Any()
                    val stdin = LineRecordingOutputStream(clientToServerOut, onStdinLine)
                    onSpawn?.invoke {
                        // Close stdout without flipping `alive` early so `runtime.isProcessRunning()`
                        // remains true until `handleProcessEnded` actually processes EOF and tears
                        // down the active process handle.
                        runCatching { serverToClientOut.close() }
                    }

                    fun send(obj: JsonObject) {
                        val line = (Json.encodeToString(JsonObject.serializer(), obj) + "\n").toByteArray()
                        synchronized(writeLock) {
                            serverToClientOut.write(line)
                            serverToClientOut.flush()
                        }
                    }

                    val thread =
                        Thread {
                            try {
                                BufferedReader(InputStreamReader(clientToServerIn)).use { reader ->
                                    while (alive.get()) {
                                        val line = reader.readLine() ?: break
                                        val frame = Json.parseToJsonElement(line).jsonObject
                                        val method = (frame["method"] as? JsonPrimitive)?.content
                                        val id = frame["id"] as? JsonPrimitive
                                        if (method != null) {
                                            handler(method, id, frame["params"] as? JsonObject, ::send)
                                        } else {
                                            onClientResponse(frame)
                                        }
                                    }
                                }
                            } catch (_: Throwable) {
                                // Closed during teardown.
                            } finally {
                                alive.set(false)
                                runCatching { serverToClientOut.close() }
                            }
                        }.apply {
                            isDaemon = true
                            start()
                        }
                    serverThreads += thread

                    object : LocalOpenCodeAcpRuntime.AcpProcessHandle {
                        override val stdin: OutputStream = stdin
                        override val stdout: InputStream = serverToClientIn
                        override val pid: Long? = null
                        override val isAlive: Boolean get() = alive.get()

                        override fun destroy() {
                            alive.set(false)
                            runCatching { clientToServerOut.close() }
                            runCatching { serverToClientOut.close() }
                            thread.interrupt()
                        }
                    }
                },
            ).also(runtimes::add)

        return LocalOpenCodeBackend(acpRuntime = acpRuntime) to acpRuntime
    }

    private fun rpcResult(
        id: JsonPrimitive?,
        result: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            put("result", result)
        }

    private fun rpcError(
        id: JsonPrimitive?,
        code: Int,
        message: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            if (id != null) put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }

    private fun elicitationRequest(
        id: String,
        sessionId: String,
        fieldKey: String,
        title: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "elicitation/create")
            putJsonObject("params") {
                put("sessionId", sessionId)
                put("mode", "form")
                put("message", title)
                putJsonObject("requestedSchema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject(fieldKey) {
                            put("type", "string")
                            put("title", title)
                        }
                    }
                }
            }
        }

    private fun modelConfigOption(
        providerId: String,
        modelId: String,
    ): JsonObject =
        buildJsonObject {
            put("id", "model")
            put("name", "Model")
            put("currentValue", "$providerId/$modelId")
            putJsonArray("options") {
                add(
                    buildJsonObject {
                        put("value", "$providerId/$modelId")
                        put("name", "${providerId.replaceFirstChar { it.uppercase() }} / $modelId")
                    },
                )
            }
        }

    private fun sessionObj(
        id: String,
        cwd: String,
        title: String,
    ): JsonObject =
        buildJsonObject {
            put("sessionId", id)
            put("cwd", cwd)
            put("title", title)
        }

    private fun remoteMessageJson(
        id: String,
        sessionId: String,
        role: String,
    ): String = """{"info":{"id":"$id","sessionID":"$sessionId","role":"$role","time":{"created":1}},"parts":[]}"""

    private fun message(
        id: String,
        role: String,
        text: String,
        model: OpenCodeModelReference? = null,
        created: Long = 0L,
    ) = OpenCodeMessage(
        info =
            OpenCodeMessageInfo(
                id = id,
                sessionId = "s",
                role = role,
                time = OpenCodeTime(created = created),
                model = model,
                tokens = model?.let { OpenCodeSessionTokens(input = created) },
            ),
        parts = listOf(OpenCodePart(id = "$id:text", sessionId = "s", messageId = id, type = "text", text = text)),
    )

    private fun modelOption(value: String): JsonObject =
        buildJsonObject {
            put("id", MODEL_CONFIG_ID)
            put("currentValue", value)
        }

    private fun configOptionUpdate(
        sessionId: String,
        model: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", "config_option_update")
                    putJsonArray("configOptions") { add(modelOption(model)) }
                }
            }
        }

    private fun usageUpdate(
        sessionId: String,
        used: Long,
        size: Long,
        cost: Double,
    ): JsonObject =
        Json
            .parseToJsonElement(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$sessionId",""" +
                    """"update":{"sessionUpdate":"usage_update","used":$used,"size":$size,"cost":{"amount":$cost,"currency":"USD"}}}}""",
            ).jsonObject

    private fun sessionUpdateText(
        sessionId: String,
        updateType: String,
        text: String,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", updateType)
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                }
            }
        }

    /** An `opencode/session/child_update` notification: the subagent's status, or a chunk of what it said. */
    private fun childUpdate(
        type: String,
        status: String? = null,
        text: String? = null,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", AcpProtocolCodec.METHOD_CHILD_UPDATE)
            putJsonObject("params") {
                put("childSessionId", CHILD)
                put("parentSessionId", FORK)
                put("type", type)
                status?.let { put("status", it) }
                text?.let {
                    putJsonObject("update") {
                        put("sessionUpdate", "agent_message_chunk")
                        putJsonObject("content") {
                            put("type", "text")
                            put("text", it)
                        }
                    }
                }
            }
        }

    /** A tool's request to run on the side question's fork, as ACP asks: with the options the agent offers for it. */
    private fun permissionRequest(
        sessionId: String,
        id: String = ASKING_TO_RUN,
    ): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", AcpProtocolCodec.METHOD_SESSION_REQUEST_PERMISSION)
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("toolCall") {
                    put("toolCallId", "call-1")
                    put("title", "Read Parser.kt")
                    put("kind", "read")
                }
                putJsonArray("options") {
                    add(
                        buildJsonObject {
                            put(OPTION_ID, "allow")
                            put("name", "Allow")
                            put("kind", "allow_once")
                        },
                    )
                    add(
                        buildJsonObject {
                            put(OPTION_ID, "deny")
                            put("name", "Deny")
                            put("kind", "reject_once")
                        },
                    )
                }
            }
        }

    /** What a request's [params] say under [key], or empty. */
    private fun JsonObject?.text(key: String): String = (this?.get(key)?.jsonPrimitive?.contentOrNull).orEmpty()

    private companion object {
        /** The fork a side question of the scripted tests runs on, the subagent it starts, and the file its forks are written to. */
        const val FORK = "ses_fork"
        const val CHILD = "ses_child"
        const val SIDE_FORKS_FILE = "opencode-side-forks.json"

        /** The ids of the requests the fork and its subagent make: to run a tool, twice, and to ask the user. */
        const val ASKING_TO_RUN = "fork-asks-to-run"
        const val ASKING_FOR_CHILD = "child-asks-to-run"
        const val ASKING_THE_USER = "fork-asks-the-user"
        const val OPTION_ID = "optionId"
        const val PROMPT_USAGE = """{"inputTokens":1200,"outputTokens":300,"thoughtTokens":40,"cachedReadTokens":7800}"""

        /** The OpenCode the app bundles; the in-app updater can move a device to 2.x. */
        const val BUNDLED_OPENCODE_VERSION = "1.19.6"
        const val REQUEST_TIMEOUT_SECONDS = 5L
        const val NO_DIFF_TIMEOUT_MILLIS = 200L
        const val ANTHROPIC = "anthropic"
        const val ZAI = "zai-coding-plan"
        const val OPENCODE_ONE = "1.19.6"
        const val OPENCODE_TWO = "2.5.1"
        const val MODELS_TWO = "models --standalone"
        const val NO_SERVER_ON_ONE = "1.x reads auth.json itself"
        const val OPENAI = "openai"
        const val CUSTOM_PROVIDER = "acme"
        const val NO_ACP_FOR_KEYS = "saving a key must not launch ACP"
        const val FOREIGN_KEY = "key-from-another-tool"
        const val GLM = "glm-4.6"
        const val AUTH_JSON = "root/.local/share/opencode/auth.json"
        val KEY_POST_PATH = Regex("/api/integration/([^/]+)/connect/key")
        const val CONTENT_TYPE = "Content-Type"
        const val JSON_TYPE = "application/json"
    }
}

private const val ROLE_USER_NAME = "user"
private const val EPHEMERAL_LOG_PATH = "logs/opencode-ephemeral.log"
private const val MODEL_CONFIG_ID = "model"
private const val SET_CONFIG_OPTION = "session/set_config_option"
private const val ROLE_ASSISTANT_NAME = "assistant"
private const val GLM_5_4 = "glm-5.4"
