package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.api.OpenCodeApi
import com.yugahashimoto.andcode.core.api.OpenCodeApiClient
import com.yugahashimoto.andcode.core.api.OpenCodeV2ApiClient
import com.yugahashimoto.andcode.data.connection.ConnectionProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abstraction for running short-lived HTTP operations against an on-demand `opencode serve`
 * instance for capabilities that ACP stdio does not expose yet (provider/MCP OAuth,
 * single-message deletion, and message-scoped session forking).
 */
interface EphemeralOpenCodeHttpBridge {
    /** Runs a one-shot operation against a freshly spawned (or active OAuth) HTTP server. */
    suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T

    /**
     * Starts (or reuses) an OAuth-scoped HTTP server kept alive until [finishAuthSession] or
     * [close] is called, preserving in-memory PKCE/OAuth state between authorize and callback.
     */
    suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T

    /**
     * Completes an OAuth flow on the active auth server (or an ephemeral one if none is open) and
     * terminates the temporary server afterwards.
     */
    suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T

    /**
     * Cancels any in-flight OAuth server and timeout job without closing the bridge itself, so
     * subsequent operations can still spawn fresh ephemeral servers.
     */
    suspend fun resetAuthSession()

    fun close()
}

/**
 * Spawns `opencode serve --hostname 127.0.0.1 --port <freePort>` inside the PRoot sandbox with a
 * short-lived random Basic Auth password, waits until the server answers its health check (V1
 * `global/health` or V2 `api/info`), and always destroys the temporary process tree when done.
 */
@Suppress("TooGenericExceptionCaught", "LongParameterList")
class DefaultEphemeralOpenCodeHttpBridge(
    private val runtimeDirectory: File,
    private val installedRuntimeProvider: () -> LocalRuntimeInstaller.InstalledRuntime?,
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        },
    private val githubToken: () -> String? = { null },
    private val isMeteredNetwork: () -> Boolean = { false },
    private val procRoot: File = File("/proc"),
    private val processSignal: (Long) -> Unit = { pid ->
        android.os.Process.killProcess(pid.toInt())
    },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val authTimeoutMillis: Long = DEFAULT_AUTH_TIMEOUT_MS,
    private val httpClient: OkHttpClient = OpenCodeApiClient.defaultHttpClient(),
    private val portProvider: () -> Int = { ServerSocket(0).use { it.localPort } },
    private val processStarter: (ProcessBuilder) -> Process = { it.start() },
    private val startupTimeoutMillis: Long = STARTUP_TIMEOUT_MS,
) : EphemeralOpenCodeHttpBridge {
    private val authLock = Mutex()
    private val timeoutScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var activeAuthServer: EphemeralServer? = null

    @Volatile
    private var authTimeoutJob: Job? = null

    private data class EphemeralServer(
        val process: Process,
        val api: OpenCodeApi,
    )

    override suspend fun <T> withClient(block: suspend (OpenCodeApi) -> T): T =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Ephemeral HTTP bridge is closed" }
            val server = spawnAndAwaitReady()
            try {
                check(!closed.get()) { "Ephemeral HTTP bridge is closed" }
                block(server.api)
            } finally {
                destroyServer(server)
            }
        }

    override suspend fun <T> beginAuthSession(block: suspend (OpenCodeApi) -> T): T =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Ephemeral HTTP bridge is closed" }
            val spawned = spawnAndAwaitReady()
            authLock.withLock {
                if (closed.get()) {
                    destroyServer(spawned)
                    error("Ephemeral HTTP bridge is closed")
                }
                authTimeoutJob?.cancel()
                authTimeoutJob = null
                activeAuthServer?.let { old ->
                    activeAuthServer = null
                    destroyServer(old)
                }
                activeAuthServer = spawned
                try {
                    val result = block(spawned.api)
                    if (closed.get()) {
                        if (activeAuthServer === spawned) activeAuthServer = null
                        destroyServer(spawned)
                        error("Ephemeral HTTP bridge is closed")
                    }
                    scheduleAuthTimeout(spawned)
                    result
                } catch (error: Throwable) {
                    if (activeAuthServer === spawned) activeAuthServer = null
                    destroyServer(spawned)
                    throw error
                }
            }
        }

    override suspend fun <T> finishAuthSession(block: suspend (OpenCodeApi) -> T): T =
        withContext(Dispatchers.IO) {
            authLock.withLock {
                authTimeoutJob?.cancel()
                authTimeoutJob = null
                val existing = activeAuthServer?.takeIf { it.process.isAlive }
                if (existing != null) activeAuthServer = null
                if (closed.get()) {
                    existing?.let(::destroyServer)
                    error("Ephemeral HTTP bridge is closed")
                }
                val server = existing ?: spawnAndAwaitReady()
                try {
                    check(!closed.get()) { "Ephemeral HTTP bridge is closed" }
                    block(server.api)
                } finally {
                    destroyServer(server)
                }
            }
        }

    override suspend fun resetAuthSession() {
        withContext(NonCancellable + Dispatchers.IO) {
            authLock.withLock {
                authTimeoutJob?.cancel()
                authTimeoutJob = null
                activeAuthServer?.let { current ->
                    activeAuthServer = null
                    destroyServer(current)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        authTimeoutJob?.cancel()
        authTimeoutJob = null
        if (authLock.tryLock()) {
            try {
                activeAuthServer?.let { current ->
                    activeAuthServer = null
                    destroyServer(current)
                }
            } finally {
                authLock.unlock()
            }
            shutdownResources()
        } else {
            CoroutineScope(Dispatchers.IO).launch {
                authLock.withLock {
                    activeAuthServer?.let { current ->
                        activeAuthServer = null
                        destroyServer(current)
                    }
                }
                shutdownResources()
            }
        }
    }

    private fun scheduleAuthTimeout(server: EphemeralServer) {
        authTimeoutJob?.cancel()
        if (authTimeoutMillis <= 0L) return
        authTimeoutJob =
            timeoutScope.launch {
                delay(authTimeoutMillis)
                authLock.withLock {
                    if (activeAuthServer === server) {
                        activeAuthServer = null
                        destroyServer(server)
                    }
                }
            }
    }

    private fun shutdownResources() {
        timeoutScope.cancel()
        runCatching { httpClient.dispatcher.executorService.shutdown() }
        runCatching { httpClient.connectionPool.evictAll() }
    }

    private suspend fun spawnAndAwaitReady(): EphemeralServer {
        val installed =
            installedRuntimeProvider()
                ?: error("Android local OpenCode runtime is not installed")
        require(installed.openCode?.isFile == true) { "Local OpenCode binary is missing" }
        val port = portProvider()
        val password = UUID.randomUUID().toString()
        val workspace = File(runtimeDirectory, "workspace").apply { mkdirs() }
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val logs = File(runtimeDirectory, "logs").apply { mkdirs() }
        val logFile = File(logs, "opencode-ephemeral.log")
        truncateLogFile(logFile, MAX_EPHEMERAL_LOG_BYTES)

        val command =
            prootCommandPrefix(installed.commandSuite, installed.rootfs, workspace) +
                listOf(
                    "-w",
                    LocalOpenCodeAcpRuntime.WORKSPACE_ROOT,
                    OPENCODE_BINARY,
                    "serve",
                    "--hostname",
                    "127.0.0.1",
                    "--port",
                    port.toString(),
                )

        val builder =
            ProcessBuilder(command)
                .directory(runtimeDirectory)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        builder.environment().apply {
            clear()
            putAll(
                localRuntimeEnvironment(
                    suiteEnvironment = installed.commandSuite.environment(),
                    prootTmp = prootTmp,
                    githubToken = githubToken(),
                    meteredNetwork = isMeteredNetwork(),
                ),
            )
            put(ENV_SERVER_PASSWORD, password)
            put(ENV_SERVER_USERNAME, DEFAULT_USERNAME)
        }
        val process = processStarter(builder)
        val profile =
            ConnectionProfile(
                name = "local-ephemeral",
                baseUrl = "http://127.0.0.1:$port",
                username = DEFAULT_USERNAME,
                password = password,
            )
        // OpenCode 1.x serves the legacy routes and 2.x the `api/` ones. The in-app updater can move
        // the binary to a 2.x release, and its recorded version says which one is installed. The
        // version is used rather than probing, since a 1.x server forwards unknown paths such as
        // `api/info` to the web, which would slow every start.
        val api: OpenCodeApi =
            if (isOpenCodeTwoOrLater(installed.metadata.version)) {
                OpenCodeV2ApiClient(profile = profile, httpClient = httpClient, json = json)
            } else {
                OpenCodeApiClient(profile = profile, httpClient = httpClient, json = json)
            }
        val startedAt = nowMillis()
        return try {
            awaitHealth(process, api)
            noteStartup(logFile, "answered after ${nowMillis() - startedAt} ms")
            EphemeralServer(process = process, api = api)
        } catch (cancel: CancellationException) {
            destroyProcess(process)
            throw cancel
        } catch (error: Throwable) {
            noteStartup(logFile, "did not start after ${nowMillis() - startedAt} ms: ${error.message ?: error.javaClass.simpleName}")
            destroyProcess(process)
            throw error
        }
    }

    private suspend fun awaitHealth(
        process: Process,
        api: OpenCodeApi,
    ) {
        val deadline = nowMillis() + startupTimeoutMillis
        while (nowMillis() < deadline && !closed.get()) {
            if (!process.isAlive) {
                val code = runCatching { process.exitValue() }.getOrNull()
                error("Ephemeral opencode serve exited early (code=$code)")
            }
            try {
                if (api.health().healthy) return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Keep polling until the server binds or times out.
            }
            delay(POLL_INTERVAL_MS)
        }
        check(!closed.get()) { "Ephemeral HTTP bridge is closed" }
        error("Timed out waiting for ephemeral opencode serve health")
    }

    /**
     * One line in the server's own log, which Diagnostics shows, saying how long the start took or
     * why it failed. A failed start leaves the provider settings with only the connected providers,
     * and without this nothing on the phone said why.
     */
    private fun noteStartup(
        logFile: File,
        outcome: String,
    ) {
        runCatching { logFile.appendText("[AndCode] opencode serve $outcome\n") }
    }

    private fun destroyServer(server: EphemeralServer) {
        destroyProcess(server.process)
    }

    private fun destroyProcess(process: Process) {
        val rootPid = processId(process)
        if (rootPid != null) {
            val tree = processTreePostOrder(rootPid) { pid -> readDirectChildPids(pid, procRoot) }
            tree.forEach { pid -> runCatching { processSignal(pid) } }
        }
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
            }
        }
    }

    companion object {
        private const val OPENCODE_BINARY = "/usr/local/bin/opencode"
        private const val ENV_SERVER_PASSWORD = "OPENCODE_SERVER_PASSWORD"
        private const val ENV_SERVER_USERNAME = "OPENCODE_SERVER_USERNAME"
        private const val DEFAULT_USERNAME = "opencode"
        private const val MAX_EPHEMERAL_LOG_BYTES = 262_144L

        /**
         * The first start after an install can take far longer than later ones: the Linux
         * environment is cold, and setup may still be installing packages beside it. With 20 s
         * the first starts were killed before they answered, and the provider list showed only
         * the connected providers. A server that answers sooner is used as soon as it does.
         */
        private const val STARTUP_TIMEOUT_MS = 60_000L
        private const val POLL_INTERVAL_MS = 150L
        private const val DEFAULT_AUTH_TIMEOUT_MS = 10 * 60_000L
    }
}
