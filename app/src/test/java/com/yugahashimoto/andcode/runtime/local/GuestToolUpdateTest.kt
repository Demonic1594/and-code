package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.runtime.local.GuestToolUpdate.Flavor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class GuestToolUpdateTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Where the steps put uv: the program is the only record that a guest has it. */
    private val uv = "usr/local/bin/uv"

    /** The file, last in the archive, that says a guest's syntax trees unpacked whole. */
    private val syntaxTrees = GuestSearchTools.SYNTAX_TREES_HOME.trimStart('/') + "/" + GuestSearchTools.SYNTAX_TREES_MARKER

    private fun alpine(vararg world: String): File =
        folder.newFolder().apply {
            File(this, "etc/apk").mkdirs()
            File(this, "etc/apk/world").writeText(world.joinToString("\n", postfix = "\n"))
        }

    private fun debian(vararg lists: String): File =
        folder.newFolder().apply {
            val info = File(this, "var/lib/dpkg/info").apply { mkdirs() }
            lists.forEach { File(info, "$it.list").writeText("/.\n") }
        }

    private fun File.program(path: String) =
        File(this, path).apply {
            parentFile?.mkdirs()
            writeText("#!/bin/sh\n")
        }

    @Test
    fun `an Alpine environment set up before the files tools lacks exactly those`() {
        val olderRequired = LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES - listOf("fd", "ctags")
        val rootfs = alpine(*olderRequired.toTypedArray(), "alpine-baselayout")

        val missing = GuestToolUpdate.missing(rootfs, Flavor.ALPINE, "arm64-v8a")!!

        assertEquals(listOf("fd", "ctags"), missing.packages)
        assertTrue(missing.tgrep)
        // No npm, so no ast-grep: a new install without the development toolchain has none either.
        assertFalse(missing.astGrep)
        assertTrue("an environment set up before uv joined the install has none", missing.uv)
        assertTrue("nor one set up before the syntax trees joined", missing.syntaxTrees)
        assertEquals("ctags,fd,tgrep,uv,syntax-trees", missing.describe())
    }

    @Test
    fun `an up-to-date Alpine environment needs nothing and the check starts no guest`() {
        val rootfs = alpine(*LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.toTypedArray(), "npm")
        rootfs.program("usr/local/bin/tgrep")
        rootfs.program(uv)
        rootfs.program(syntaxTrees)
        // npm links its programs to an absolute guest path the host cannot resolve.
        File(rootfs, "usr/local/bin/ast-grep").toPath().let { Files.createSymbolicLink(it, File("/usr/local/lib/node_modules/x").toPath()) }

        assertTrue(GuestToolUpdate.missing(rootfs, Flavor.ALPINE, "arm64-v8a")!!.isEmpty)
    }

    @Test
    fun `ast-grep is missing only where npm is installed`() {
        val rootfs = alpine(*LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.toTypedArray(), "npm>=10", "py3-pip@main")
        rootfs.program("usr/local/bin/tgrep")
        rootfs.program(uv)
        rootfs.program(syntaxTrees)

        val missing = GuestToolUpdate.missing(rootfs, Flavor.ALPINE, "x86_64")!!

        assertEquals(emptyList<String>(), missing.packages)
        assertTrue(missing.astGrep)
        assertEquals("ast-grep", missing.describe())
    }

    @Test
    fun `world entries keep only the package name`() {
        val rootfs = alpine("fd>=9.0", "ctags~6", "git@edge", "  ", "jq<2", "curl=8.1-r0")
        assertEquals(setOf("fd", "ctags", "git", "jq", "curl"), GuestToolUpdate.alpineWorld(rootfs))
    }

    @Test
    fun `tgrep is not counted on an architecture it is not published for`() {
        val rootfs = alpine(*LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.toTypedArray())
        assertTrue(GuestToolUpdate.missing(rootfs, Flavor.ALPINE, "armeabi-v7a")!!.isEmpty)
    }

    @Test
    fun `uv is added to the command only when it is missing, from the build for that guest`() {
        Flavor.entries.forEach { flavor ->
            val withoutUv = GuestToolUpdate.script(flavor, GuestToolUpdate.Missing(emptyList(), astGrep = false, tgrep = false))
            assertFalse(withoutUv, withoutUv.contains("astral-sh"))

            val withUv = GuestToolUpdate.script(flavor, GuestToolUpdate.Missing(emptyList(), astGrep = false, tgrep = false, uv = true))
            assertTrue(withUv, withUv.endsWith(GuestSearchTools.uvStep(flavor)))
        }
    }

    @Test
    fun `an unreadable package record installs nothing`() {
        assertNull(GuestToolUpdate.missing(folder.newFolder(), Flavor.ALPINE, "arm64-v8a"))
        assertNull(GuestToolUpdate.missing(folder.newFolder(), Flavor.DEBIAN, "arm64-v8a"))
        // A guest that made the record a link to some other file is not read through it.
        val elsewhere = folder.newFile().apply { writeText("git\n") }
        val linked =
            folder.newFolder().apply {
                File(this, "etc/apk").mkdirs()
                Files.createSymbolicLink(File(this, "etc/apk/world").toPath(), elsewhere.toPath())
            }
        assertNull(GuestToolUpdate.missing(linked, Flavor.ALPINE, "arm64-v8a"))
        assertNull(GuestToolUpdate.missing(debian("git"), Flavor.DEBIAN, "riscv64"))
    }

    @Test
    fun `a Debian environment is read from dpkg's file lists, multi-arch names included`() {
        val required = GuestToolUpdate.requiredPackages(Flavor.DEBIAN)
        val older = required - listOf("fd-find", "universal-ctags", "python3-pil")
        val rootfs = debian(*older.toTypedArray(), "python3-pil:arm64")

        val missing = GuestToolUpdate.missing(rootfs, Flavor.DEBIAN, "arm64-v8a")!!

        assertEquals(listOf("fd-find", "universal-ctags"), missing.packages)
        assertTrue(missing.tgrep)
        assertTrue(missing.uv)
        assertTrue(missing.syntaxTrees)
        assertFalse("gh" in required)
    }

    @Test
    fun `the syntax trees are missing until the file that is last in their archive is there`() {
        Flavor.entries.forEach { flavor ->
            val rootfs = if (flavor == Flavor.ALPINE) alpine("git") else debian("git")
            assertTrue(requireNotNull(GuestToolUpdate.missing(rootfs, flavor, "arm64-v8a")).syntaxTrees)
            rootfs.program(syntaxTrees)
            assertFalse(requireNotNull(GuestToolUpdate.missing(rootfs, flavor, "arm64-v8a")).syntaxTrees)
            // Half an archive, without the file that ends it, is not taken for a whole one on any machine it is built for.
            assertEquals("syntax-trees-v2-musl-aarch64", GuestToolUpdate.syntaxTreesTarget(Flavor.ALPINE, "arm64-v8a"))
            assertEquals("syntax-trees-v2-gnu-x86_64", GuestToolUpdate.syntaxTreesTarget(Flavor.DEBIAN, "x86_64"))
            assertNull(GuestToolUpdate.syntaxTreesTarget(Flavor.ALPINE, "armeabi-v7a"))
        }
    }

    @Test
    fun `syntax trees of an earlier release are missing, so an environment that has them gets the ones pinned now`() {
        Flavor.entries.forEach { flavor ->
            val rootfs = if (flavor == Flavor.ALPINE) alpine("git") else debian("git")
            rootfs.program(GuestSearchTools.SYNTAX_TREES_HOME.trimStart('/') + "/tree-sitter-0.27.0+kotlin-1.1.0")
            assertTrue(requireNotNull(GuestToolUpdate.missing(rootfs, flavor, "arm64-v8a")).syntaxTrees)
        }
    }

    @Test
    fun `the syntax trees are added to the command only when they are missing, from the build for that guest`() {
        Flavor.entries.forEach { flavor ->
            val without = GuestToolUpdate.script(flavor, GuestToolUpdate.Missing(emptyList(), astGrep = false, tgrep = false, uv = true))
            assertFalse(without, without.contains("syntax-trees"))

            val with =
                GuestToolUpdate.script(
                    flavor,
                    GuestToolUpdate.Missing(emptyList(), astGrep = false, tgrep = false, uv = true, syntaxTrees = true),
                )
            assertTrue(with, with.endsWith(GuestSearchTools.syntaxStep(flavor)))
        }
    }

    @Test
    fun `the Alpine command installs only what is missing and refreshes the package index`() {
        val script = GuestToolUpdate.script(Flavor.ALPINE, GuestToolUpdate.Missing(listOf("fd", "ctags"), astGrep = false, tgrep = false))

        assertEquals(
            "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin && true" +
                " && { /sbin/apk --cache-dir /var/cache/apk add --update-cache fd ctags && /usr/sbin/update-ca-certificates; true; }",
            script,
        )
    }

    @Test
    fun `the Debian command refreshes apt, installs what is missing and adds tgrep and ast-grep only when missing`() {
        val packagesOnly = GuestToolUpdate.script(Flavor.DEBIAN, GuestToolUpdate.Missing(listOf("fd-find"), astGrep = false, tgrep = false))
        assertTrue(packagesOnly, packagesOnly.startsWith(DebianRootfsInstaller.GUEST_ENV + "true && { apt-get update -qq && "))
        assertTrue(
            packagesOnly,
            packagesOnly.contains("apt-get install -y -q --no-install-recommends fd-find; rm -rf /var/lib/apt/lists/*; true; }"),
        )
        assertFalse(packagesOnly, packagesOnly.contains("tgrep") || packagesOnly.contains("ast-grep"))

        val toolsOnly = GuestToolUpdate.script(Flavor.DEBIAN, GuestToolUpdate.Missing(emptyList(), astGrep = true, tgrep = true))
        assertEquals(
            DebianRootfsInstaller.GUEST_ENV + "true" + GuestSearchTools.astGrepStep(listOf("npm")) + GuestSearchTools.tgrepStep(),
            toolsOnly,
        )
    }

    @Test
    fun `the command succeeds when every step fails, as it does offline`() {
        assumeTrue("needs sh", File("/bin/sh").canExecute())
        val stubs = folder.newFolder()
        val log = File(stubs, "calls.log")
        listOf("apk", "update-ca-certificates", "apt-get", "npm", "curl", "uname", "timeout").forEach { name ->
            File(stubs, name).apply {
                writeText("#!/bin/sh\necho $name >> '${log.path}'\nexit 1\n")
                setExecutable(true)
            }
        }
        Flavor.entries.forEach { flavor ->
            // Everything the command can be asked to install, with every command it would run stubbed.
            val everything =
                GuestToolUpdate.Missing(
                    GuestToolUpdate.requiredPackages(flavor).take(1),
                    astGrep = true,
                    tgrep = true,
                    uv = true,
                    syntaxTrees = true,
                )
            val script =
                GuestToolUpdate.script(flavor, everything)
                    // The guest's own paths and PATH, pointed at the stubs.
                    .replace(DebianRootfsInstaller.GUEST_ENV, "")
                    .replace("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin && ", "")
                    .replace("/sbin/apk", "apk")
                    .replace("/usr/sbin/update-ca-certificates", "update-ca-certificates")
                    .replace("rm -rf /var/lib/apt/lists/*", "true")
            val process =
                ProcessBuilder("/bin/sh", "-c", script)
                    .apply { environment()["PATH"] = "${stubs.path}:/usr/bin:/bin" }
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue(output, process.waitFor(30, TimeUnit.SECONDS))
            assertEquals("$flavor: $output", 0, process.exitValue())
        }
        val calls = log.readLines()
        assertTrue(calls.toString(), "apk" in calls && "apt-get" in calls && "timeout" in calls)
    }

    @Test
    fun `a failed attempt waits a day unless the app or the missing tools change`() {
        val attempts = GuestToolUpdate.Attempts(File(folder.root, "runtime/guest-tool-update"))
        val day = GuestToolUpdate.RETRY_AFTER_MILLIS
        val start = 1_000_000_000L

        assertTrue(attempts.due(Flavor.ALPINE, "7|ctags,fd", start))
        attempts.record(Flavor.ALPINE, "7|ctags,fd", start)
        attempts.record(Flavor.DEBIAN, "7|tgrep", start)

        assertFalse(attempts.due(Flavor.ALPINE, "7|ctags,fd", start + day - 1))
        assertTrue(attempts.due(Flavor.ALPINE, "7|ctags,fd", start + day))
        assertTrue("an app update retries at once", attempts.due(Flavor.ALPINE, "8|ctags,fd", start + 1))
        assertTrue("other missing tools retry at once", attempts.due(Flavor.ALPINE, "7|fd", start + 1))
        assertTrue("a clock set back retries", attempts.due(Flavor.ALPINE, "7|ctags,fd", start - 1))

        attempts.clear(Flavor.ALPINE)
        assertTrue(attempts.due(Flavor.ALPINE, "7|ctags,fd", start + 1))
        assertFalse("the other environment's record is kept", attempts.due(Flavor.DEBIAN, "7|tgrep", start + 1))
        attempts.clear(Flavor.DEBIAN)
        assertFalse(File(folder.root, "runtime/guest-tool-update").exists())
    }

    @Test
    fun `a damaged record counts as no attempt`() {
        val file = File(folder.root, "guest-tool-update").apply { writeText("garbage\nALPINE\tx\tnot-a-number\n") }
        assertTrue(GuestToolUpdate.Attempts(file).due(Flavor.ALPINE, "x", 5))
    }
}
