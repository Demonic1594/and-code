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
import kotlin.random.Random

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
        assertEquals(setOf(AARCH64, X86_64), GuestSearchTools.TGREP_SHA256.keys)
        assertEachMachinesDigest(step, GuestSearchTools.TGREP_SHA256)
        assertTrue(
            step,
            step.contains("https://github.com/microsoft/tgrep/releases/download/v1.3.0/tgrep-v1.3.0-\$a-unknown-linux-musl.tar.gz"),
        )
        assertTrue(step, step.startsWith(STEP_STARTS) && step.endsWith(STEP_ENDS))
    }

    /** An unknown machine downloads nothing; a failed download and a file with the wrong digest install nothing. */
    @Test
    fun `the tgrep step never fails the install and installs nothing it could not verify`() {
        failedDownloads.forEach { (arch, curl) ->
            assertSitsItOut(runStep(GuestSearchTools.tgrepStep(), arch, CURL to curl, INSTALL to SUCCEEDS), arch, curl)
        }
    }

    @Test
    fun `uv comes from a pinned upstream release, checked against its digest for both guests, phone and emulator`() {
        assertEquals("0.14.0", GuestSearchTools.UV_VERSION)
        assertEquals(setOf(AARCH64, X86_64), GuestSearchTools.UV_SHA256_MUSL.keys)
        assertEquals(setOf(AARCH64, X86_64), GuestSearchTools.UV_SHA256_GNU.keys)
        mapOf(MUSL to GuestToolUpdate.Flavor.ALPINE, GNU to GuestToolUpdate.Flavor.DEBIAN).forEach { (libc, flavor) ->
            val step = GuestSearchTools.uvStep(flavor)
            assertEachMachinesDigest(step, GuestSearchTools.uvSha256(flavor))
            assertTrue(
                step,
                step.contains("https://github.com/astral-sh/uv/releases/download/0.14.0/uv-0.14.0-\$a-unknown-linux-$libc.tar.gz"),
            )
            // The output file comes first, so a stub in a test still finds it as curl's third argument.
            assertTrue(step, step.contains("timeout 240 curl -fsSL -o \"\$d/uv.tar.gz\" $DOWNLOAD_GUARDS \""))
            assertTrue(step, step.contains("install -m 755 \"\$d/uv-\$a-unknown-linux-$libc/uv\" /usr/local/bin/uv"))
            assertTrue(step, step.contains("install -m 755 \"\$d/uv-\$a-unknown-linux-$libc/uvx\" /usr/local/bin/uvx"))
            assertTrue(step, step.startsWith(STEP_STARTS) && step.endsWith(STEP_ENDS))
        }
    }

    @Test
    fun `the syntax trees come from this repository's pre-release, checked against its digest for both guests`() {
        // The workflow names the release, the archives and the last file in each by the tag's version.
        assertEquals("file-tools-deps-v2", GuestSearchTools.SYNTAX_TREES_RELEASE)
        assertEquals("syntax-trees-v2", GuestSearchTools.SYNTAX_TREES_MARKER)
        assertEquals(setOf(AARCH64, X86_64), GuestSearchTools.SYNTAX_TREES_SHA256_MUSL.keys)
        assertEquals(setOf(AARCH64, X86_64), GuestSearchTools.SYNTAX_TREES_SHA256_GNU.keys)
        mapOf(MUSL to GuestToolUpdate.Flavor.ALPINE, GNU to GuestToolUpdate.Flavor.DEBIAN).forEach { (libc, flavor) ->
            val step = GuestSearchTools.syntaxStep(flavor)
            assertEachMachinesDigest(step, GuestSearchTools.syntaxSha256(flavor))
            val home = GuestSearchTools.SYNTAX_TREES_HOME
            assertTrue(
                step,
                step.contains(
                    "releases/download/file-tools-deps-v2/syntax-trees-v2-$libc-\$a.tar.gz",
                ),
            )
            assertTrue(step, step.contains("timeout 50 curl -fsSL -o \"\$d/syntax.tar.gz\" $DOWNLOAD_GUARDS \""))
            // What stood there goes only once the whole archive has unpacked beside it, behind the digest check.
            assertTrue(
                step,
                step.contains(
                    "sha256sum -c - >/dev/null 2>&1 && { { [ -e $home ] || [ ! -e $home.old ] || mv $home.old $home; } && " +
                        "rm -rf $home.new $home.old && install -d $home.new && " +
                        "tar -xzf \"\$d/syntax.tar.gz\" -C $home.new && { [ ! -e $home ] || mv $home $home.old; } && " +
                        "{ mv $home.new $home || mv $home.old $home; }; rm -rf $home.new $home.old; }; ",
                ),
            )
            // The start-up check, which nothing waits for, gives a slow connection longer.
            assertTrue(GuestSearchTools.syntaxStep(flavor, 240).contains("timeout 240 curl -fsSL -o \"\$d/syntax.tar.gz\" "))
            assertTrue(step, step.startsWith(STEP_STARTS) && step.endsWith(STEP_ENDS))
        }
    }

    @Test
    fun `the syntax trees are pinned by the digests of the archives that were built`() {
        (GuestSearchTools.SYNTAX_TREES_SHA256_MUSL.values + GuestSearchTools.SYNTAX_TREES_SHA256_GNU.values).forEach { sha ->
            assertTrue(sha, Regex("[0-9a-f]{64}").matches(sha))
        }
        assertEquals(4, (GuestSearchTools.SYNTAX_TREES_SHA256_MUSL.values + GuestSearchTools.SYNTAX_TREES_SHA256_GNU.values).toSet().size)
    }

    @Test
    fun `the syntax trees step never fails the install and installs nothing it could not verify`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            failedDownloads.forEach { (arch, curl) ->
                assertSitsItOut(runStep(GuestSearchTools.syntaxStep(flavor), arch, CURL to curl, RM to SUCCEEDS), arch, curl)
            }
        }
    }

    @Test
    fun `the syntax trees step puts the new packages in the place of the old ones`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            val home = syntaxTreesOfAnEarlierRelease()
            val run = unpackSyntaxTrees(flavor, home, syntaxTreesArchive())
            assertEquals(run.lines.toString(), 0, run.exit)
            assertEquals(listOf(LIBRARY, GuestSearchTools.SYNTAX_TREES_MARKER), home.list().orEmpty().sorted())
            assertEquals("nothing is left beside it", listOf(home.name), home.parentFile?.list().orEmpty().toList())
        }
    }

    @Test
    fun `the syntax trees step keeps the old packages where the new ones do not unpack whole`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            val home = syntaxTreesOfAnEarlierRelease()
            // Cut off in the middle, tar unpacks what comes before that and fails, as it does with no space left.
            val whole = syntaxTreesArchive()
            whole.writeBytes(whole.readBytes().let { it.copyOf(it.size / 2) })
            val run = unpackSyntaxTrees(flavor, home, whole)
            assertEquals(run.lines.toString(), 0, run.exit)
            assertEquals(listOf(EARLIER_LIBRARY), home.list().orEmpty().toList())
            assertEquals("nothing is left beside it", listOf(home.name), home.parentFile?.list().orEmpty().toList())
        }
    }

    @Test
    fun `the syntax trees step puts the old packages back after a stop between its two renames`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            val home = syntaxTreesOfAnEarlierRelease()
            assertTrue(home.renameTo(File("${home.path}.old")))
            val broken = syntaxTreesArchive()
            broken.writeBytes(broken.readBytes().let { it.copyOf(it.size / 2) })
            val run = unpackSyntaxTrees(flavor, home, broken)
            assertEquals(run.lines.toString(), 0, run.exit)
            assertEquals(listOf(EARLIER_LIBRARY), home.list().orEmpty().toList())
        }
    }

    private fun syntaxTreesOfAnEarlierRelease(): File =
        File(folder.newFolder(), "syntax").apply {
            mkdirs()
            File(this, EARLIER_LIBRARY).writeText("the packages that work now")
        }

    /** An archive like the release's: a library, then the file that ends it. */
    private fun syntaxTreesArchive(): File {
        val content = folder.newFolder()
        File(content, LIBRARY).writeBytes(Random(1).nextBytes(100_000))
        File(content, GuestSearchTools.SYNTAX_TREES_MARKER).writeText("tree-sitter")
        val archive = File(folder.newFolder(), "syntax.tar.gz")
        val packed = ProcessBuilder(TAR, "-czf", archive.path, "-C", content.path, LIBRARY, GuestSearchTools.SYNTAX_TREES_MARKER).start()
        assertEquals(0, packed.waitFor())
        return archive
    }

    /** Runs the step for [flavor] with [home] as the guest's folder and [archive] as what the release has; the rest is the host's own. */
    private fun unpackSyntaxTrees(
        flavor: GuestToolUpdate.Flavor,
        home: File,
        archive: File,
    ): StepRun =
        runStep(
            GuestSearchTools.syntaxStep(flavor).replace(GuestSearchTools.SYNTAX_TREES_HOME, home.path),
            AARCH64,
            CURL to "cp '${archive.path}' \"\$3\"",
            SHA256SUM to SUCCEEDS,
        )

    /** The same three ways a download goes wrong, for each guest's build. */
    @Test
    fun `the uv step never fails the install and installs nothing it could not verify`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            failedDownloads.forEach { (arch, curl) ->
                assertSitsItOut(runStep(GuestSearchTools.uvStep(flavor), arch, CURL to curl, INSTALL to SUCCEEDS), arch, curl)
            }
        }
    }

    @Test
    fun `the uv step installs uv and uvx once the archive has matched its digest`() {
        GuestToolUpdate.Flavor.entries.forEach { flavor ->
            val libc = if (flavor == GuestToolUpdate.Flavor.ALPINE) MUSL else GNU
            // tar -xzf ARCHIVE -C DIR: a stub that unpacks the two programs into DIR, the fourth argument.
            val dir = "\"\$4/uv-aarch64-unknown-linux-$libc\""
            val run =
                runStep(
                    GuestSearchTools.uvStep(flavor),
                    AARCH64,
                    CURL to SUCCEEDS,
                    SHA256SUM to SUCCEEDS,
                    TAR to "mkdir -p $dir && touch $dir/uv $dir/uvx",
                    INSTALL to SUCCEEDS,
                )
            assertEquals(run.lines.toString(), 0, run.exit)
            // Where the step unpacked the archive is a folder of its own choosing.
            val calls = run.lines.map { if (it.startsWith(INSTALL)) withoutItsFolder(it) else it.substringBefore(' ') }
            assertEquals(
                listOf(
                    UNAME,
                    CURL,
                    SHA256SUM,
                    TAR,
                    "install -m 755 <unpacked>/uv-aarch64-unknown-linux-$libc/uv /usr/local/bin/uv",
                    "install -m 755 <unpacked>/uv-aarch64-unknown-linux-$libc/uvx /usr/local/bin/uvx",
                ),
                calls,
            )
        }
    }

    /** The three ways a download goes wrong that a step must sit out, each with what the stubbed curl answers. */
    private val failedDownloads =
        listOf(
            UNKNOWN_MACHINE to SUCCEEDS,
            AARCH64 to FAILS,
            AARCH64 to WRITES_JUNK,
        )

    /** The step names each machine's digest in the `case` that chooses by `uname -m`, and checks its download against it. */
    private fun assertEachMachinesDigest(
        step: String,
        digests: Map<String, String>,
    ) {
        digests.forEach { (arch, sha) -> assertTrue(step, step.contains("$arch) s=$sha;;")) }
        assertTrue(step, step.contains(SHA256_CHECK))
    }

    /** The command ended well, nothing was installed, and only a known machine tried to download at all. */
    private fun assertSitsItOut(
        run: StepRun,
        arch: String,
        curl: String,
    ) {
        val because = "on $arch with curl answering `$curl`: ${run.lines}"
        assertEquals(because, 0, run.exit)
        assertFalse(because, INSTALL in run.commands)
        assertEquals(because, arch != UNKNOWN_MACHINE, CURL in run.commands)
    }

    /** An install call with the folder of its own choosing left out, so it can be compared with what is expected. */
    private fun withoutItsFolder(installCall: String): String =
        installCall.replace(
            Regex("^(install -m 755 )\\S+/(uv-\\S+/)"),
            "$1<unpacked>/$2",
        )

    /**
     * Runs [step] under /bin/sh the way the installer does, with a stub for `uname` that answers
     * [machine] and a stub in place of each of [commands]: its name to the body of the script that
     * stands in for it. Every stub records the call it got, its name and its arguments.
     */
    private fun runStep(
        step: String,
        machine: String,
        vararg commands: Pair<String, String>,
    ): StepRun {
        assumeTrue("needs sh", File(SH).canExecute())
        val stubs = folder.newFolder()
        val log = File(stubs, "calls.log")

        fun stub(
            name: String,
            body: String,
        ) = File(stubs, name).apply {
            writeText("#!/bin/sh\necho \"$name \$@\" >> '${log.path}'\n$body\n")
            setExecutable(true)
        }
        stub(UNAME, "echo $machine")
        commands.forEach { (name, body) -> stub(name, body) }
        val process =
            ProcessBuilder(SH, "-c", "true$step")
                .apply { environment()["PATH"] = "${stubs.path}:/usr/bin:/bin" }
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(output, process.waitFor(30, TimeUnit.SECONDS))
        return StepRun(process.exitValue(), if (log.exists()) log.readLines() else emptyList())
    }

    /** How a stubbed run ended: its exit status and what the stubs were called with, in order. */
    private data class StepRun(
        val exit: Int,
        val lines: List<String>,
    ) {
        /** The commands that were called, once each. */
        val commands: Set<String> = lines.map { it.substringBefore(' ') }.toSet()
    }

    private companion object {
        // The machines the releases are published for, and one they are not.
        const val AARCH64 = "aarch64"
        const val X86_64 = "x86_64"
        const val UNKNOWN_MACHINE = "mips"
        const val MUSL = "musl"
        const val GNU = "gnu"

        // What the download steps call, and what the stubs answer.
        const val SH = "/bin/sh"
        const val UNAME = "uname"
        const val CURL = "curl"
        const val SHA256SUM = "sha256sum"
        const val TAR = "tar"
        const val INSTALL = "install"
        const val RM = "rm"
        const val SUCCEEDS = "exit 0"
        const val FAILS = "exit 22"
        const val WRITES_JUNK = "printf junk > \"\$3\""
        const val DOWNLOAD_GUARDS = "--connect-timeout 15 --speed-limit 1024 --speed-time 30"
        const val SHA256_CHECK = "sha256sum -c -"

        // What the archive of the syntax trees has in the tests, before the file that ends it.
        const val LIBRARY = "grammar.so"
        const val EARLIER_LIBRARY = "earlier.so"
        const val STEP_STARTS = " && {"
        const val STEP_ENDS = "true; }"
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
