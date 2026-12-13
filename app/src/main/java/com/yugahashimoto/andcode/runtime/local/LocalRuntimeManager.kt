package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@Serializable
data class LocalRuntimeMetadata(
    @SerialName("version") val version: String,
    @SerialName("port") val port: Int,
    @SerialName("installedAt") val installedAt: Long,
    @SerialName("runtimeVersion") val runtimeVersion: String = "legacy",
    @SerialName("abi") val abi: String = "unknown",
    /**
     * Agents provisioned into the sandbox, by [LocalAgent.id].
     *
     * Defaulted to OpenCode so runtimes installed before agents became selectable keep reporting
     * the agent they actually contain.
     */
    @SerialName("components") val components: Set<String> = setOf(LocalAgent.OPEN_CODE.id),
    /** Legacy runtimes installed the complete Alpine toolchain, but not its Debian equivalent. */
    @SerialName("fullDevelopmentToolsInstalled") val fullDevelopmentToolsInstalled: Boolean = true,
    @SerialName("fullDebianDevelopmentToolsInstalled") val fullDebianDevelopmentToolsInstalled: Boolean = false,
    /** Whether the Alpine sandbox was given the language servers (see [GuestLanguageServers]). */
    @SerialName("languageServersInstalled") val languageServersInstalled: Boolean = false,
) {
    fun has(agent: LocalAgent): Boolean = agent.id in components

    fun hasFullDevelopmentTools(): Boolean =
        fullDevelopmentToolsInstalled && (!has(LocalAgent.ANTIGRAVITY) || fullDebianDevelopmentToolsInstalled)

    fun with(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components + agent.id)

    fun without(agent: LocalAgent): LocalRuntimeMetadata = copy(components = components - agent.id)
}

class LocalRuntimeManager(
    private val runtimeDirectory: File,
    private val abi: String,
    private val portProbe: (Int) -> Boolean = ::defaultPortProbe,
    /** A loopback port nothing listens on, for when another app's server holds ours. */
    private val freePort: () -> Int = ::defaultFreePort,
    private val installer: LocalRuntimeInstaller? = null,
    private val processLauncher: LocalRuntimeProcessLauncher? = null,
    /** Whether the server process we started is still alive, independent of whether it answers. */
    private val processAlive: () -> Boolean = { processLauncher?.isRunning() == true },
    private val updateEngine: LocalRuntimeUpdateEngine? = null,
    private val runtimeOperations: LocalRuntimeOperations? = null,
    /**
     * The system-prompt preset OpenCode should start with, read at start time.
     *
     * Written here rather than only from a collector watching [state]: the collector runs after
     * [LocalRuntimeStatus.Ready] is published, so the first turn of a freshly started runtime - one
     * whose guest filesystem a reinstall has just replaced - could go out before the file existed
     * and silently miss the preset.
     */
    private val systemPrompt: () -> String? = { null },
    private val messages: LocalRuntimeMessages = LocalRuntimeMessages,
    /**
     * Runs, and is waited for, before anything replaces or deletes the guest filesystem: processes
     * the app keeps running there (`andcode-run`) must be gone before their files are.
     */
    private val beforeGuestChange: suspend () -> Unit = {},
) {
    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    private val operationMutex = Mutex()
    private val mutableState = MutableStateFlow(computeStatus())
    val state: StateFlow<LocalRuntimeStatus> = mutableState.asStateFlow()

    private val mutableLastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
    val lastOperation: StateFlow<LocalRuntimeOperationResult?> = mutableLastOperation.asStateFlow()

    fun status(): LocalRuntimeStatus {
        val operation = mutableState.value
        if (
            operation is LocalRuntimeStatus.Installing ||
            operation is LocalRuntimeStatus.Starting ||
            operation is LocalRuntimeStatus.Updating
        ) {
            return operation
        }
        // An install, start or update can begin while the probe runs. Publishing over it would hide
        // that work, and whoever watches the state would release the wake lock it holds.
        val computed = computeStatus()
        return if (mutableState.compareAndSet(operation, computed)) computed else mutableState.value
    }

    fun installedPort(): Int? = readMetadata()?.port

    /**
     * The basic-auth secret protecting the on-device OpenCode server, or null when nothing is
     * installed. See [LocalServerAuth] for why the server is not reachable without it.
     */
    fun localServerPassword(): String? = readMetadata()?.let { LocalServerAuth.password(runtimeDirectory) }

    fun isHealthy(): Boolean = installedPort()?.let(portProbe) == true

    fun setOnExit(callback: ((Int?, Long?, Long) -> Unit)?) {
        processLauncher?.setOnExit(callback)
    }

    fun lastExitCode(): Int? = processLauncher?.exitRecord()?.first

    fun lastExitAtMillis(): Long? = processLauncher?.exitRecord()?.second

    fun restartCount(): Int = processLauncher?.restartCount() ?: 0

    suspend fun installAndStart(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools: Boolean = false,
        installLanguageServers: Boolean = false,
    ): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            runCatching {
                beforeGuestChange()
                val installed =
                    configuredInstaller.install(
                        agents,
                        installFullDevelopmentTools,
                        installLanguageServers = installLanguageServers,
                    ) { progress, step, agent ->
                        mutableState.value = LocalRuntimeStatus.Installing(progress, step, agent)
                    }
                mutableState.value = LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port)
                startInstalled(installed)
            }.onFailure { error ->
                mutableState.value =
                    LocalRuntimeStatus.Broken(
                        messages.describe(error) ?: messages.installFailed,
                    )
            }
        }

    suspend fun start(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            startLocked()
        }

    suspend fun ensureRunning(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                // A prior update/rollback can be interrupted (app killed mid-swap) in a way recovery
                // itself cannot repair - e.g. the expected binary for either version is simply gone.
                // Every other recovery caller in this class wraps the attempt; left bare here, that
                // exception used to escape ensureRunning() uncaught and crash the app on every
                // subsequent start of the local runtime.
                runCatching { updateEngine?.recover() }
                val metadata =
                    readMetadata()
                        ?: return@withLock Result.failure(IllegalStateException("Local runtime is not installed"))
                val bundledVersion = installer?.bundledOpenCodeVersion()
                if (updateEngine != null &&
                    bundledVersion != null &&
                    compareRuntimeVersions(metadata.version, bundledVersion) < 0
                ) {
                    val updated = updateToLatestLocked()
                    if (updated.isSuccess) return@withLock updated
                }
                // Same reasoning as computeStatus(): only restart a server that is genuinely gone. A
                // live process that missed a probe is busy, and stopping it here would end whatever it
                // was busy with. Something else answering on the port is not ours: start our own,
                // which moves to a free port (startInstalled).
                if (serverIsOurs(metadata.port)) {
                    return@withLock Result.success(
                        LocalRuntimeStatus.Ready(metadata.version, metadata.port).also { mutableState.value = it },
                    )
                }
                processLauncher?.stop()
                startLocked()
            }
        }

    suspend fun stop(): Result<LocalRuntimeStatus.Stopped> =
        operationMutex.withLock {
            runCatching {
                withContext(Dispatchers.IO) { processLauncher?.stop() }
                val metadata = readMetadata() ?: error("Local runtime metadata is missing")
                LocalRuntimeStatus.Stopped(metadata.version, metadata.port).also { mutableState.value = it }
            }.onFailure { error ->
                mutableState.value =
                    LocalRuntimeStatus.Broken(
                        messages.describe(error) ?: messages.stopFailed,
                    )
            }
        }

    suspend fun restart(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runCatching {
                    stopForOperation()
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    mutableState.value =
                        LocalRuntimeStatus.Broken(
                            error.message ?: messages.stopFailed,
                        )
                    return@withLock Result.failure(error)
                }
                startLocked()
            }
        }

    suspend fun deleteRuntime(): Result<LocalRuntimeStatus.NotInstalled> =
        operationMutex.withLock {
            runCatching {
                beforeGuestChange()
                withContext(Dispatchers.IO) {
                    processLauncher?.stop()
                    // A guest tool update would keep writing into the folder as it is deleted.
                    installer?.stopGuestToolUpdate()
                    // Never File.deleteRecursively: it walks into a folder the guest linked from its
                    // rootfs or workspace, which could be this app's own data or shared storage.
                    require(GuestFiles.deleteTree(runtimeDirectory)) {
                        messages.deleteIncomplete
                    }
                }
                mutableLastOperation.value = null
                LocalRuntimeStatus.NotInstalled.also { mutableState.value = it }
            }.onFailure { error ->
                mutableState.value =
                    LocalRuntimeStatus.Broken(
                        messages.describe(error) ?: messages.deleteFailed,
                    )
            }
        }

    suspend fun reinstall(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            beforeGuestChange()
            withContext(Dispatchers.IO) { processLauncher?.stop() }
            val previousMetadata = readMetadata()
            File(runtimeDirectory, METADATA_FILE).delete()
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            runCatching {
                val options = reinstallInstallOptions(previousMetadata)
                val installed =
                    configuredInstaller.install(
                        agents = options.agents,
                        installFullDevelopmentTools = options.installFullDevelopmentTools,
                        installFullDebianDevelopmentTools = options.installFullDebianDevelopmentTools,
                        installLanguageServers = options.installLanguageServers,
                    ) { progress, step, agent ->
                        mutableState.value = LocalRuntimeStatus.Installing(progress, step, agent)
                    }
                startInstalled(installed)
            }.onFailure { error ->
                mutableState.value =
                    LocalRuntimeStatus.Broken(
                        messages.describe(error) ?: messages.reinstallFailed,
                    )
            }
        }

    // UI readers must not wait on the installer's write lock during a long package download.
    fun fullDevelopmentToolsInstalled(): Boolean = readMetadata()?.hasFullDevelopmentTools() == true

    fun languageServersInstalled(): Boolean = readMetadata()?.languageServersInstalled == true

    /** Whether the Settings switch has a server to run: the ones AndCode installed, or any the user did. */
    fun languageServersAvailable(): Boolean = languageServersInstalled() || installer?.anyLanguageServerInstalled() == true

    /** Whether an agent that runs in the shared sandbox is installed: Antigravity alone cannot use the servers. */
    fun sharedSandboxAgentInstalled(): Boolean =
        readMetadata()?.let { metadata -> LocalAgent.entries.any { it != LocalAgent.ANTIGRAVITY && metadata.has(it) } } == true

    fun runtimeEnvironmentInstalled(): Boolean = readMetadata() != null && File(runtimeDirectory, "environment/rootfs").isDirectory

    suspend fun installFullDevelopmentTools(): Result<Unit> =
        installAddon(
            operation = "development-tools-install",
            alreadyInstalled = { it.hasFullDevelopmentTools() },
            install = { installer, onProgress -> installer.installFullDevelopmentTools(onProgress) },
        )

    suspend fun installLanguageServers(): Result<Unit> =
        installAddon(
            operation = LANGUAGE_SERVERS_INSTALL,
            alreadyInstalled = { it.languageServersInstalled },
            install = { installer, onProgress -> installer.installLanguageServers(onProgress) },
        )

    /**
     * Adds an optional component to the installed runtime without rebuilding it. The server is
     * stopped for the install and started again after it, and a failed download must not turn an
     * otherwise usable runtime into a broken one: the state it had before is restored, and the
     * attempt is reported as the failed [operation].
     */
    private suspend fun installAddon(
        operation: String,
        alreadyInstalled: (LocalRuntimeMetadata) -> Boolean,
        install: suspend (LocalRuntimeInstaller, onProgress: (Float?, String, LocalAgent?) -> Unit) -> LocalRuntimeMetadata,
    ): Result<Unit> =
        operationMutex.withLock {
            val configuredInstaller =
                installer
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime installer is not configured"))
            if (configuredInstaller.installedMetadata()?.let(alreadyInstalled) == true) {
                return@withLock Result.success(Unit)
            }
            mutableLastOperation.value = null
            val wasRunning = status() is LocalRuntimeStatus.Ready
            try {
                if (wasRunning) withContext(Dispatchers.IO) { processLauncher?.stop() }
                install(configuredInstaller) { progress, step, agent ->
                    mutableState.value = LocalRuntimeStatus.Installing(progress, step, agent)
                }
                val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                if (wasRunning) {
                    startInstalled(installed)
                } else {
                    mutableState.value = LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port)
                }
                mutableLastOperation.value = null
                Result.success(Unit)
            } catch (error: Throwable) {
                // Restore the state the runtime had before the attempt; the persistent APK cache
                // lets the next retry reuse packages that finished downloading.
                val restoreError =
                    withContext(NonCancellable) {
                        runCatching {
                            val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                            if (wasRunning) {
                                startInstalled(installed)
                            } else {
                                mutableState.value = LocalRuntimeStatus.Stopped(installed.metadata.version, installed.metadata.port)
                            }
                        }.exceptionOrNull()
                    }
                if (restoreError != null) {
                    error.addSuppressed(restoreError)
                    mutableState.value = LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.installFailed)
                }
                if (error is CancellationException) throw error
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        operation = operation,
                        message = messages.describe(error) ?: messages.installFailed,
                    )
                Result.failure(error)
            }
        }

    /**
     * How the last rebuild of the sandbox left the language servers, told by
     * [LocalRuntimeInstaller.install] whichever path started the rebuild. A failed install left
     * a runtime that works, so it is shown as that failed operation rather than as a broken
     * runtime, and a later rebuild replaces the earlier report whichever way it went.
     */
    fun reportLanguageServersInstall(error: Throwable?) {
        val reported = (mutableLastOperation.value as? LocalRuntimeOperationResult.Failed)?.operation == LANGUAGE_SERVERS_INSTALL
        if (error == null && !reported) return
        mutableLastOperation.value =
            error?.let {
                LocalRuntimeOperationResult.Failed(
                    operation = LANGUAGE_SERVERS_INSTALL,
                    message = messages.describe(it) ?: messages.installFailed,
                )
            }
    }

    suspend fun checkForUpdate(): Result<LocalRuntimeUpdateCheck> =
        operationMutex.withLock {
            val engine =
                updateEngine
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime updater is not configured"))
            val metadata =
                currentMetadataForOperation()
                    ?: return@withLock Result.failure(IllegalStateException("Local runtime is not installed"))
            runCatching { engine.check(metadata.version, abi) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            operation = "update-check",
                            message = messages.describe(error) ?: messages.updateCheckFailed,
                        )
                }
        }

    suspend fun rollbackVersion(): String? =
        operationMutex.withLock {
            updateEngine?.rollbackVersion()
        }

    suspend fun updateToLatest(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            updateToLatestLocked()
        }

    suspend fun rollback(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            rollbackLocked()
        }

    private suspend fun updateToLatestLocked(): Result<LocalRuntimeStatus.Ready> {
        val engine =
            updateEngine
                ?: return Result.failure(IllegalStateException("Local runtime updater is not configured"))
        val current =
            currentMetadataForOperation()
                ?: return Result.failure(IllegalStateException("Local runtime is not installed"))
        val check =
            runCatching { engine.check(current.version, abi) }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            "update-check",
                            messages.describe(error) ?: messages.updateCheckFailed,
                        )
                    return Result.failure(error)
                }

        if (check is LocalRuntimeUpdateCheck.UpToDate) {
            val ready =
                if (serverIsOurs(current.port)) {
                    LocalRuntimeStatus.Ready(current.version, current.port)
                        .also { mutableState.value = it }
                } else {
                    startForOperation()
                }
            mutableLastOperation.value = LocalRuntimeOperationResult.UpdateSkipped(current.version)
            return Result.success(ready)
        }

        val available = check as LocalRuntimeUpdateCheck.Available
        val targetVersion = available.release.version
        mutableState.value =
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.preparingUpdate(),
            )
        val prepared =
            runCatching {
                engine.prepare(available.release) { progress, step ->
                    mutableState.value =
                        LocalRuntimeStatus.Updating(
                            currentVersion = current.version,
                            targetVersion = targetVersion,
                            progress = progress,
                            step = step,
                        )
                }
            }.getOrElse { error ->
                restoreStateBeforeMutation(current)
                if (error is CancellationException) throw error
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        "update-prepare",
                        messages.describe(error) ?: messages.updatePrepareFailed,
                    )
                return Result.failure(error)
            }

        return try {
            stopForOperation()
            engine.activate(prepared)
            val ready = startForOperation()
            engine.commit()
            mutableState.value = ready
            mutableLastOperation.value =
                LocalRuntimeOperationResult.Updated(
                    fromVersion = current.version,
                    toVersion = ready.version,
                )
            Result.success(ready)
        } catch (error: Throwable) {
            val recovery =
                withContext(NonCancellable) {
                    restoreAfterFailedMutation(
                        engine = engine,
                        fallbackMetadata = current,
                        attemptedVersion = targetVersion,
                        originalError = error,
                        rollbackOperation = false,
                    )
                }
            if (error is CancellationException) throw error
            recovery
        }
    }

    private suspend fun rollbackLocked(): Result<LocalRuntimeStatus.Ready> {
        val engine =
            updateEngine
                ?: return Result.failure(IllegalStateException("Local runtime updater is not configured"))
        val current =
            currentMetadataForOperation()
                ?: return Result.failure(IllegalStateException("Local runtime is not installed"))
        val targetVersion =
            runCatching { engine.rollbackVersion() }
                .getOrElse { error ->
                    if (error is CancellationException) throw error
                    mutableLastOperation.value =
                        LocalRuntimeOperationResult.Failed(
                            "rollback-check",
                            messages.describe(error) ?: messages.rollbackCheckFailed,
                        )
                    return Result.failure(error)
                }
                ?: return Result.failure(IllegalStateException("Rollback version is unavailable"))

        mutableState.value =
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.rollingBackTo(targetVersion),
            )
        return try {
            stopForOperation()
            engine.rollback()
            val ready = startForOperation()
            engine.commit()
            mutableState.value = ready
            mutableLastOperation.value =
                LocalRuntimeOperationResult.RolledBack(
                    fromVersion = current.version,
                    toVersion = ready.version,
                )
            Result.success(ready)
        } catch (error: Throwable) {
            val recovery =
                withContext(NonCancellable) {
                    restoreAfterFailedMutation(
                        engine = engine,
                        fallbackMetadata = current,
                        attemptedVersion = targetVersion,
                        originalError = error,
                        rollbackOperation = true,
                    )
                }
            if (error is CancellationException) throw error
            recovery
        }
    }

    private suspend fun restoreAfterFailedMutation(
        engine: LocalRuntimeUpdateEngine,
        fallbackMetadata: LocalRuntimeMetadata,
        attemptedVersion: String,
        originalError: Throwable,
        rollbackOperation: Boolean,
    ): Result<LocalRuntimeStatus.Ready> {
        runCatching { stopForOperation() }
            .exceptionOrNull()
            ?.let(originalError::addSuppressed)
        val recoveryError = runCatching { engine.recover() }.exceptionOrNull()
        recoveryError?.let(originalError::addSuppressed)
        val restoredMetadata = currentMetadataForOperation() ?: fallbackMetadata
        val restart = runCatching { startForOperation() }
        return restart.fold(
            onSuccess = { ready ->
                mutableState.value = ready
                mutableLastOperation.value =
                    if (rollbackOperation) {
                        LocalRuntimeOperationResult.RollbackFailedRestored(
                            attemptedVersion = attemptedVersion,
                            restoredVersion = ready.version,
                            reason = messages.describe(originalError) ?: messages.startAfterRollbackFailed,
                        )
                    } else {
                        LocalRuntimeOperationResult.AutomaticRollback(
                            failedVersion = attemptedVersion,
                            restoredVersion = ready.version,
                            reason = messages.describe(originalError) ?: messages.startAfterUpdateFailed,
                        )
                    }
                Result.failure(originalError)
            },
            onFailure = { restartError ->
                originalError.addSuppressed(restartError)
                mutableState.value =
                    LocalRuntimeStatus.Broken(
                        messages.restoredButCannotStart(restoredMetadata.version, messages.describe(restartError).orEmpty()),
                    )
                mutableLastOperation.value =
                    LocalRuntimeOperationResult.Failed(
                        operation = if (rollbackOperation) "rollback-recovery" else "update-recovery",
                        message = messages.describe(originalError) ?: messages.restoreFailed,
                    )
                Result.failure(originalError)
            },
        )
    }

    private fun restoreStateBeforeMutation(metadata: LocalRuntimeMetadata) {
        mutableState.value =
            if (serverIsOurs(metadata.port)) {
                LocalRuntimeStatus.Ready(metadata.version, metadata.port)
            } else {
                LocalRuntimeStatus.Stopped(metadata.version, metadata.port)
            }
    }

    private fun currentMetadataForOperation(): LocalRuntimeMetadata? = runtimeOperations?.currentMetadata() ?: readMetadata()

    private suspend fun stopForOperation() {
        beforeGuestChange()
        val operations = runtimeOperations
        if (operations != null) {
            operations.stop()
        } else {
            withContext(Dispatchers.IO) { processLauncher?.stop() }
        }
    }

    private suspend fun startForOperation(): LocalRuntimeStatus.Ready {
        runtimeOperations?.let { return it.start() }
        val configuredInstaller =
            installer
                ?: error("Local runtime installer is not configured")
        val installed =
            configuredInstaller.installedRuntime()
                ?: error("Local runtime is not installed")
        return startInstalled(installed)
    }

    private suspend fun startLocked(): Result<LocalRuntimeStatus.Ready> =
        runCatching {
            updateEngine?.recover()
            runtimeOperations?.let { operations ->
                val ready = operations.start()
                mutableState.value = ready
                return@runCatching ready
            }
            val configuredInstaller =
                installer
                    ?: error("Local runtime installer is not configured")
            withContext(Dispatchers.IO) {
                configuredInstaller.recoverInterruptedActivation()
            }
            val installed =
                configuredInstaller.installedRuntime()
                    ?: error("Local runtime is not installed")
            startInstalled(installed)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            mutableState.value =
                LocalRuntimeStatus.Broken(
                    messages.describe(error) ?: messages.startFailed,
                )
        }

    /**
     * Internal rather than private so [LocalRuntimeManagerTest] can drive the start ordering
     * directly: every public entry point reaches this through [LocalRuntimeInstaller], which needs a
     * `Context` a JVM unit test has no way to supply.
     */
    internal suspend fun startInstalled(installed: LocalRuntimeInstaller.InstalledRuntime): LocalRuntimeStatus.Ready =
        withContext(Dispatchers.IO) {
            val launcher =
                processLauncher
                    ?: error("Local runtime process launcher is not configured")
            // Published first, so a status check running meanwhile does not hide the start.
            mutableState.value = LocalRuntimeStatus.Starting(installed.metadata.version, installed.metadata.port)
            val runtime = onFreePortIfTaken(installed)
            startOn(launcher, runtime)
        }

    private fun startOn(
        launcher: LocalRuntimeProcessLauncher,
        installed: LocalRuntimeInstaller.InstalledRuntime,
    ): LocalRuntimeStatus.Ready {
        mutableState.value = LocalRuntimeStatus.Starting(installed.metadata.version, installed.metadata.port)
        // Runtimes installed before the guest MCP provisioning existed pick it up here; the
        // call is idempotent and a failure must never block the runtime start.
        runCatching { installer?.provisionGuestCapabilitiesForExistingInstall() }
        // Before the server starts, so its first turn already reads the selected preset.
        applyOpenCodeSystemPrompt(installed.rootfs, systemPrompt())
        if (!portProbe(installed.metadata.port)) launcher.start(installed)
        val ready =
            LocalRuntimeStatus.Ready(
                installed.metadata.version,
                installed.metadata.port,
            )
        mutableState.value = ready
        return ready
    }

    /**
     * Whether the server on [port] is this app's. Something answering is not enough: another
     * AndCode install (an upstream build beside this fork, or two builds of the same kind) can hold
     * the same port, and talking to it would send this app's password to a server that rejects it.
     * Ours is the process we started, or a server of ours that outlived an earlier app process
     * (which [LocalRuntimeProcessLauncher.start] replaces). A live process of ours counts even when
     * it misses a probe: it is busy, not gone.
     */
    private fun serverIsOurs(port: Int): Boolean = processAlive() || (portProbe(port) && processLauncher?.hasResidualServer(port) == true)

    /**
     * [installed] moved to a free port, recorded in the metadata, when something that is not ours
     * listens on its port; otherwise [installed] as it is. Every start comes through here, so a port
     * that an update or rollback brings back with older metadata is moved again if it is taken.
     */
    private fun onFreePortIfTaken(installed: LocalRuntimeInstaller.InstalledRuntime): LocalRuntimeInstaller.InstalledRuntime {
        val port = installed.metadata.port
        if (!portProbe(port) || serverIsOurs(port)) return installed
        val moved = installed.metadata.copy(port = freePort())
        writeMetadata(moved)
        return installed.copy(metadata = moved)
    }

    /** Replaces metadata.json in one rename, under the installer's lock when there is one. */
    private fun writeMetadata(metadata: LocalRuntimeMetadata) {
        val write = {
            val staged = File(runtimeDirectory, "$METADATA_FILE.port")
            staged.writeText(json.encodeToString(LocalRuntimeMetadata.serializer(), metadata))
            try {
                replaceFileAtomically(source = staged, destination = File(runtimeDirectory, METADATA_FILE))
            } finally {
                staged.delete()
            }
        }
        installer?.withMetadataLock(write) ?: write()
    }

    private fun computeStatus(): LocalRuntimeStatus {
        if (abi !in SUPPORTED_ABIS) return LocalRuntimeStatus.UnsupportedAbi(abi)
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return LocalRuntimeStatus.NotInstalled
        val metadata =
            runCatching {
                json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
            }.getOrElse { error ->
                return LocalRuntimeStatus.Broken("Runtime metadata is invalid: ${error.message}")
            }
        // A sandbox provisioned for Claude Code only is not a broken OpenCode install: OpenCode was
        // never asked for, so it is simply not installed and the UI should offer to add it.
        if (!metadata.has(LocalAgent.OPEN_CODE)) return LocalRuntimeStatus.NotInstalled
        val rootfs = File(runtimeDirectory, "environment/rootfs")
        val openCode = File(rootfs, "usr/local/bin/opencode")
        if (!rootfs.isDirectory || !openCode.isFile) {
            return LocalRuntimeStatus.Broken(messages.missingFiles)
        }
        if (metadata.version.isBlank() || metadata.port !in 1..65535) {
            return LocalRuntimeStatus.Broken("Runtime metadata contains invalid values")
        }
        // A missed probe is not proof of death. Our own child process is: if it is still running,
        // the server exists and is merely too busy to answer, and restarting it would destroy work
        // in progress rather than recover anything. Another app's server answering on the port is
        // not ours running (serverIsOurs).
        if (serverIsOurs(metadata.port)) return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
        return LocalRuntimeStatus.Stopped(metadata.version, metadata.port)
    }

    private fun readMetadata(): LocalRuntimeMetadata? {
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return null
        return runCatching {
            json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
        }.getOrNull()
    }

    companion object {
        private const val METADATA_FILE = "metadata.json"
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")

        /**
         * Timeout for the liveness probe.
         *
         * A loopback connect to a listening socket returns in well under a millisecond, so a
         * generous limit costs nothing while the server is healthy. It matters only when the device
         * is loaded — and the heaviest load this app produces is a Claude Code turn, a 250 MB
         * binary running under PRoot. At the previous 300 ms the probe missed under that load, the
         * watchdog read it as a dead server, and a perfectly healthy OpenCode was killed and
         * restarted. That is the "OpenCode keeps crashing" the logs never showed a crash for.
         */
        private const val PROBE_TIMEOUT_MILLIS = 2_500

        /** A port the system just handed out on loopback, so nothing listens on it. */
        fun defaultFreePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket -> socket.localPort }

        /** The operation a language server install is reported under, when it fails. */
        private const val LANGUAGE_SERVERS_INSTALL = "language-servers-install"

        fun defaultPortProbe(port: Int): Boolean =
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MILLIS)
                }
                true
            }.getOrDefault(false)
    }
}

internal data class ReinstallInstallOptions(
    val agents: Set<LocalAgent>,
    val installFullDevelopmentTools: Boolean,
    val installFullDebianDevelopmentTools: Boolean,
    val installLanguageServers: Boolean,
)

internal fun reinstallInstallOptions(previousMetadata: LocalRuntimeMetadata?): ReinstallInstallOptions =
    ReinstallInstallOptions(
        agents =
            previousMetadata?.components
                ?.mapNotNull(LocalAgent::fromId)
                ?.toSet()
                ?.takeIf(Set<LocalAgent>::isNotEmpty)
                ?: setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools = previousMetadata?.fullDevelopmentToolsInstalled == true,
        installFullDebianDevelopmentTools = previousMetadata?.fullDebianDevelopmentToolsInstalled == true,
        installLanguageServers = previousMetadata?.languageServersInstalled == true,
    )
