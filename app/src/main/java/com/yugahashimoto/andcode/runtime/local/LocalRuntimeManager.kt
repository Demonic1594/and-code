package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class LocalRuntimeMetadata(
    @SerialName("version") val version: String,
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

@Suppress("TooManyFunctions", "LongParameterList")
class LocalRuntimeManager(
    private val runtimeDirectory: File,
    private val abi: String,
    private val installer: LocalRuntimeInstaller? = null,
    private val processLauncher: LocalRuntimeProcessLauncher? = null,
    /** Whether the `opencode acp` child process we started is still alive. */
    private val processAlive: () -> Boolean = { processLauncher?.isRunning() == true },
    private val updateEngine: LocalRuntimeUpdateEngine? = null,
    private val runtimeOperations: LocalRuntimeOperations? = null,
    private val onStopActiveProcess: suspend () -> Unit = {},
    /**
     * The system-prompt preset OpenCode should use, written into the guest instructions file when
     * the runtime is prepared.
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
    private val stateLock = Any()
    private val mutableState = MutableStateFlow(computeStatus())
    val state: StateFlow<LocalRuntimeStatus> = mutableState.asStateFlow()

    private val mutableProcessExits = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    /**
     * Emits whenever the on-demand `opencode acp` process is stopped by a runtime operation (stop,
     * restart, update, reinstall, delete) while it was running, or the runtime stops being ready,
     * so observers can settle sessions whose turn died with that process.
     */
    val processExits: SharedFlow<Unit> = mutableProcessExits.asSharedFlow()

    private val mutableLastOperation = MutableStateFlow<LocalRuntimeOperationResult?>(null)
    val lastOperation: StateFlow<LocalRuntimeOperationResult?> = mutableLastOperation.asStateFlow()

    private fun updateState(next: LocalRuntimeStatus): LocalRuntimeStatus =
        synchronized(stateLock) {
            mutableState.value = next
            next
        }

    private fun isProcessRunning(): Boolean = processAlive()

    fun status(): LocalRuntimeStatus {
        val operation = mutableState.value
        if (operation is LocalRuntimeStatus.Installing || operation is LocalRuntimeStatus.Updating) {
            return operation
        }
        val computed = computeStatus()
        val died =
            synchronized(stateLock) {
                val previous = mutableState.value
                // An install or update can begin while the probe runs. Publishing over it would hide
                // that work, and whoever watches the state would release the wake lock it holds.
                if (previous is LocalRuntimeStatus.Installing || previous is LocalRuntimeStatus.Updating) return previous
                mutableState.value = computed
                previous is LocalRuntimeStatus.Ready && computed !is LocalRuntimeStatus.Ready
            }
        if (died) mutableProcessExits.tryEmit(Unit)
        return computed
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
                        updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                    }
                prepareInstalled(installed)
            }.onFailure { error ->
                updateState(LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.installFailed))
            }
        }

    suspend fun ensureRunning(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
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
                val installed = installer?.installedRuntime()
                if (installed != null) {
                    return@withLock Result.success(prepareInstalled(installed))
                }
                Result.success(LocalRuntimeStatus.Ready(metadata.version).also(::updateState))
            }
        }

    /** Stops any active on-demand `opencode acp` child process without changing installed status. */
    suspend fun stop(): Result<Unit> =
        operationMutex.withLock {
            runCatching {
                stopForOperation()
            }
        }

    /**
     * Restores a runtime left half-swapped by an update the OS interrupted, e.g. by killing the
     * app between the binary and metadata swaps.
     *
     * Runs under [operationMutex] so it waits for an in-flight update, reinstall or delete instead
     * of racing it. The lazy ACP launch calls this so interactive use gets the recovery that used
     * to live on the resident-server start path.
     */
    suspend fun recoverInterruptedUpdate() =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runRecoveryStep { updateEngine?.recover() }
                if (runtimeOperations == null) {
                    runRecoveryStep { installer?.recoverInterruptedActivation() }
                }
            }
        }

    private suspend fun runRecoveryStep(step: suspend () -> Unit) {
        try {
            step()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Recovery is best-effort: a failure must not stop the caller from attempting a launch.
        }
    }

    /** Stops any active `opencode acp` child process so the next turn launches with fresh config/mounts. */
    suspend fun restart(): Result<LocalRuntimeStatus.Ready> =
        withContext(Dispatchers.IO) {
            operationMutex.withLock {
                runCatching {
                    stopForOperation()
                    val metadata = currentMetadataForOperation() ?: error("Local runtime is not installed")
                    LocalRuntimeStatus.Ready(metadata.version).also(::updateState)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    updateState(LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.stopFailed))
                }
            }
        }

    suspend fun deleteRuntime(): Result<LocalRuntimeStatus.NotInstalled> =
        operationMutex.withLock {
            runCatching {
                withContext(Dispatchers.IO) {
                    stopForOperation()
                    // A guest tool update would keep writing into the folder as it is deleted.
                    installer?.stopGuestToolUpdate()
                    // Never File.deleteRecursively: it walks into a folder the guest linked from its
                    // rootfs or workspace, which could be this app's own data or shared storage.
                    require(GuestFiles.deleteTree(runtimeDirectory)) {
                        messages.deleteIncomplete
                    }
                }
                mutableLastOperation.value = null
                LocalRuntimeStatus.NotInstalled.also(::updateState)
            }.onFailure { error ->
                updateState(LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.deleteFailed))
            }
        }

    suspend fun reinstall(): Result<LocalRuntimeStatus.Ready> =
        operationMutex.withLock {
            stopForOperation()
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
                        updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                    }
                prepareInstalled(installed)
            }.onFailure { error ->
                updateState(LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.reinstallFailed))
            }
        }

    // UI readers must not wait on the installer's write lock during a long package download.
    fun fullDevelopmentToolsInstalled(): Boolean = readMetadata()?.hasFullDevelopmentTools() == true

    fun runtimeEnvironmentInstalled(): Boolean = readMetadata() != null && File(runtimeDirectory, "environment/rootfs").isDirectory

    fun languageServersInstalled(): Boolean = readMetadata()?.languageServersInstalled == true

    /** Whether the Settings switch has a server to run: the ones AndCode installed, or any the user did. */
    fun languageServersAvailable(): Boolean = languageServersInstalled() || installer?.anyLanguageServerInstalled() == true

    /** Whether an agent that runs in the shared sandbox is installed: Antigravity alone cannot use the servers. */
    fun sharedSandboxAgentInstalled(): Boolean =
        readMetadata()?.let { metadata -> LocalAgent.entries.any { it != LocalAgent.ANTIGRAVITY && metadata.has(it) } } == true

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
     * Adds an optional component to the installed runtime without rebuilding it. A failed download
     * must not turn an otherwise usable runtime into a broken one: the state it had before is
     * restored, and the attempt is reported as the failed [operation].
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
            try {
                stopForOperation()
                install(configuredInstaller) { progress, step, agent ->
                    updateState(LocalRuntimeStatus.Installing(progress, step, agent))
                }
                val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                prepareInstalled(installed)
                mutableLastOperation.value = null
                Result.success(Unit)
            } catch (error: Throwable) {
                // Restore the state the runtime had before the attempt; the persistent APK cache
                // lets the next retry reuse packages that finished downloading.
                val restoreError =
                    withContext(NonCancellable) {
                        runCatching {
                            val installed = configuredInstaller.installedRuntime() ?: error("Local runtime is not installed")
                            prepareInstalled(installed)
                        }.exceptionOrNull()
                    }
                if (restoreError != null) {
                    error.addSuppressed(restoreError)
                    updateState(LocalRuntimeStatus.Broken(messages.describe(error) ?: messages.installFailed))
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
            val ready = LocalRuntimeStatus.Ready(current.version).also(::updateState)
            mutableLastOperation.value = LocalRuntimeOperationResult.UpdateSkipped(current.version)
            return Result.success(ready)
        }

        val available = check as LocalRuntimeUpdateCheck.Available
        val targetVersion = available.release.version
        updateState(
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.preparingUpdate(),
            ),
        )
        val prepared =
            runCatching {
                engine.prepare(available.release) { progress, step ->
                    updateState(
                        LocalRuntimeStatus.Updating(
                            currentVersion = current.version,
                            targetVersion = targetVersion,
                            progress = progress,
                            step = step,
                        ),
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
            val ready = verifyAfterMutation()
            engine.commit()
            updateState(ready)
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

        updateState(
            LocalRuntimeStatus.Updating(
                currentVersion = current.version,
                targetVersion = targetVersion,
                progress = null,
                step = messages.rollingBackTo(targetVersion),
            ),
        )
        return try {
            stopForOperation()
            engine.rollback()
            val ready = verifyAfterMutation()
            engine.commit()
            updateState(ready)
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
        val restart = runCatching { verifyAfterMutation() }
        return restart.fold(
            onSuccess = { ready ->
                updateState(ready)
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
                updateState(
                    LocalRuntimeStatus.Broken(
                        messages.restoredButCannotStart(restoredMetadata.version, messages.describe(restartError).orEmpty()),
                    ),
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
        updateState(LocalRuntimeStatus.Ready(metadata.version))
    }

    private fun currentMetadataForOperation(): LocalRuntimeMetadata? = runtimeOperations?.currentMetadata() ?: readMetadata()

    private suspend fun stopForOperation() {
        beforeGuestChange()
        val wasRunning = isProcessRunning()
        val operations = runtimeOperations
        if (operations != null) {
            operations.stop()
        } else {
            runCatching { onStopActiveProcess() }
            withContext(Dispatchers.IO) { processLauncher?.stop() }
        }
        if (wasRunning) mutableProcessExits.tryEmit(Unit)
    }

    private suspend fun verifyAfterMutation(): LocalRuntimeStatus.Ready {
        runtimeOperations?.let { return it.start() }
        val configuredInstaller =
            installer
                ?: error("Local runtime installer is not configured")
        val installed =
            configuredInstaller.installedRuntime()
                ?: error("Local runtime is not installed")
        return prepareInstalled(installed)
    }

    internal suspend fun prepareInstalled(installed: LocalRuntimeInstaller.InstalledRuntime): LocalRuntimeStatus.Ready =
        withContext(Dispatchers.IO) {
            runCatching { installer?.provisionGuestCapabilitiesForExistingInstall() }
            applyOpenCodeSystemPrompt(installed.rootfs, systemPrompt())
            val ready = LocalRuntimeStatus.Ready(installed.metadata.version)
            updateState(ready)
            ready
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
        if (!metadata.has(LocalAgent.OPEN_CODE)) return LocalRuntimeStatus.NotInstalled
        val rootfs = File(runtimeDirectory, "environment/rootfs")
        val openCode = File(rootfs, "usr/local/bin/opencode")
        if (!rootfs.isDirectory || !openCode.isFile) {
            return LocalRuntimeStatus.Broken(messages.missingFiles)
        }
        if (metadata.version.isBlank()) {
            return LocalRuntimeStatus.Broken("Runtime metadata contains invalid values")
        }
        return LocalRuntimeStatus.Ready(metadata.version)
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

        /** The operation a language server install is reported under, when it fails. */
        private const val LANGUAGE_SERVERS_INSTALL = "language-servers-install"
        private val SUPPORTED_ABIS = setOf("arm64-v8a", "x86_64")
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
