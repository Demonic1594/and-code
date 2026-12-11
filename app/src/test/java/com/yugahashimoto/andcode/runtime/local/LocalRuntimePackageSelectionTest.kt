package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuntimePackageSelectionTest {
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
