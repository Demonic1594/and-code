package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.LocalAgent
import com.yugahashimoto.andcode.runtime.LocalRuntimeStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class LocalRuntimeManagerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * The selected preset has to be on disk before the OpenCode server is launched: the collector
     * that keeps it in step afterwards only runs once [LocalRuntimeStatus.Ready] is published, so a
     * caller that awaits `start()` and sends immediately would otherwise beat it - and a freshly
     * installed guest filesystem has no file there at all.
     *
     * `portProbe` answers true so nothing is actually exec'd; what this pins is that the write
     * happens on the start path, ahead of the launch branch, rather than only from the collector.
     * The file-level behaviour is covered by [OpenCodeSystemPromptTest].
     */
    @Test
    fun `starting an installed runtime writes the selected prompt`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processAlive = { true },
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root, { true }),
                    systemPrompt = { "Focus on debugging." },
                )

            val ready = manager.startInstalled(installedRuntime(rootfs))

            assertEquals("Focus on debugging.", File(rootfs, OPENCODE_SYSTEM_PROMPT_PATH).readText())
            assertEquals(4096, ready.port)
        }

    /** No preset selected has to clear the file, not leave the last one in place. */
    @Test
    fun `starting with no preset selected leaves no prompt file`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-none")
            val stale = File(rootfs, OPENCODE_SYSTEM_PROMPT_PATH)
            stale.parentFile?.mkdirs()
            stale.writeText("Be creative.")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processAlive = { true },
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root, { true }),
                    systemPrompt = { null },
                )

            manager.startInstalled(installedRuntime(rootfs))

            assertTrue(!stale.exists())
        }

    private fun installedRuntime(rootfs: File): LocalRuntimeInstaller.InstalledRuntime =
        LocalRuntimeInstaller.InstalledRuntime(
            metadata = LocalRuntimeMetadata(version = "1.17.20", port = 4096, installedAt = 123),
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
            openCode = null,
        )

    @Test
    fun `arm64 without metadata is not installed`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.NotInstalled, manager.status())
    }

    @Test
    fun `unsupported abi is reported`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "armeabi-v7a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.UnsupportedAbi("armeabi-v7a"), manager.status())
    }

    @Test
    fun `corrupt metadata is broken`() {
        temporaryFolder.newFile("metadata.json").writeText("not-json")
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertTrue(manager.status() is LocalRuntimeStatus.Broken)
    }

    @Test
    fun `a server of ours left from an earlier app process answering is ready`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { port -> port == 4096 },
                processLauncher = launcherWithResidualServerOn(4096),
            )

        assertEquals(LocalRuntimeStatus.Ready("1.17.20", 4096), manager.status())
    }

    @Test
    fun `another app's server answering on our port is not ours running`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { port -> port == 4096 },
                processLauncher =
                    LocalRuntimeProcessLauncher(
                        temporaryFolder.root,
                        { true },
                        procRoot = temporaryFolder.newFolder("proc-empty"),
                    ),
            )

        assertEquals(LocalRuntimeStatus.Stopped("1.17.20", 4096), manager.status())
    }

    @Test
    fun `a start moves to a free port when another app's server holds ours`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-foreign")
            var launched: LocalRuntimeInstaller.InstalledRuntime? = null
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { port -> port == 4096 },
                    freePort = { 45123 },
                    processLauncher =
                        LocalRuntimeProcessLauncher(
                            temporaryFolder.root,
                            { false },
                            procRoot = temporaryFolder.newFolder("proc-none"),
                            beforeStart = { runtime ->
                                launched = runtime
                                // Stops before a real process is started; the port it was given is what counts.
                                error("not launched in a unit test")
                            },
                        ),
                )

            runCatching { manager.startInstalled(installedRuntime(rootfs)) }

            assertEquals(45123, launched?.metadata?.port)
            val saved = Json.decodeFromString<LocalRuntimeMetadata>(File(temporaryFolder.root, "metadata.json").readText())
            assertEquals(45123, saved.port)
            assertEquals("1.17.20", saved.version)
            assertEquals(45123, manager.installedPort())
        }

    @Test
    fun `a start keeps the port when our own process holds it`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-ours")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { true },
                    processAlive = { true },
                    freePort = { error("no new port is needed") },
                    processLauncher = LocalRuntimeProcessLauncher(temporaryFolder.root, { true }),
                )

            assertEquals(4096, manager.startInstalled(installedRuntime(rootfs)).port)
            assertFalse(File(temporaryFolder.root, "metadata.json").exists())
        }

    @Test
    fun `a start keeps the port when a leftover server of ours holds it`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-residual")
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { port -> port == 4096 },
                    freePort = { error("no new port is needed") },
                    processLauncher = launcherWithResidualServerOn(4096),
                )

            assertEquals(4096, manager.startInstalled(installedRuntime(rootfs)).port)
            assertFalse(File(temporaryFolder.root, "metadata.json").exists())
        }

    @Test
    fun `a start keeps the port when it is free`() =
        runBlocking {
            val rootfs = temporaryFolder.newFolder("rootfs-free")
            var launched: LocalRuntimeInstaller.InstalledRuntime? = null
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { false },
                    freePort = { error("no new port is needed") },
                    processLauncher =
                        LocalRuntimeProcessLauncher(
                            temporaryFolder.root,
                            { false },
                            procRoot = temporaryFolder.newFolder("proc-free"),
                            beforeStart = { runtime ->
                                launched = runtime
                                error("not launched in a unit test")
                            },
                        ),
                )

            runCatching { manager.startInstalled(installedRuntime(rootfs)) }

            assertEquals(4096, launched?.metadata?.port)
            assertFalse(File(temporaryFolder.root, "metadata.json").exists())
        }

    @Test
    fun `ensure running does not call another app's server ready`() =
        runBlocking {
            createRuntimeFiles()
            temporaryFolder.newFile("metadata.json").writeText(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = { port -> port == 4096 },
                    processLauncher =
                        LocalRuntimeProcessLauncher(
                            temporaryFolder.root,
                            { true },
                            procRoot = temporaryFolder.newFolder("proc-ensure"),
                        ),
                )

            // No installer is wired in here, so the start it falls through to fails; before, the
            // foreign server's answer was taken for ours and reported Ready.
            assertFalse(manager.ensureRunning().isSuccess)
        }

    /** A launcher whose /proc shows an `opencode serve` of this runtime on [port], left by an earlier app process. */
    private fun launcherWithResidualServerOn(port: Int): LocalRuntimeProcessLauncher {
        val procRoot = temporaryFolder.newFolder("proc-residual-$port")
        File(procRoot, "100/cmdline").apply {
            parentFile.mkdirs()
            writeText(
                listOf(
                    EmbeddedCommandSuite.PROOT_LIBRARY_NAME,
                    "-r",
                    File(temporaryFolder.root, "environment/rootfs").path,
                    "/usr/local/bin/opencode",
                    "serve",
                    "--hostname",
                    "127.0.0.1",
                    "--port",
                    port.toString(),
                ).joinToString("\u0000", postfix = "\u0000"),
            )
        }
        return LocalRuntimeProcessLauncher(temporaryFolder.root, { true }, procRoot = procRoot)
    }

    @Test
    fun `a running process that missed the probe stays ready`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
                processAlive = { true },
            )

        // The probe misses when the device is loaded — a Claude Code turn is enough. Calling that a
        // dead server had the watchdog restart a healthy OpenCode, which is what looked like a crash.
        assertEquals(LocalRuntimeStatus.Ready("1.17.20", 4096), manager.status())
    }

    @Test
    fun `metadata without a listening server is stopped`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertEquals(LocalRuntimeStatus.Stopped("1.17.20", 4096), manager.status())
    }

    /** A start that begins while a status check probes must not be overwritten by that check. */
    @Test
    fun `a status check does not hide a start that began while it probed`() =
        runBlocking {
            createRuntimeFiles()
            temporaryFolder.newFile("metadata.json").writeText(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )
            val rootfs = temporaryFolder.newFolder("rootfs")
            val probes = AtomicInteger()
            val statusProbing = CountDownLatch(1)
            val releaseStatus = CountDownLatch(1)
            val startProbing = CountDownLatch(1)
            val releaseStart = CountDownLatch(1)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    portProbe = {
                        when (probes.incrementAndGet()) {
                            // 1 is the constructor's own check.
                            2 -> {
                                statusProbing.countDown()
                                releaseStatus.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                false
                            }
                            3 -> {
                                startProbing.countDown()
                                releaseStart.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                true
                            }
                            else -> true
                        }
                    },
                    processLauncher = launcherWithResidualServerOn(4096),
                )
            var checked: LocalRuntimeStatus? = null
            val check = thread { checked = manager.status() }
            assertTrue(statusProbing.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val start = async(Dispatchers.IO) { manager.startInstalled(installedRuntime(rootfs)) }
            assertTrue(startProbing.await(WAIT_SECONDS, TimeUnit.SECONDS))

            releaseStatus.countDown()
            check.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))

            assertEquals(LocalRuntimeStatus.Starting("1.17.20", 4096), checked)
            assertEquals(LocalRuntimeStatus.Starting("1.17.20", 4096), manager.state.value)
            releaseStart.countDown()
            assertEquals(4096, withTimeout(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) { start.await() }.port)
        }

    @Test
    fun `local server password is generated for an installed runtime`() {
        createRuntimeFiles()
        temporaryFolder.newFile("metadata.json").writeText(
            """{"version":"1.17.20","port":4096,"installedAt":123}""",
        )
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        val password = manager.localServerPassword()

        assertTrue(!password.isNullOrEmpty())
        assertEquals(password, LocalServerAuth.password(temporaryFolder.root))
        assertEquals(password, File(temporaryFolder.root, "server-password").readText().trim())
    }

    @Test
    fun `local server password is absent without installed metadata`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        assertNull(manager.localServerPassword())
    }

    @Test
    fun `legacy metadata defaults to the full development toolchain`() {
        val metadata =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertTrue(metadata.hasFullDevelopmentTools())
    }

    @Test
    fun `a runtime from before the language servers were installable has none`() {
        val legacy =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123}""",
            )

        assertFalse(legacy.languageServersInstalled)
        assertFalse(reinstallInstallOptions(legacy).installLanguageServers)

        val installed =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123,"languageServersInstalled":true}""",
            )
        assertTrue(installed.languageServersInstalled)
        assertTrue(reinstallInstallOptions(installed).installLanguageServers)
    }

    @Test
    fun `a failed language server install is reported as that operation, and only a later install clears it`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )

        // A rebuild that went well has nothing to take back.
        manager.reportLanguageServersInstall(null)
        assertNull(manager.lastOperation.value)

        manager.reportLanguageServersInstall(IllegalStateException("download refused"))
        val report = manager.lastOperation.value
        assertEquals(LocalRuntimeOperationResult.Failed("language-servers-install", "download refused"), report)

        // The next rebuild succeeded: the report goes, and nothing is put in its place.
        manager.reportLanguageServersInstall(null)
        assertNull(manager.lastOperation.value)
    }

    @Test
    fun `the language servers are offered for a runtime with an agent that can use them`() {
        val manager =
            LocalRuntimeManager(
                runtimeDirectory = temporaryFolder.root,
                abi = "arm64-v8a",
                portProbe = { false },
            )
        assertFalse("nothing installed", manager.sharedSandboxAgentInstalled())

        val metadata = temporaryFolder.newFile("metadata.json")
        // No agents recorded: the runtime of before they were selectable, which is OpenCode's.
        metadata.writeText("""{"version":"1","port":4096,"installedAt":1}""")
        assertTrue(manager.sharedSandboxAgentInstalled())
        metadata.writeText("""{"version":"1","port":4096,"installedAt":1,"components":["antigravity"]}""")
        assertFalse("Antigravity alone runs in the Debian environment", manager.sharedSandboxAgentInstalled())
        metadata.writeText("""{"version":"1","port":4096,"installedAt":1,"components":["antigravity","claude-code"]}""")
        assertTrue(manager.sharedSandboxAgentInstalled())
    }

    @Test
    fun `legacy Antigravity runtime still offers the Debian toolchain`() {
        val metadata =
            Json.decodeFromString<LocalRuntimeMetadata>(
                """{"version":"1.17.20","port":4096,"installedAt":123,"components":["opencode","antigravity"]}""",
            )

        assertTrue(metadata.fullDevelopmentToolsInstalled)
        assertFalse(metadata.hasFullDevelopmentTools())
        assertTrue(metadata.copy(fullDebianDevelopmentToolsInstalled = true).hasFullDevelopmentTools())
        assertTrue(metadata.without(LocalAgent.ANTIGRAVITY).hasFullDevelopmentTools())
    }

    @Test
    fun `delete runtime removes every managed file and returns not installed`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("managed-runtime")
            runtime.resolve("metadata.json").writeText(
                """{"version":"1.18.3","port":4097,"installedAt":123}""",
            )
            runtime.resolve("environment/rootfs/usr/local/bin/opencode").apply {
                parentFile.mkdirs()
                writeText("binary")
            }
            runtime.resolve("cache/archive.tar.gz").apply {
                parentFile.mkdirs()
                writeText("cache")
            }
            runtime.resolve("logs/opencode-local.log").apply {
                parentFile.mkdirs()
                writeText("log")
            }
            runtime.resolve("workspace/project/file.txt").apply {
                parentFile.mkdirs()
                writeText("workspace")
            }
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    portProbe = { false },
                )

            val result = manager.deleteRuntime()

            assertTrue(result.isSuccess)
            assertEquals(LocalRuntimeStatus.NotInstalled, result.getOrNull())
            assertTrue(!runtime.exists())
            assertEquals(LocalRuntimeStatus.NotInstalled, manager.status())
        }

    @Test
    fun `delete runtime keeps what a guest link points to`() =
        runBlocking {
            val runtime = temporaryFolder.newFolder("linked-runtime")
            val storage = temporaryFolder.newFolder("device-storage").apply { resolve("photo.jpg").writeText("photo") }
            val home = runtime.resolve("environment/rootfs/root").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(home.resolve("storage").toPath(), storage.toPath())
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = runtime,
                    abi = "arm64-v8a",
                    portProbe = { false },
                )

            val result = manager.deleteRuntime()

            assertTrue(result.isSuccess)
            assertTrue(!runtime.exists())
            assertEquals("photo", storage.resolve("photo.jpg").readText())
        }

    @Test
    fun `restart stops the runtime before starting it again`() =
        runBlocking {
            val events = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, port = 4097, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                events += "stop"
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                events += "start"
                                return LocalRuntimeStatus.Ready(metadata.version, metadata.port)
                            }
                        },
                )

            val result = manager.restart()

            assertTrue(result.isSuccess)
            assertEquals(listOf("stop", "start"), events)
            assertEquals(LocalRuntimeStatus.Ready(V2_TEST_VERSION, 4097), result.getOrNull())
        }

    @Test
    fun `restart returns failure and marks runtime broken when stop fails`() =
        runBlocking {
            var startCalls = 0
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata? = null

                            override suspend fun stop() {
                                error("stop boom")
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                startCalls++
                                error("should not start")
                            }
                        },
                )

            val result = manager.restart()

            assertTrue(result.isFailure)
            assertEquals(0, startCalls)
            assertEquals(LocalRuntimeStatus.Broken("stop boom"), manager.state.value)
        }

    @Test
    fun `restart runs on IO dispatcher and rethrows cancellation without marking broken`() =
        runBlocking {
            val callerThreadName = "test-caller-thread"
            val executor =
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, callerThreadName)
                }
            val callerDispatcher = executor.asCoroutineDispatcher()
            val observedThreads = mutableListOf<String>()
            val metadata = LocalRuntimeMetadata(version = V2_TEST_VERSION, port = 4097, installedAt = 123)
            val manager =
                LocalRuntimeManager(
                    runtimeDirectory = temporaryFolder.root,
                    abi = "arm64-v8a",
                    runtimeOperations =
                        object : LocalRuntimeOperations {
                            override fun currentMetadata(): LocalRuntimeMetadata = metadata

                            override suspend fun stop() {
                                observedThreads += Thread.currentThread().name
                            }

                            override suspend fun start(): LocalRuntimeStatus.Ready {
                                observedThreads += Thread.currentThread().name
                                throw CancellationException("cancelled")
                            }
                        },
                )

            try {
                val cancelled =
                    runCatching {
                        withContext(callerDispatcher) {
                            manager.restart()
                        }
                    }.exceptionOrNull()

                assertTrue(cancelled is CancellationException)
                assertEquals(2, observedThreads.size)
                observedThreads.forEach { threadName -> assertNotEquals(callerThreadName, threadName) }
                assertFalse(manager.state.value is LocalRuntimeStatus.Broken)
            } finally {
                executor.shutdownNow()
            }
        }

    private fun createRuntimeFiles() {
        val binary = temporaryFolder.root.resolve("environment/rootfs/usr/local/bin/opencode")
        binary.parentFile.mkdirs()
        binary.writeText("binary")
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val V2_TEST_VERSION = "2.4.6"
    }
}
