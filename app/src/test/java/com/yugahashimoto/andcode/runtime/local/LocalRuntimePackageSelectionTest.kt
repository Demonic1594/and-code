package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class LocalRuntimePackageSelectionTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `Alpine default excludes heavy development packages`() {
        assertTrue(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("git", "android-tools", "python3")))
        assertFalse(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.any { it in listOf("openjdk17", "gradle", "nodejs", "gcc", "go") })
        assertTrue(LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.containsAll(listOf("openjdk17", "gradle", "nodejs", "gcc", "go")))
        assertTrue(
            LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES
                .intersect(LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.toSet())
                .isEmpty(),
        )
    }

    @Test
    fun `both runtimes ship the programs the files MCP server uses`() {
        assertTrue(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("ripgrep", "fd", "ctags")))
        assertTrue(DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("ripgrep", "fd-find", "universal-ctags")))
    }

    @Test
    fun `ast-grep comes from npm with the development toolchain and never fails the install`() {
        assertEquals("", GuestSearchTools.astGrepStep(LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES))
        assertEquals("", GuestSearchTools.astGrepStep(DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES))
        val step = GuestSearchTools.astGrepStep(LocalRuntimeInstaller.OPTIONAL_DEVELOPMENT_PACKAGES)
        assertEquals(
            " && { timeout 300 npm install -g --no-fund --no-audit @ast-grep/cli@0.51.3 >/dev/null 2>&1 || true; }",
            step,
        )
        assertEquals(step, GuestSearchTools.astGrepStep(DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES))
    }

    @Test
    fun `tgrep comes from a pinned upstream release, checked against its digest for both phone and emulator`() {
        val step = GuestSearchTools.tgrepStep()
        assertEquals("v1.3.0", GuestSearchTools.TGREP_VERSION)
        assertEquals(setOf("aarch64", "x86_64"), GuestSearchTools.TGREP_SHA256.keys)
        GuestSearchTools.TGREP_SHA256.forEach { (arch, sha) ->
            assertTrue(step, step.contains("$arch) s=$sha;;"))
        }
        assertTrue(
            step,
            step.contains("https://github.com/microsoft/tgrep/releases/download/v1.3.0/tgrep-v1.3.0-\$a-unknown-linux-musl.tar.gz"),
        )
        assertTrue(step, step.contains("sha256sum -c -"))
        assertTrue(step, step.startsWith(" && {") && step.endsWith("true; }"))
    }

    @Test
    fun `the tgrep step never fails the install and installs nothing it could not verify`() {
        assumeTrue("needs sh", File("/bin/sh").canExecute())
        // An unknown machine downloads nothing; a failed download and a file with the wrong digest install nothing.
        listOf("mips" to "exit 0", "aarch64" to "exit 22", "aarch64" to "printf junk > \"${'$'}3\"").forEach { (arch, curl) ->
            val stubs = folder.newFolder()
            val log = File(stubs, "calls.log")

            fun stub(
                name: String,
                body: String,
            ) = File(stubs, name).apply {
                writeText("#!/bin/sh\necho $name >> '${log.path}'\n$body\n")
                setExecutable(true)
            }
            stub("uname", "echo $arch")
            stub("curl", curl)
            stub("install", "exit 0")
            val process =
                ProcessBuilder("/bin/sh", "-c", "true" + GuestSearchTools.tgrepStep())
                    .apply { environment()["PATH"] = "${stubs.path}:/usr/bin:/bin" }
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue(output, process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(output, 0, process.exitValue())
            val calls = if (log.exists()) log.readLines() else emptyList()
            assertFalse("$arch / $curl: $calls", "install" in calls)
            assertEquals("$arch / $curl: $calls", arch != "mips", "curl" in calls)
        }
    }

    @Test
    fun `Debian default excludes heavy development packages`() {
        assertTrue(DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.containsAll(listOf("git", "adb", "python3")))
        assertFalse(
            DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.any {
                it in listOf("openjdk-17-jdk-headless", "gradle", "nodejs", "gcc", "golang-go")
            },
        )
        assertTrue(
            DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.containsAll(
                listOf("openjdk-17-jdk-headless", "gradle", "nodejs", "gcc", "golang-go"),
            ),
        )
        assertTrue(
            DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES
                .intersect(DebianRootfsInstaller.OPTIONAL_DEVELOPMENT_PACKAGES.toSet())
                .isEmpty(),
        )
    }
}
