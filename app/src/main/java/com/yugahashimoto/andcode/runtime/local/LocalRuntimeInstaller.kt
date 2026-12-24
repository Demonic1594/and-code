package com.yugahashimoto.andcode.runtime.local

import android.content.Context
import android.system.Os
import androidx.annotation.StringRes
import com.yugahashimoto.andcode.BuildConfig
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.core.locale.AppLanguage
import com.yugahashimoto.andcode.runtime.LocalAgent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File

class LocalRuntimeInstaller(
    private val context: Context,
    private val runtimeDirectory: File,
    private val abi: String,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val manifestReader: LocalRuntimeManifestReader = LocalRuntimeManifestReader(context),
    private val downloader: VerifiedRuntimeDownloader = VerifiedRuntimeDownloader(httpClient),
    private val accessCoordinator: LocalRuntimeAccessCoordinator = LocalRuntimeAccessCoordinator(),
    /**
     * The user's own addition to the shared agent context, read when the files are written.
     *
     * A provider rather than a value so a change made in Settings takes effect on the next
     * runtime start without rebuilding the installer.
     */
    private val userAgentInstructions: () -> String = { "" },
    private val chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    /**
     * Where step text is read: the language picked now. The steps reach the runtime's notification
     * and screen, and [context] is the Application's, which keeps the one the process started in.
     */
    private val text: Context get() = AppLanguage.current(context)

    /**
     * Told how a rebuild left the language servers ([GuestLanguageServers]): the error that stopped
     * them, or null once they are in place. The app sets it once the runtime manager exists, which
     * is after this installer: a rebuild is started by that manager and by each agent's own
     * controller alike, and all of them report the same way through here.
     */
    var onLanguageServersInstalled: (Throwable?) -> Unit = {}

    private val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    data class InstalledRuntime(
        val metadata: LocalRuntimeMetadata,
        val commandSuite: EmbeddedCommandSuite.Paths,
        val rootfs: File,
        /** Null when the sandbox was provisioned without the OpenCode agent. */
        val openCode: File?,
        /** Debian Bookworm rootfs for the glibc-linked official Antigravity binary. */
        val antigravityRootfs: File? = null,
    )

    /**
     * Provisions the shared Alpine sandbox and the requested [agents].
     *
     * Agents already recorded in the current install are carried over, so adding one never silently
     * removes another. The OpenCode binary — by far the largest download — is fetched only when
     * OpenCode is actually among the resulting agents.
     */
    suspend fun install(
        agents: Set<LocalAgent> = setOf(LocalAgent.OPEN_CODE),
        installFullDevelopmentTools: Boolean = false,
        installFullDebianDevelopmentTools: Boolean = installFullDevelopmentTools,
        /** Adds [GuestLanguageServers]; an environment that already has them keeps them either way. */
        installLanguageServers: Boolean = false,
        /**
         * Progress, the step to show, and which agent that step belongs to - null for the shared
         * Alpine environment every agent runs in. One install provisions the whole selection, so
         * without the third argument the setup guide attributed every step to OpenCode and showed
         * "Installing Claude Code" underneath the OpenCode heading.
         */
        onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> },
    ): InstalledRuntime =
        whileUsingRuntimeCache {
            // A new step must not inherit the previous step's log or byte counters. Steps that do
            // have details publish them themselves right after this label change.
            var lastStep: String? = null
            val report: (Float?, String, LocalAgent?) -> Unit = { progress, step, agent ->
                if (step != lastStep) {
                    lastStep = step
                    InstallDetailsTracker.clear()
                }
                onProgress(progress, step, agent)
            }
            // The shared environment's own steps, which belong to no single agent.
            val onShared: (Float?, String) -> Unit = { progress, step -> report(progress, step, null) }
            val onClaude: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.CLAUDE_CODE) }
            val onAntigravity: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.ANTIGRAVITY) }
            val onCodex: (Float?, String) -> Unit = { progress, step -> report(progress, step, LocalAgent.CODEX) }
            runtimeDirectory.mkdirs()
            onShared(0.02f, text.getString(R.string.install_step_preparing_command_env))
            val existingMetadata = installedMetadata()
            val requestedAgents =
                agents + (
                    existingMetadata?.let {
                            existing ->
                        LocalAgent.entries.filter(existing::has)
                    } ?: emptyList()
                )
            // Runtimes created before this option existed already contain the full toolchain, and
            // adding another agent must not silently remove it by rebuilding a smaller rootfs.
            val includeFullDevelopmentTools =
                installFullDevelopmentTools || existingMetadata?.fullDevelopmentToolsInstalled == true
            // The Debian rootfs is a separate environment with its own flag. Reusing the Alpine one
            // forced the ~430-package toolchain onto users who only added Antigravity.
            val includeFullDebianDevelopmentTools =
                includeFullDebianDevelopmentTools(installFullDebianDevelopmentTools, existingMetadata)
            // The same for the language servers: adding an agent must not drop what was downloaded for them.
            val includeLanguageServers = installLanguageServers || existingMetadata?.languageServersInstalled == true
            require(requestedAgents.isNotEmpty()) { "At least one agent must be selected" }
            val commandSuite = EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
            val manifest = manifestReader.read()
            val architecture = manifest.architecture(abi)
            val cache = File(runtimeDirectory, "cache").apply { mkdirs() }
            val staging = File(runtimeDirectory, "environment.staging")
            val active = File(runtimeDirectory, "environment")
            val rollback = File(runtimeDirectory, "environment.rollback")
            accessCoordinator.write {
                recoverInterruptedRuntimeEnvironment(
                    active = active,
                    rollback = rollback,
                    topLevelMetadata = File(runtimeDirectory, METADATA_FILE),
                )
            }
            // Never File.deleteRecursively: a staging left by a failed install holds guest files,
            // links among them, and that walks into a linked folder.
            GuestFiles.deleteTree(staging)
            staging.mkdirs()

            try {
                val alpineArchive = File(cache, "alpine-${manifest.alpineVersion}-$abi.tar.gz")
                download(
                    architecture.alpineUrl,
                    alpineArchive,
                    architecture.alpineSha256,
                    0.05f,
                    0.22f,
                    R.string.install_step_downloading_alpine,
                    onShared,
                )
                val withOpenCode = LocalAgent.OPEN_CODE in requestedAgents
                val openCodeArchive =
                    File(cache, openCodeArchiveName(manifest.openCodeVersion, abi)).takeIf { withOpenCode }?.also { archive ->
                        download(
                            architecture.openCodeUrl,
                            archive,
                            architecture.openCodeSha256,
                            0.24f,
                            0.72f,
                            R.string.install_step_downloading_opencode,
                            onShared,
                        )
                    }

                val rootfs = File(staging, "rootfs").apply { mkdirs() }
                onShared(0.75f, text.getString(R.string.install_step_extracting_linux_env))
                alpineArchive.inputStream().use { RuntimeArchive.extractTarGz(it, rootfs) }

                val openCodeBinary =
                    openCodeArchive?.let { archive ->
                        onShared(0.85f, text.getString(R.string.install_step_extracting_opencode))
                        extractOpenCode(archive, staging, rootfs)
                    }
                configureRootfs(rootfs, commandSuite)
                val antigravityRootfs =
                    if (LocalAgent.ANTIGRAVITY in requestedAgents) {
                        onAntigravity(0.90f, text.getString(R.string.install_step_preparing_antigravity_rootfs))
                        DebianRootfsInstaller(runtimeDirectory, abi, downloader, httpClient, commandSuite).installInto(
                            File(staging, "antigravity-rootfs"),
                            installFullDevelopmentTools = includeFullDebianDevelopmentTools,
                        ) { progress ->
                            onAntigravity(0.90f + progress * 0.03f, text.getString(R.string.install_step_preparing_antigravity_rootfs))
                        }
                    } else {
                        null
                    }
                if (antigravityRootfs != null) {
                    // The Debian rootfs is rebuilt from scratch, so without this the Antigravity
                    // token and agy's config are lost. Run before the provisioning below so the
                    // built-in MCP registrations merge into the carried
                    // root/.gemini/config/mcp_config.json (keeping the user's own servers) and the
                    // agent-context files land on top of the carried files. The guest settings
                    // file is excluded because DebianRootfsInstaller.installInto wrote a fresh one
                    // that AndCode owns. The result is ignored and anything unexpected is
                    // swallowed on purpose, like the Alpine carry-over below: a rebuild must not abort
                    // over a file that cannot be copied.
                    runCatching {
                        carryOverGuestHome(
                            currentRootfs = File(active, "antigravity-rootfs"),
                            stagingRootfs = antigravityRootfs,
                            keepFresh = setOf(AntigravityGuestSettings.RELATIVE_PATH),
                        )
                    }
                    ensureAndCodeAgentContext(antigravityRootfs, context, userAgentInstructions())
                    copyCaCertificates(rootfs, antigravityRootfs)
                    // Keep the Android-vision tool surface added for Claude/OpenCode available
                    // to agy's Debian tool runner as well. The scripts still fail closed when adb
                    // or Pillow is not installed; they are never silently replaced by a fork.
                    installAndroidHelperScripts(antigravityRootfs)
                    provisionBuiltInMcps(antigravityRootfs)
                }
                // Credentials and agent config live under /root inside the rootfs. Activation swaps
                // the whole environment directory, so without this the user is signed out of every
                // agent whenever another one is added or the runtime is reinstalled. It runs after
                // configureRootfs so the user's own files win over the fresh ones, and before the
                // agent context so that lands on top of the carried files.
                carryOverAlpineHome(File(active, "rootfs"), rootfs)
                // The carried configs replace the ones configureRootfs wrote, so a built-in server added
                // since this home was created would be missing (#609). Register them again; the merge
                // keeps the user's own servers.
                provisionBuiltInMcps(rootfs)
                ensureAndCodeAgentContext(rootfs, context, userAgentInstructions())
                onShared(
                    0.91f,
                    text.getString(
                        if (includeFullDevelopmentTools) {
                            R.string.install_step_installing_dev_tools
                        } else {
                            R.string.install_step_installing_runtime_tools
                        },
                    ),
                )
                installPackages(
                    rootfs = rootfs,
                    suite = commandSuite,
                    packages =
                        if (includeFullDevelopmentTools) {
                            REQUIRED_RUNTIME_PACKAGES + OPTIONAL_DEVELOPMENT_PACKAGES
                        } else {
                            REQUIRED_RUNTIME_PACKAGES
                        },
                )
                // Kept apart from the rest on purpose: the servers are an extra the user asked for,
                // and a download that fails here must not cost them the runtime that follows it.
                // The outcome is in the metadata, and reaches the screens through
                // [onLanguageServersInstalled] once the environment is in place.
                val languageServersInstallError: Throwable? =
                    if (includeLanguageServers) {
                        runCatching { installLanguageServersInto(rootfs, commandSuite, onShared) }
                            .onFailure { if (it is CancellationException) throw it }
                            .exceptionOrNull()
                    } else {
                        null
                    }
                if (LocalAgent.CLAUDE_CODE in requestedAgents) {
                    onClaude(0.93f, text.getString(R.string.install_step_installing_claude_code))
                    ClaudeCodeInstaller.installInto(rootfs, commandSuite, runtimeDirectory)
                    provisionClaudePermissionHook(rootfs)
                }
                if (LocalAgent.CODEX in requestedAgents) {
                    onCodex(0.935f, text.getString(R.string.install_step_downloading_codex))
                    // Into the staging rootfs like every other agent here, so it is swapped in with the
                    // environment and is not lost when a later install rebuilds the sandbox.
                    CodexInstaller.install(
                        rootfs,
                        abi,
                        runtimeDirectory,
                        accessCoordinator,
                        httpClient,
                        onBytes = InstallDetailsTracker::downloadProgress,
                    )
                }
                if (LocalAgent.ANTIGRAVITY in requestedAgents) {
                    onAntigravity(0.94f, text.getString(R.string.install_step_downloading_antigravity))
                    val antigravityRelease = resolveAntigravityRelease(abi, httpClient)
                    AntigravityInstaller(runtimeDirectory, downloader).installInto(
                        antigravityRootfs ?: rootfs,
                        { progress ->
                            onAntigravity(0.94f + progress * 0.04f, text.getString(R.string.install_step_installing_antigravity))
                        },
                        antigravityRelease,
                    )
                }

                val metadata =
                    LocalRuntimeMetadata(
                        version = if (withOpenCode) manifest.openCodeVersion else "",
                        installedAt = System.currentTimeMillis(),
                        runtimeVersion = manifest.runtimeVersion,
                        abi = abi,
                        components = requestedAgents.map(LocalAgent::id).toSet(),
                        fullDevelopmentToolsInstalled = includeFullDevelopmentTools,
                        fullDebianDevelopmentToolsInstalled = includeFullDebianDevelopmentTools && antigravityRootfs != null,
                        languageServersInstalled = includeLanguageServers && languageServersInstallError == null,
                    )
                File(staging, METADATA_FILE).writeText(json.encodeToString(metadata))
                onShared(0.96f, text.getString(R.string.install_step_activating_runtime))
                accessCoordinator.write {
                    // An update of the old environment's tools would keep writing into it as it is swapped out.
                    stopGuestToolUpdate()
                    activateRuntimeEnvironment(
                        active = active,
                        staging = staging,
                        rollback = rollback,
                        chmod = chmod,
                        finalizeActivation = { activated ->
                            replaceFileAtomically(
                                source = File(activated, METADATA_FILE),
                                destination = File(runtimeDirectory, METADATA_FILE),
                            )
                        },
                    )
                }
                if (includeLanguageServers) onLanguageServersInstalled(languageServersInstallError)
                // Archives are kept so a rebuild (adding an agent, a repair) need not download them
                // again, but one named for an older pin is never read again (#800).
                runCatching {
                    pruneStaleRuntimeArchives(
                        cache,
                        keep = setOf(alpineArchive.name, openCodeArchiveName(manifest.openCodeVersion, abi)),
                    )
                }
                onShared(1f, text.getString(R.string.install_step_done))
                InstalledRuntime(
                    metadata,
                    commandSuite,
                    File(active, "rootfs"),
                    openCodeBinary?.let { File(active, "rootfs/usr/local/bin/opencode") },
                    File(active, "antigravity-rootfs").takeIf { LocalAgent.ANTIGRAVITY in requestedAgents && it.isDirectory },
                )
            } catch (error: Throwable) {
                GuestFiles.deleteTree(staging)
                throw error
            } finally {
                InstallDetailsTracker.clear()
            }
        }

    fun recoverInterruptedActivation(): Boolean =
        accessCoordinator.write {
            recoverInterruptedRuntimeEnvironment(
                active = File(runtimeDirectory, "environment"),
                rollback = File(runtimeDirectory, "environment.rollback"),
                topLevelMetadata = File(runtimeDirectory, METADATA_FILE),
            )
        }

    /**
     * The provisioned sandbox, or null when no usable Linux environment exists yet.
     *
     * The OpenCode binary is no longer part of the liveness check: a Claude Code-only sandbox is a
     * complete, usable runtime and callers that need OpenCode check [InstalledRuntime.openCode].
     */
    fun installedRuntime(): InstalledRuntime? =
        // Runs before every guest command, and only normalises files: it must not stop background guest processes.
        accessCoordinator.write(notifyListeners = false) {
            val active = File(runtimeDirectory, "environment")
            normalizeRuntimeSymlinks(active)
            ensureEnvironmentGuestTmpDirectories(active, chmod)
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val rootfs = File(active, "rootfs")
            if (!metadataFile.isFile || !rootfs.isDirectory) return@write null
            val metadata =
                runCatching {
                    json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
                }.getOrNull() ?: return@write null
            val commandSuite =
                runCatching {
                    EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
                }.getOrNull() ?: return@write null
            InstalledRuntime(
                metadata,
                commandSuite,
                rootfs,
                File(rootfs, "usr/local/bin/opencode").takeIf { it.isFile },
                File(active, "antigravity-rootfs").takeIf { metadata.has(LocalAgent.ANTIGRAVITY) && it.isDirectory },
            )
        }?.also { installed ->
            listOfNotNull(installed.rootfs, installed.antigravityRootfs).forEach { rootfs ->
                ensureAndCodeAgentContext(rootfs, context, userAgentInstructions())
                refreshHelperScriptsOnce(rootfs)
            }
            // Repairs sandboxes whose `java` became JDK 21 before the pin existed; see [pinDefaultJvm].
            runCatching { pinDefaultJvm(installed.rootfs) }
        }

    /**
     * Copies this app version's guest scripts (the browser and schedule MCP servers among them) into
     * [rootfs], once per process. Every local agent passes through [installedRuntime], whereas the full
     * re-seed runs only when OpenCode's server starts: without this, a phone running Claude Code or
     * Antigravity alone would keep the scripts of the version it was installed with after an update,
     * and a browser tool that writes where this app no longer looks. An update starts a new process.
     * Each script is replaced by a rename, so one already running keeps its own copy. Callers that come
     * while the copy runs wait for it, and a copy that fails is tried again by the next one.
     */
    private fun refreshHelperScriptsOnce(rootfs: File) {
        val key = rootfs.absolutePath
        if (key in refreshedScriptRootfs) return
        synchronized(refreshedScriptRootfs) {
            if (key !in refreshedScriptRootfs && runCatching { installAndroidHelperScripts(rootfs) }.isSuccess) {
                refreshedScriptRootfs += key
            }
        }
    }

    /** Runs [block], which rewrites metadata.json, while nothing else reads or swaps the runtime. */
    fun <T> withMetadataLock(block: () -> T): T = accessCoordinator.write(notifyListeners = false, block)

    /** Metadata of the active install, without requiring the command suite to be extractable. */
    fun installedMetadata(): LocalRuntimeMetadata? = accessCoordinator.read { readInstalledMetadataUnlocked() }

    /**
     * The same metadata read without the runtime access lock.
     *
     * Startup's onboarding check runs synchronously on main and only asks which agents exist, so it
     * must not park behind a thread holding the coordinator's write lock. A read that lands in the
     * middle of a rewrite or swap of the file parses as null, the same answer as no install, which
     * is acceptable for that hint only. Anything that needs a consistent view of the active
     * environment must use [installedMetadata].
     */
    fun installedMetadataSnapshot(): LocalRuntimeMetadata? = readInstalledMetadataUnlocked()

    private fun readInstalledMetadataUnlocked(): LocalRuntimeMetadata? {
        val metadataFile = File(runtimeDirectory, METADATA_FILE)
        if (!metadataFile.isFile) return null
        return runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
    }

    /** Records [agent] as provisioned, so a later reinstall keeps it. */
    fun recordAgent(agent: LocalAgent) {
        accessCoordinator.write(notifyListeners = false) {
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val metadata =
                runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
                    ?: return@write
            metadataFile.writeText(json.encodeToString(metadata.with(agent)))
        }
    }

    /**
     * Removes [agent] from the active environment and from the record of installed agents, so a later
     * install that rebuilds the environment does not bring it back (#602).
     *
     * The caller stops the agent's processes first. OpenCode is not removed here: it is the Linux
     * environment's own agent, and that environment is deleted from the local runtime screen. The
     * record is changed only once the files are gone, so a removal that fails leaves the agent
     * installed and recorded as it was.
     */
    fun removeAgent(agent: LocalAgent) {
        require(agent != LocalAgent.OPEN_CODE) { "OpenCode is removed together with the Linux environment" }
        accessCoordinator.write {
            stopGuestToolUpdate()
            val active = File(runtimeDirectory, "environment")
            val rootfs = File(active, "rootfs")
            when (agent) {
                LocalAgent.CLAUDE_CODE -> {
                    val suite = EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
                    ClaudeCodeInstaller.uninstallFrom(rootfs, suite, runtimeDirectory)
                }
                LocalAgent.CODEX -> CodexInstaller.uninstallFrom(rootfs)
                LocalAgent.ANTIGRAVITY -> {
                    // Antigravity has a Debian environment of its own, which nothing else uses.
                    check(GuestFiles.deleteTree(File(active, "antigravity-rootfs"))) {
                        "Could not remove the Antigravity environment"
                    }
                    AntigravityInstaller.uninstallFrom(rootfs)
                }
                LocalAgent.OPEN_CODE -> Unit
            }
            val metadataFile = File(runtimeDirectory, METADATA_FILE)
            val metadata =
                runCatching { json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText()) }.getOrNull()
                    ?: return@write
            val updated =
                metadata.without(agent).let {
                    // The Debian toolchain lived in the environment that was just deleted.
                    if (agent == LocalAgent.ANTIGRAVITY) it.copy(fullDebianDevelopmentToolsInstalled = false) else it
                }
            metadataFile.writeText(json.encodeToString(updated))
        }
    }

    /** The installed environment an optional component is added to; see [installAddon]. */
    private class ActiveEnvironment(
        val metadata: LocalRuntimeMetadata,
        val alpineRootfs: File,
        /** Not there unless Antigravity was provisioned; see [LocalRuntimeInstaller.install]. */
        val antigravityRootfs: File,
        val suite: EmbeddedCommandSuite.Paths,
    )

    /** Installs the optional toolchain into the active sandbox without rebuilding the runtime. */
    suspend fun installFullDevelopmentTools(onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> }): LocalRuntimeMetadata =
        installAddon(onProgress, alreadyInstalled = { it.hasFullDevelopmentTools() }) { environment, onStep, isActive ->
            onStep(null, text.getString(R.string.install_step_installing_dev_tools))
            if (!environment.metadata.fullDevelopmentToolsInstalled) {
                installPackages(environment.alpineRootfs, environment.suite, OPTIONAL_DEVELOPMENT_PACKAGES)
            }
            if (environment.metadata.has(LocalAgent.ANTIGRAVITY) && !environment.metadata.fullDebianDevelopmentToolsInstalled) {
                if (!environment.antigravityRootfs.isDirectory) throw InstallerErrors.Environment.antigravityMissing()
                DebianRootfsInstaller(runtimeDirectory, abi, downloader, httpClient, environment.suite)
                    .installFullDevelopmentTools(environment.antigravityRootfs, isActive = isActive)
            }
            environment.metadata.copy(
                fullDevelopmentToolsInstalled = true,
                fullDebianDevelopmentToolsInstalled = environment.metadata.has(LocalAgent.ANTIGRAVITY),
            )
        }

    /** Installs the language servers into the active sandbox without rebuilding the runtime. */
    suspend fun installLanguageServers(onProgress: (Float?, String, LocalAgent?) -> Unit = { _, _, _ -> }): LocalRuntimeMetadata =
        installAddon(onProgress, alreadyInstalled = { it.languageServersInstalled }) { environment, onStep, _ ->
            installLanguageServersInto(environment.alpineRootfs, environment.suite, onStep)
            environment.metadata.copy(languageServersInstalled = true)
        }

    /**
     * Adds an optional component to the active sandbox without rebuilding the runtime: [install]
     * runs under the runtime's write lock, after the background tool update has been stopped (both
     * would hold the package manager's lock), and what it returns is recorded as the new metadata.
     * Nothing runs when [alreadyInstalled] says the component is there.
     */
    private suspend fun installAddon(
        onProgress: (Float?, String, LocalAgent?) -> Unit,
        alreadyInstalled: (LocalRuntimeMetadata) -> Boolean,
        install: (ActiveEnvironment, onStep: (Float?, String) -> Unit, isActive: () -> Boolean) -> LocalRuntimeMetadata,
    ): LocalRuntimeMetadata =
        whileUsingRuntimeCache {
            val isActive: () -> Boolean = currentCoroutineContext().job::isActive
            InstallDetailsTracker.clear()
            try {
                accessCoordinator.write {
                    val active = File(runtimeDirectory, "environment")
                    val rootfs = File(active, "rootfs")
                    val metadataFile = File(runtimeDirectory, METADATA_FILE)
                    if (!rootfs.isDirectory || !metadataFile.isFile) throw InstallerErrors.Environment.missing()
                    val metadata =
                        json.decodeFromString<LocalRuntimeMetadata>(metadataFile.readText())
                    if (alreadyInstalled(metadata)) return@write metadata

                    stopGuestToolUpdate()
                    val suite = EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled()
                    val environment = ActiveEnvironment(metadata, rootfs, File(active, "antigravity-rootfs"), suite)
                    val updated = install(environment, { progress, step -> onProgress(progress, step, null) }, isActive)

                    val encoded = json.encodeToString(updated)
                    File(active, METADATA_FILE).writeText(encoded)
                    replaceFileAtomically(File(active, METADATA_FILE), metadataFile)
                    onProgress(1f, text.getString(R.string.install_step_done), null)
                    updated
                }
            } finally {
                InstallDetailsTracker.clear()
            }
        }

    /**
     * Runs [GuestLanguageServers]' command in [rootfs], then adds AndCode's Kotlin launcher. Throws
     * when either fails; what the command printed is in the install log the setup screen shows.
     */
    private fun installLanguageServersInto(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        onProgress: (Float?, String) -> Unit,
    ) {
        val installLog = File(runtimeDirectory, "logs/language-server-install.log")
        onProgress(null, text.getString(R.string.install_step_installing_language_servers))
        val process = startGuestScript(rootfs, suite, GuestLanguageServers.script(), installLog)
        if (!process.waitFor(GuestLanguageServers.TIMEOUT_MINUTES, java.util.concurrent.TimeUnit.MINUTES)) {
            endTimedOutInstall(process)
            throw InstallerErrors.Environment.languageServersTimedOut()
        }
        if (process.exitValue() != 0) throw InstallerErrors.Environment.packagesFailed(readTail(installLog, 4000))
        GuestLanguageServers.installKotlinLauncher(rootfs)
    }

    /** Whether any language server is in the active sandbox, whether AndCode or the user installed it. */
    fun anyLanguageServerInstalled(): Boolean = GuestLanguageServers.anyInstalled(File(runtimeDirectory, "environment/rootfs"))

    fun bundledOpenCodeVersion(): String = manifestReader.read().openCodeVersion

    /**
     * Brings the active sandbox's Antigravity up to the newest official release.
     *
     * The release is resolved at update time — GitHub's `latest`, with this build's pin only as the
     * fallback when the lookup fails — so users no longer wait for an app release to receive new
     * Antigravity versions. When the guest already runs the resolved release (or something newer,
     * which a pin-degraded lookup can report) the ~90 MB download is skipped. Going through
     * [install] for any of this would provision a whole new environment directory to replace one
     * file; [AntigravityInstaller] swaps `agy` in place instead, leaving the Debian rootfs and
     * every agent's credentials untouched.
     *
     * Not serialised against [install]: that one builds a staging directory and swaps it in, so the
     * worst a concurrent run can do is discard this binary, which the next update reinstates. The
     * controller that owns both actions runs one at a time.
     */
    suspend fun updateAntigravity(onProgress: (Float) -> Unit = {}): String {
        val runtime = installedRuntime() ?: throw InstallerErrors.Environment.missing()
        val rootfs = runtime.antigravityRootfs ?: runtime.rootfs
        val release = resolveAntigravityRelease(abi, httpClient)
        val installed = AntigravityInstaller.installedVersion(rootfs)
        if (!shouldReplaceInstalledAntigravity(installed, release.version)) return installed!!
        return AntigravityInstaller(runtimeDirectory, downloader).installInto(rootfs, onProgress, release)
    }

    private fun extractOpenCode(
        archive: File,
        staging: File,
        rootfs: File,
    ): File {
        val extractDir = File(staging, "opencode-extract").apply { mkdirs() }
        try {
            archive.inputStream().use { RuntimeArchive.extractTarGz(it, extractDir) }
            val sourceBinary =
                extractDir.walkTopDown()
                    .firstOrNull { it.isFile && it.name == "opencode" }
                    ?: throw InstallerErrors.Environment.openCodeBinaryMissing()
            val binary = File(rootfs, "usr/local/bin/opencode")
            binary.parentFile?.mkdirs()
            sourceBinary.copyTo(binary, overwrite = true)
            if (!binary.setExecutable(true, false) && !binary.canExecute()) throw InstallerErrors.Environment.openCodeNotExecutable()
            return binary
        } finally {
            extractDir.deleteRecursively()
        }
    }

    /** [label] is read for every progress update, so a language picked mid-download shows at once. */
    private suspend fun download(
        url: String,
        destination: File,
        expectedSha256: String,
        startProgress: Float,
        endProgress: Float,
        @StringRes label: Int,
        onProgress: (Float?, String) -> Unit,
    ) {
        if (destination.isFile) {
            runCatching { RuntimeArchive.verifySha256(destination, expectedSha256) }
                .onSuccess {
                    onProgress(endProgress, text.getString(label))
                    return
                }
            destination.delete()
        }
        downloader.download(
            url = url,
            destination = destination,
            expectedSha256 = expectedSha256,
            onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
            onProgress = { fraction ->
                onProgress(
                    fraction?.let {
                        startProgress + (endProgress - startProgress) * it.coerceIn(0f, 1f)
                    },
                    text.getString(label),
                )
            },
        )
        onProgress(endProgress, text.getString(label))
    }

    private fun installPackages(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        packages: List<String>,
    ) {
        val installLog = File(runtimeDirectory, "logs/tool-install.log")
        val process =
            startGuestScript(
                rootfs,
                suite,
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                    "/sbin/apk --cache-dir /var/cache/apk add ${packages.joinToString(" ")} && " +
                    "/usr/sbin/update-ca-certificates && " +
                    // Drop cached packages no installed package needs any more, such as the
                    // previous version after an upgrade (#800). A failed clean never fails the install.
                    "{ /sbin/apk --cache-dir /var/cache/apk cache clean || true; }" +
                    GuestSearchTools.astGrepStep(packages) +
                    GuestSearchTools.tgrepStep() +
                    GuestSearchTools.uvStep(GuestToolUpdate.Flavor.ALPINE) +
                    GuestSearchTools.syntaxStep(GuestToolUpdate.Flavor.ALPINE),
                installLog,
            )
        val completed = process.waitFor(15, java.util.concurrent.TimeUnit.MINUTES)
        if (!completed) {
            endTimedOutInstall(process)
            throw InstallerErrors.Environment.toolsTimedOut()
        }
        if (process.exitValue() != 0) {
            // The hint sits between the headline and the raw log, or a 4000-character tail scrolls
            // it off the screen the error is read on.
            throw InstallerErrors.Environment.packagesFailed(readTail(installLog, 4000))
        }
        // `gradle` brings in JDK 21, which java-common would make the default `java`; see [pinDefaultJvm].
        runCatching { pinDefaultJvm(rootfs) }
    }

    /** Ends a guest install that ran out of time, together with the guest programs it started. */
    private fun endTimedOutInstall(process: Process) {
        process.destroyForcibly()
        // Reap, and take the guest package manager with us: a wedged apk holding rootfs
        // locks would survive the tracer kill. See [killManagedProcessTrees].
        process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
        runCatching { killManagedProcessTrees(runtimeDirectory, process) }
    }

    /**
     * Starts [script] as root in the Alpine [rootfs], apk's cache bound in, its output going to [log].
     * [showLog] puts the log on the setup screen; a background run leaves that screen alone.
     */
    private fun startGuestScript(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        script: String,
        log: File,
        showLog: Boolean = true,
    ): Process {
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val apkCache = File(runtimeDirectory, "cache/apk").apply { mkdirs() }
        File(rootfs, "var/cache/apk").mkdirs()
        val command =
            listOf(
                suite.proot.absolutePath,
                "--kill-on-exit",
                "--link2symlink",
                "-0",
                "-r",
                rootfs.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-b",
                "/system",
                "-b",
                "${apkCache.absolutePath}:/var/cache/apk",
                "-w",
                "/root",
                "/bin/sh",
                "-lc",
                script,
            )
        log.parentFile?.mkdirs()
        log.delete()
        if (showLog) InstallDetailsTracker.showLog(log)
        return ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.to(log))
            .apply {
                // The Android environment (CLASSPATH, BOOTCLASSPATH, ANDROID_*...) is not for
                // the guest; every other launcher here clears it first. The guest login shell
                // re-exports what it needs.
                environment().clear()
                environment().putAll(suite.environment())
                environment()["PROOT_TMP_DIR"] = prootTmp.absolutePath
            }
            .start()
    }

    /** Reads the last [characters] of [file] without allocating the whole file for them. */
    private fun readTail(
        file: File,
        characters: Int,
    ): String =
        runCatching {
            java.io.RandomAccessFile(file, "r").use { random ->
                val window = (characters.toLong() * 4).coerceAtMost(random.length())
                random.seek(random.length() - window)
                val bytes = ByteArray(window.toInt())
                random.readFully(bytes)
                bytes.decodeToString().takeLast(characters)
            }
        }.getOrDefault("")

    private fun configureRootfs(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
    ) {
        configureBaseRootfsLayout(rootfs, chmod)
        // The compact Alpine archive intentionally omits a few SONAME symlinks. apk loads
        // libapk.so.3 by SONAME, so restore the link before installing agent dependencies.
        val libApk = File(rootfs, "usr/lib/libapk.so.3")
        if (!libApk.exists() && File(rootfs, "usr/lib/libapk.so.3.0.0").isFile) {
            Os.symlink("libapk.so.3.0.0", libApk.absolutePath)
        }
        installAndroidHelperScripts(rootfs)
        provisionBuiltInMcps(rootfs)
        if (!suite.proot.isFile) throw InstallerErrors.Environment.prootMissing()
    }

    /**
     * Re-seeds the guest MCP servers (browser, schedule, settings, Android, files, checkpoints, deps, run,
     * watch) and agent registrations, and brings the profile of a login shell up to the current PATH
     * and to the folders the build tools keep, on runtimes that were installed before the
     * provisioning existed. Idempotent and safe to call on every start. Called on app start as well
     * as on the OpenCode start, because a runtime without OpenCode never starts the latter (#609).
     * Synchronized so the two calls never interleave their read-modify-write of the same config file.
     */
    @Synchronized
    fun provisionGuestCapabilitiesForExistingInstall() {
        val active = File(runtimeDirectory, "environment")
        listOf(File(active, "rootfs"), File(active, "antigravity-rootfs"))
            .filter(File::isDirectory)
            .forEach { rootfs ->
                // Each step on its own: one the guest blocked (a linked folder GuestFiles refuses)
                // must not keep the others, or the other rootfs, from being provisioned.
                runCatching { ensureGuestTmpDirectory(rootfs, chmod) }
                runCatching { installAndroidHelperScripts(rootfs) }
                runCatching { updateGuestProfile(rootfs) }
                BUILT_IN_MCPS.forEach { runCatching { provisionBuiltInMcp(rootfs, it.name, it.bin, it.timeoutMillis) } }
                provisionClaudePermissionHook(rootfs)
            }
    }

    /** Serialises [installMissingGuestTools] against [stopGuestToolUpdate]. */
    private val guestToolUpdateLock = Any()

    /** The guest process of the running tool update, if any. */
    private var guestToolUpdateProcess: Process? = null

    /** Set by [stopGuestToolUpdate]: the running update starts nothing more. */
    @Volatile
    private var guestToolUpdateStopped = false

    private val guestToolUpdateRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Installs into an existing environment the tools this app version expects and an older one did
     * not install (fd, universal-ctags, tgrep, uv, ast-grep, or any newer required package): see
     * [GuestToolUpdate]. Meant for app start, in the background.
     *
     * Cheap when nothing is missing: a few file reads, no guest process. When something is, the
     * install runs in the live environment, one environment at a time, without the runtime lock, so
     * agents and terminals keep working meanwhile. It is skipped while [allowDownload] says no (a
     * metered network) and tried again on a later start; an attempt that leaves something missing
     * waits a day, or until the app is updated. [stopGuestToolUpdate] ends it before anything
     * replaces the environment.
     */
    fun installMissingGuestTools(allowDownload: () -> Boolean = { true }) {
        if (!guestToolUpdateRunning.compareAndSet(false, true)) return
        try {
            guestToolUpdateStopped = false
            val metadata = installedMetadata() ?: return
            val active = File(runtimeDirectory, "environment")
            val attempts = GuestToolUpdate.Attempts(File(runtimeDirectory, GUEST_TOOL_UPDATE_FILE))
            val environments =
                listOfNotNull(
                    GuestToolUpdate.Flavor.ALPINE to File(active, "rootfs"),
                    (GuestToolUpdate.Flavor.DEBIAN to File(active, "antigravity-rootfs")).takeIf { metadata.has(LocalAgent.ANTIGRAVITY) },
                )
            for ((flavor, rootfs) in environments) {
                if (guestToolUpdateStopped || !updateGuestTools(flavor, rootfs, attempts, allowDownload)) break
            }
        } finally {
            guestToolUpdateRunning.set(false)
        }
    }

    /**
     * Brings one environment's guest tools up to date, as [installMissingGuestTools] describes.
     * Returns false when the rest should be skipped too, because the bundled commands that run the
     * guest are not available.
     */
    private fun updateGuestTools(
        flavor: GuestToolUpdate.Flavor,
        rootfs: File,
        attempts: GuestToolUpdate.Attempts,
        allowDownload: () -> Boolean,
    ): Boolean {
        val missing = claimGuestToolUpdate(flavor, rootfs, attempts, allowDownload) ?: return true
        val suite = runCatching { EmbeddedCommandSuite(context, runtimeDirectory, abi).ensureInstalled() }.getOrNull() ?: return false
        val log = File(runtimeDirectory, "logs/guest-tool-update-${flavor.name.lowercase()}.log")
        val script = GuestToolUpdate.script(flavor, missing)
        runCatching {
            when (flavor) {
                GuestToolUpdate.Flavor.ALPINE -> runAlpineToolUpdate(rootfs, suite, script, log)
                GuestToolUpdate.Flavor.DEBIAN ->
                    DebianRootfsInstaller(runtimeDirectory, abi, downloader, httpClient, suite)
                        .runToolUpdate(
                            rootfs,
                            script,
                            log,
                            isActive = { !guestToolUpdateStopped },
                            onStarted = ::trackGuestToolUpdate,
                        )
            }
        }
        synchronized(guestToolUpdateLock) { guestToolUpdateProcess = null }
        // A stopped update did not fail, so the next start may try again at once.
        if (guestToolUpdateStopped || GuestToolUpdate.missing(rootfs, flavor, abi)?.isEmpty == true) attempts.clear(flavor)
        return true
    }

    /**
     * What [rootfs] still lacks, when an update for it is due now; the attempt is then recorded
     * first, so an app killed mid-install does not start again on the next launch. Null when
     * nothing is missing, the record can't be read, the last attempt is too recent or [allowDownload]
     * says no.
     */
    private fun claimGuestToolUpdate(
        flavor: GuestToolUpdate.Flavor,
        rootfs: File,
        attempts: GuestToolUpdate.Attempts,
        allowDownload: () -> Boolean,
    ): GuestToolUpdate.Missing? {
        val missing = if (rootfs.isDirectory) GuestToolUpdate.missing(rootfs, flavor, abi) else null
        val signature = missing?.let { "${BuildConfig.VERSION_CODE}|${it.describe()}" }
        val now = System.currentTimeMillis()
        return when {
            missing == null || signature == null -> null
            missing.isEmpty -> {
                attempts.clear(flavor)
                null
            }
            !attempts.due(flavor, signature, now) || !allowDownload() -> null
            else -> {
                attempts.record(flavor, signature, now)
                missing
            }
        }
    }

    private fun runAlpineToolUpdate(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        script: String,
        log: File,
    ) {
        val process = startGuestScript(rootfs, suite, script, log, showLog = false)
        trackGuestToolUpdate(process)
        if (!process.waitFor(GuestToolUpdate.TIMEOUT_MINUTES, java.util.concurrent.TimeUnit.MINUTES)) {
            // Only this tree: killManagedProcessTrees would also end the user's agents and terminals.
            endProcessTree(process)
            process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    /** Remembers the update's [process], or ends it at once when [stopGuestToolUpdate] came first. */
    private fun trackGuestToolUpdate(process: Process) {
        synchronized(guestToolUpdateLock) {
            if (guestToolUpdateStopped) endProcessTree(process) else guestToolUpdateProcess = process
        }
    }

    /**
     * Ends a running [installMissingGuestTools] and waits for its guest processes, so nothing writes
     * into an environment that is about to be swapped out, removed or changed by another install. A
     * later start tries again.
     */
    internal fun stopGuestToolUpdate() {
        val process =
            synchronized(guestToolUpdateLock) {
                guestToolUpdateStopped = true
                guestToolUpdateProcess.also { guestToolUpdateProcess = null }
            } ?: return
        endProcessTree(process)
        process.waitFor(GUEST_TOOL_UPDATE_STOP_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Installs the Claude Code PermissionRequest hook into an Alpine rootfs. */
    fun provisionClaudePermissionHook(rootfs: File = File(runtimeDirectory, "environment/rootfs")) {
        if (!rootfs.isDirectory) return
        runCatching {
            val script =
                context.assets.open("scripts/and-code-claude-permission-hook.sh").bufferedReader().use { it.readText() }
            ClaudePermissionHooks.installInto(rootfs, script)
        }
    }

    /** Registers every built-in guest MCP server with every agent in [rootfs]. */
    private fun provisionBuiltInMcps(rootfs: File) {
        BUILT_IN_MCPS.forEach { provisionBuiltInMcp(rootfs, it.name, it.bin, it.timeoutMillis) }
    }

    /**
     * Registers a built-in guest MCP server with every agent (OpenCode, Claude Code, Antigravity)
     * so they all expose the same tools. User-added servers are kept.
     */
    private fun provisionBuiltInMcp(
        rootfs: File,
        name: String,
        bin: String,
        timeoutMillis: Int,
    ) {
        mergeGuestJsonConfig(rootfs, "root/.config/opencode/opencode.json") { root ->
            val mcp = root.optJSONObject("mcp") ?: JSONObject()
            mcp.put(name, builtInMcpEntry("opencode", name, bin, timeoutMillis))
            root.put("mcp", mcp)
        }
        mergeGuestJsonConfig(rootfs, "root/.claude.json") { root ->
            val servers = root.optJSONObject("mcpServers") ?: JSONObject()
            servers.put(name, builtInMcpEntry("claude", name, bin, timeoutMillis))
            root.put("mcpServers", servers)
        }
        mergeGuestJsonConfig(rootfs, "root/.gemini/config/mcp_config.json") { root ->
            val servers = root.optJSONObject("mcpServers") ?: JSONObject()
            servers.put(name, builtInMcpEntry("antigravity", name, bin, timeoutMillis))
            root.put("mcpServers", servers)
        }
    }

    private fun installAndroidHelperScripts(rootfs: File) {
        GuestFiles.delete(rootfs, "usr/local/bin/android-ui")
        listOf(
            "android-vision.sh" to "android-vision",
            "android-screenshot.sh" to "android-screenshot",
            "android-instrument.sh" to "android-instrument",
            "android-app.sh" to "android-app",
            "android-build-setup.sh" to "android-build-setup",
            // Imported by the run, Android, schedule and settings servers and by andcode-run.
            "andcode_bridge.py" to "andcode_bridge.py",
            "andcode-browser-mcp.py" to "andcode-browser-mcp.py",
            "andcode-schedule-mcp.py" to "andcode-schedule-mcp.py",
            "andcode-run.py" to "andcode-run",
            "andcode-settings-mcp.py" to "andcode-settings-mcp.py",
            "andcode-android-mcp.py" to "andcode-android-mcp.py",
            "andcode-files-mcp.py" to "andcode-files-mcp.py",
            "andcode-files-graph.py" to "andcode-files-graph.py",
            "andcode-files-read.py" to "andcode-files-read.py",
            "andcode-files-git.py" to "andcode-files-git.py",
            "andcode-files-tests.py" to "andcode-files-tests.py",
            "andcode-files-edit.py" to "andcode-files-edit.py",
            "andcode-files-profile.py" to "andcode-files-profile.py",
            "andcode-files-lsp.py" to "andcode-files-lsp.py",
            "andcode-files-grep.py" to "andcode-files-grep.py",
            "andcode-files-syntax.py" to "andcode-files-syntax.py",
            "andcode-files-access.py" to "andcode-files-access.py",
            "andcode-chat-mcp.py" to "andcode-chat-mcp.py",
            "andcode-sessions-mcp.py" to "andcode-sessions-mcp.py",
            "andcode-checkpoint-mcp.py" to "andcode-checkpoint-mcp.py",
            "andcode-deps-mcp.py" to "andcode-deps-mcp.py",
            "andcode-run-mcp.py" to "andcode-run-mcp.py",
            "andcode-mcp-lazy.sh" to "andcode-mcp-lazy",
            "andcode-watch-mcp.py" to "andcode-watch-mcp.py",
        ).forEach {
                (assetName, scriptName) ->
            context.assets.open("scripts/$assetName").use { input -> replaceGuestScript(rootfs, "usr/local/bin/$scriptName", input) }
        }
        deleteCompiledGuestScripts(rootfs)
    }

    private fun copyCaCertificates(
        alpineRootfs: File,
        debianRootfs: File,
    ) {
        val bundle = runCatching { GuestFiles.readBytes(alpineRootfs, CA_BUNDLE_PATH) }.getOrNull() ?: return
        GuestFiles.write(debianRootfs, CA_BUNDLE_PATH, bundle)
    }

    internal companion object {
        /** The rootfs folders whose guest scripts this process has refreshed (see refreshHelperScriptsOnce). */
        private val refreshedScriptRootfs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        private const val METADATA_FILE = "metadata.json"
        private const val GUEST_TOOL_UPDATE_FILE = "guest-tool-update"
        private const val GUEST_TOOL_UPDATE_STOP_SECONDS = 15L

        /** Starts a built-in MCP server on its first tool call (assets/scripts/andcode-mcp-lazy.sh). */
        internal const val LAZY_MCP_BIN = "/usr/local/bin/andcode-mcp-lazy"
        private const val CA_BUNDLE_PATH = "etc/ssl/certs/ca-certificates.crt"
        private const val BROWSER_MCP_NAME = "and-code-browser"
        private const val BROWSER_MCP_BIN = "/usr/local/bin/andcode-browser-mcp.py"

        // Above browser_handoff's own 110 s deadline (it blocks until the user finishes signing
        // in), so the server's timed-out reply reaches the agent before the client kills the call.
        internal const val BROWSER_MCP_TIMEOUT_MILLIS = 120000
        private const val SCHEDULE_MCP_NAME = "and-code-schedule"
        private const val SCHEDULE_MCP_BIN = "/usr/local/bin/andcode-schedule-mcp.py"
        internal const val SCHEDULE_MCP_TIMEOUT_MILLIS = 120000
        private const val SETTINGS_MCP_NAME = "and-code-settings"
        private const val SETTINGS_MCP_BIN = "/usr/local/bin/andcode-settings-mcp.py"
        internal const val SETTINGS_MCP_TIMEOUT_MILLIS = 120000
        private const val ANDROID_MCP_NAME = "and-code-android"
        private const val ANDROID_MCP_BIN = "/usr/local/bin/andcode-android-mcp.py"

        // Above android_adb_run_tests's own 990 s deadline (up to 900 s test run + 90 s bridge
        // margin), so long instrumentation runs return their summary instead of hitting the client
        // timeout. Every other Android tool self-limits in the guest script (90 s, or 115 s for the
        // app startup and database tools).
        internal const val ANDROID_MCP_TIMEOUT_MILLIS = 1_020_000

        // Internal: a Codex side question's fork keeps only this server's read-only tools (CodexSideQuestions).
        internal const val FILES_MCP_NAME = "and-code-files"
        internal const val FILES_MCP_BIN = "/usr/local/bin/andcode-files-mcp.py"

        // Above the server's own 90 s limit on a search, so a slow one reports instead of being killed.
        internal const val FILES_MCP_TIMEOUT_MILLIS = 120000
        private const val DEPS_MCP_NAME = "and-code-deps"
        private const val DEPS_MCP_BIN = "/usr/local/bin/andcode-deps-mcp.py"

        // A lookup makes up to a few 20 s registry requests, run side by side.
        private const val DEPS_MCP_TIMEOUT_MILLIS = 120000

        // The agent's mid-turn message to the user (AgentMessages). The server only acknowledges the
        // call, so it answers at once; the app reads the message from the agent's own event stream.
        internal const val CHAT_MCP_NAME = "and-code-chat"
        internal const val CHAT_MCP_BIN = "/usr/local/bin/andcode-chat-mcp.py"
        internal const val CHAT_MCP_TIMEOUT_MILLIS = 30000

        // Agents reaching the user's other chats (feature/agentchat).
        internal const val SESSIONS_MCP_NAME = "and-code-sessions"
        internal const val SESSIONS_MCP_BIN = "/usr/local/bin/andcode-sessions-mcp.py"

        // Above the server's own 75 s limit on a call, so one that waits says what is pending
        // instead of being killed.
        internal const val SESSIONS_MCP_TIMEOUT_MILLIS = 120000

        private const val CHECKPOINT_MCP_NAME = "and-code-checkpoints"
        private const val CHECKPOINT_MCP_BIN = "/usr/local/bin/andcode-checkpoint-mcp.py"

        // A restore waits for another agent's call, saves, checks out and, if cut short, puts the
        // files back, each step under its own limit: usually well inside this, so the answer and its
        // undo id arrive first.
        private const val CHECKPOINT_MCP_TIMEOUT_MILLIS = 360000

        internal const val RUN_MCP_NAME = "and-code-run"
        internal const val RUN_MCP_BIN = "/usr/local/bin/andcode-run-mcp.py"

        // Above the server's own 100 s limit on a readiness or log wait, so it answers before the client gives up.
        internal const val RUN_MCP_TIMEOUT_MILLIS = 120000

        internal const val WATCH_MCP_NAME = "and-code-watch"
        internal const val WATCH_MCP_BIN = "/usr/local/bin/andcode-watch-mcp.py"

        // watch_wait blocks for at most 50 s and each bridge call for at most 30 s.
        internal const val WATCH_MCP_TIMEOUT_MILLIS = 120000

        /**
         * Every built-in server, in the order they are registered. The installer writes them into the
         * configuration of OpenCode, Claude Code and Antigravity; Codex gets the same list as
         * command-line overrides ([CodexMcp.BUILT_IN_OVERRIDES]), so every agent has the same tools.
         */
        internal val BUILT_IN_MCPS: List<BuiltInMcp> =
            listOf(
                BuiltInMcp(BROWSER_MCP_NAME, BROWSER_MCP_BIN, BROWSER_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(SCHEDULE_MCP_NAME, SCHEDULE_MCP_BIN, SCHEDULE_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(SETTINGS_MCP_NAME, SETTINGS_MCP_BIN, SETTINGS_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(ANDROID_MCP_NAME, ANDROID_MCP_BIN, ANDROID_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(FILES_MCP_NAME, FILES_MCP_BIN, FILES_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(CHAT_MCP_NAME, CHAT_MCP_BIN, CHAT_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(SESSIONS_MCP_NAME, SESSIONS_MCP_BIN, SESSIONS_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(CHECKPOINT_MCP_NAME, CHECKPOINT_MCP_BIN, CHECKPOINT_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(DEPS_MCP_NAME, DEPS_MCP_BIN, DEPS_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(RUN_MCP_NAME, RUN_MCP_BIN, RUN_MCP_TIMEOUT_MILLIS),
                BuiltInMcp(WATCH_MCP_NAME, WATCH_MCP_BIN, WATCH_MCP_TIMEOUT_MILLIS),
            )

        /** Required by OpenCode and AndCode's built-in Git, MCP, and Android-device features. */
        val REQUIRED_RUNTIME_PACKAGES =
            listOf(
                "bash",
                "git",
                "curl",
                "wget",
                "jq",
                "openssh-client",
                "ripgrep",
                // fd and universal-ctags back the and-code-files MCP server's file finding and symbol tools.
                "fd",
                "ctags",
                "ca-certificates",
                "libstdc++",
                "android-tools",
                "python3",
                "py3-pillow",
            )

        /** Project-specific compilers, language SDKs, editors, and convenience utilities. */
        val OPTIONAL_DEVELOPMENT_PACKAGES =
            listOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "github-cli",
                "openjdk17",
                "gradle",
                "py3-pip",
                "nodejs",
                "npm",
                "make",
                "cmake",
                "gcc",
                "g++",
                "musl-dev",
                "pkgconf",
                "patch",
                "zip",
                "unzip",
                "sqlite",
                "go",
                "gcompat",
                "util-linux",
            )
    }
}

/** A built-in guest MCP server: its name in every agent's configuration, its script and its tool timeout. */
internal data class BuiltInMcp(
    val name: String,
    val bin: String,
    val timeoutMillis: Int,
)

/**
 * Whether a rebuilt Debian (Antigravity) rootfs gets the full toolchain: only when asked for, or
 * when the current one already has it so a reinstall does not shrink it.
 */
internal fun openCodeArchiveName(
    version: String,
    abi: String,
): String = "opencode-$version-$abi.tar.gz"

/**
 * Deletes the Alpine and OpenCode install archives in [cache] whose names are not in [keep],
 * i.e. those downloaded for an earlier pin. Other cache entries (the Debian rootfs, package
 * caches, update downloads) are left alone. Returns how many files were deleted.
 */
internal fun pruneStaleRuntimeArchives(
    cache: File,
    keep: Set<String>,
): Int =
    cache.listFiles().orEmpty().count { file ->
        file.isFile && isVersionedRuntimeArchive(file.name) && file.name !in keep && file.delete()
    }

private fun isVersionedRuntimeArchive(name: String): Boolean =
    name.endsWith(".tar.gz") &&
        (name.startsWith("alpine-") || (name.startsWith("opencode-") && !name.startsWith("opencode-update-")))

internal fun includeFullDebianDevelopmentTools(
    requested: Boolean,
    existing: LocalRuntimeMetadata?,
): Boolean = requested || existing?.fullDebianDevelopmentToolsInstalled == true

/**
 * Initializes the base directories and guest configuration files for a fresh Alpine [rootfs],
 * ensuring `/tmp` has mode [GUEST_TMP_DIR_MODE] (`01777`, with the sticky bit set).
 */
internal fun configureBaseRootfsLayout(
    rootfs: File,
    chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    File(rootfs, "root").mkdirs()
    ensureGuestTmpDirectory(rootfs, chmod)
    File(rootfs, "workspace").mkdirs()
    File(rootfs, "etc/resolv.conf").apply {
        parentFile?.mkdirs()
        writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
    }
    File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
    File(rootfs, LOGIN_PROFILE).apply {
        parentFile?.mkdirs()
        writeText(
            "export HOME=/root\n" +
                "export TMPDIR=/tmp\n" +
                "export PATH=$GUEST_AGENT_PATH\n" +
                "export JAVA_HOME=/usr/lib/jvm/java-17-openjdk\n" +
                "export OPENCODE_CONFIG_DIR=/root/.config/opencode\n" +
                GUEST_TOOL_FOLDERS.entries.joinToString("") { "${guestExport(it.key, it.value)}\n" },
        )
    }
    File(rootfs, "root/.config/opencode").mkdirs()
    File(rootfs, "root/.local/share/opencode").mkdirs()
}
