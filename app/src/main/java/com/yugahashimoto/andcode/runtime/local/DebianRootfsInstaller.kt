package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

class DebianRootfsInstaller(
    private val runtimeDirectory: File,
    private val abi: String,
    private val downloader: VerifiedRuntimeDownloader,
    private val httpClient: OkHttpClient,
    private val commandSuite: EmbeddedCommandSuite.Paths? = null,
    private val chmod: (File, Int) -> Unit = ::chmodWithAndroidOs,
) {
    suspend fun installInto(
        destination: File,
        installFullDevelopmentTools: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): File =
        withContext(Dispatchers.IO) {
            val asset = DebianRootfsManifest.assetFor(abi)
            val archive = File(runtimeDirectory, "cache/debian-bookworm-slim-$abi.tar.gz").apply { parentFile?.mkdirs() }
            if (archive.length() != asset.sizeBytes || runCatching { RuntimeArchive.verifySha256(archive, asset.sha256) }.isFailure) {
                downloader.download(
                    url = asset.blobUrl,
                    destination = archive,
                    expectedSha256 = asset.sha256,
                    expectedSizeBytes = asset.sizeBytes,
                    headers = mapOf("Authorization" to "Bearer ${accessToken()}"),
                    onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
                    onProgress = { onProgress((it ?: 0f) * 0.75f) },
                )
            } else {
                onProgress(0.75f)
            }
            InstallDetailsTracker.clear()
            val extracted = File(destination.parentFile, "${destination.name}.new-${System.nanoTime()}").apply { mkdirs() }
            try {
                archive.inputStream().use { RuntimeArchive.extractTarGz(it, extracted) }
                configure(extracted)
                ensureGlibcLoader(extracted)
                installPtyUtility(extracted)
                resetAlternatives(extracted)
                val isActive: () -> Boolean = currentCoroutineContext().job::isActive
                installPackages(
                    extracted,
                    if (installFullDevelopmentTools) {
                        REQUIRED_RUNTIME_PACKAGES + OPTIONAL_DEVELOPMENT_PACKAGES
                    } else {
                        REQUIRED_RUNTIME_PACKAGES
                    },
                    isActive = isActive,
                )
                destination.deleteRecursively()
                if (!extracted.renameTo(destination)) throw InstallerErrors.Debian.activateFailed()
                onProgress(1f)
                destination
            } finally {
                extracted.deleteRecursively()
            }
        }

    private fun accessToken(): String {
        val request = Request.Builder().url(DebianRootfsManifest.tokenUrl).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw InstallerErrors.Debian.tokenHttp(response.code)
            val body = requireNotNull(response.body).string()
            return Json.parseToJsonElement(body).jsonObject["token"]?.jsonPrimitive?.content
                ?: throw InstallerErrors.Debian.tokenMissing()
        }
    }

    private fun configure(rootfs: File) {
        listOf("root", "workspace", "dev", "proc", "sys", "system").forEach { File(rootfs, it).mkdirs() }
        ensureGuestTmpDirectory(rootfs, chmod)
        File(rootfs, "etc/resolv.conf").apply {
            parentFile?.mkdirs()
            writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        }
        File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        File(rootfs, "root/.config/antigravity").mkdirs()
        File(rootfs, "root/.gemini").mkdirs()
        AntigravityGuestSettings.write(rootfs)
    }

    private suspend fun installPtyUtility(rootfs: File) {
        val asset = DebianRootfsManifest.bsdutilsFor(abi)
        val packageFile =
            File(runtimeDirectory, "cache/${asset.name}-$abi.deb").apply {
                parentFile?.mkdirs()
            }
        if (packageFile.length() != asset.sizeBytes || runCatching { RuntimeArchive.verifySha256(packageFile, asset.sha256) }.isFailure) {
            downloader.download(
                url = asset.url,
                destination = packageFile,
                expectedSha256 = asset.sha256,
                expectedSizeBytes = asset.sizeBytes,
                onBytes = { done, total -> InstallDetailsTracker.downloadProgress(done, total) },
            )
        }
        packageFile.inputStream().use { RuntimeArchive.extractDebianPackage(it, rootfs) }
        if (!File(rootfs, "usr/bin/script").isFile) throw InstallerErrors.Debian.ptyMissing()
    }

    /**
     * Drops the `/etc/alternatives` entries the extractor materialized as plain copies.
     *
     * [RuntimeArchive] deliberately replaces symlinks with copies of their targets, which is fine
     * for ordinary files but not for this directory: `update-alternatives` requires each entry to
     * be a real symlink and aborts with "cannot stat file '/etc/alternatives/pager': Invalid
     * argument" when it finds a regular file, failing `less`'s postinst and with it the whole apt
     * run. Removing them lets dpkg install its own links inside the guest, where symlinks work.
     */
    private fun resetAlternatives(rootfs: File) {
        File(rootfs, "etc/alternatives").listFiles()?.forEach { entry ->
            if (entry.isFile && entry.name != "README") entry.delete()
        }
    }

    /** Adds the optional toolchain to an already active Antigravity rootfs. */
    fun installFullDevelopmentTools(
        rootfs: File,
        isActive: () -> Boolean = { true },
    ) {
        // Older runtimes predate the required adb/Python support packages. Installing the union
        // makes this migration safe as well as adding the optional toolchain.
        installPackages(
            rootfs,
            REQUIRED_RUNTIME_PACKAGES + OPTIONAL_DEVELOPMENT_PACKAGES,
            isActive = isActive,
        )
    }

    private fun installPackages(
        rootfs: File,
        packages: List<String>,
        isActive: () -> Boolean = { true },
    ) {
        val suite = commandSuite ?: return
        val installLog = File(runtimeDirectory, "logs/debian-tool-install.log")
        val process =
            startGuestScript(
                rootfs,
                suite,
                GUEST_ENV +
                    "apt-get update -qq && " +
                    "DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends " +
                    "${packages.filterNot { it == "gh" }.joinToString(" ")} && " +
                    // Keep-Downloaded-Packages holds every .deb ever fetched; drop the versions no
                    // source offers any more while the package lists are still there (#800). When gh
                    // follows, its own run cleans instead: here its repository is not listed yet, so
                    // its cached .deb would be dropped and downloaded again.
                    (if ("gh" in packages) "" else APT_AUTOCLEAN) +
                    APT_LISTS_CLEANUP +
                    GuestSearchTools.astGrepStep(packages) +
                    GuestSearchTools.tgrepStep() +
                    GuestSearchTools.uvStep(GuestToolUpdate.Flavor.DEBIAN) +
                    GuestSearchTools.syntaxStep(GuestToolUpdate.Flavor.DEBIAN),
                installLog,
            )
        awaitInstall(process, installLog, isActive) { InstallerErrors.Debian.toolsTimedOut() }
        if (process.exitValue() != 0) {
            // Same shape as LocalRuntimeInstaller: hint before the log tail, which is the only part
            // long enough to push it out of view.
            throw InstallerErrors.Debian.packagesFailed(installLog.readText().takeLast(4000))
        }
        if ("gh" in packages) installGitHubCli(rootfs, suite, File(runtimeDirectory, "proot-tmp"), aptCacheDirectory(), isActive)
    }

    /**
     * Runs [script], built by [GuestToolUpdate.script], in the live [rootfs] to add the tools a newer
     * app version expects. Nothing is thrown: the caller checks afterwards what is still missing.
     * [onStarted] receives the guest process, so the caller can stop it before the environment is
     * replaced; [isActive] going false stops it too.
     */
    fun runToolUpdate(
        rootfs: File,
        script: String,
        log: File,
        isActive: () -> Boolean,
        onStarted: (Process) -> Unit,
    ) {
        val suite = commandSuite ?: return
        runCatching {
            val process = startGuestScript(rootfs, suite, script, log, showLog = false)
            onStarted(process)
            awaitInstall(process, log, isActive) { InstallerErrors.Debian.toolsTimedOut() }
        }
    }

    private fun aptCacheDirectory(): File = File(runtimeDirectory, "cache/apt/archives")

    /**
     * Starts [script] as root in the Debian [rootfs], apt's archive cache bound in, its output going
     * to [log]. [showLog] puts the log on the setup screen; a background run leaves that screen alone.
     */
    private fun startGuestScript(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        script: String,
        log: File,
        showLog: Boolean = true,
    ): Process {
        val prootTmp = File(runtimeDirectory, "proot-tmp").apply { mkdirs() }
        val aptCache = aptCacheDirectory().apply { mkdirs() }
        File(aptCache, "partial").mkdirs()
        File(rootfs, "var/cache/apt/archives").mkdirs()
        configureApt(rootfs)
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
                "${aptCache.absolutePath}:/var/cache/apt/archives",
                "-w",
                "/root",
                // Debian 12 has a merged /usr: this is the real interpreter, and `/bin/sh` only
                // reaches it through the `/bin` -> `usr/bin` link. Naming it directly keeps the
                // install working even against a rootfs extracted by an older build.
                "/usr/bin/sh",
                "-c",
                script,
            )
        log.parentFile?.mkdirs()
        log.delete()
        if (showLog) InstallDetailsTracker.showLog(log)
        return ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.to(log))
            .apply {
                environment().putAll(suite.environment())
                environment()["PROOT_TMP_DIR"] = prootTmp.absolutePath
            }
            .start()
    }

    /**
     * Waits for an apt run, failing only when its log stops growing (or the overall cap is hit).
     *
     * On failure, and on any exception such as the install being cancelled, the whole guest process
     * tree is stopped and reaped before returning, because the caller then deletes the staging
     * rootfs: with dpkg still running inside it, that produced a flood of "cannot access archive".
     */
    private fun awaitInstall(
        process: Process,
        installLog: File,
        isActive: () -> Boolean,
        timedOut: () -> InstallerException,
    ) {
        try {
            val result = process.waitWhileProgressing(progress = { installLog.length() }, isActive = isActive)
            if (result != InactivityWaitResult.FINISHED) {
                terminateProcessTree(process)
                throw timedOut()
            }
        } finally {
            if (process.isAlive) terminateProcessTree(process)
        }
    }

    /**
     * Stops PRoot and every guest process under it, then waits for PRoot to exit.
     *
     * `destroyForcibly()` alone only signals the PRoot launcher; dpkg keeps running in the guest.
     * `--kill-on-exit` does not help because it is not a reaction to PRoot being killed from
     * outside. [killProcessTree] walks `/proc` and works on API 26, unlike `ProcessHandle`, which
     * needs API 33.
     */
    private fun terminateProcessTree(process: Process) {
        runCatching { killProcessTree(process) }
        process.destroyForcibly()
        process.waitFor(TERMINATION_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    }

    /**
     * Points apt at Debian's mirrors and keeps its downloads. Through GuestFiles:
     * installFullDevelopmentTools runs this on the live rootfs, where the guest could have made any
     * of these files, or /etc/apt, a link to one of this app's own files. Docker's slim image
     * otherwise deletes these archives after every apt operation.
     */
    private fun configureApt(rootfs: File) {
        try {
            GuestFiles.delete(rootfs, "etc/apt/apt.conf.d/docker-clean")
            GuestFiles.write(rootfs, "etc/apt/apt.conf.d/keep-downloads", "APT::Keep-Downloaded-Packages \"true\";\n")
            GuestFiles.write(
                rootfs,
                "etc/apt/sources.list",
                "deb http://deb.debian.org/debian bookworm main contrib non-free non-free-firmware\n" +
                    "deb http://deb.debian.org/debian bookworm-updates main contrib non-free non-free-firmware\n" +
                    "deb http://security.debian.org/debian-security bookworm-security main contrib non-free non-free-firmware\n",
            )
        } catch (refused: GuestPathRefusedException) {
            throw InstallerErrors.Debian.aptRefused(refused)
        }
    }

    private fun installGitHubCli(
        rootfs: File,
        suite: EmbeddedCommandSuite.Paths,
        prootTmp: File,
        aptCache: File,
        isActive: () -> Boolean,
    ) {
        val arch = if (abi == "arm64-v8a") "arm64" else "amd64"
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
                "${aptCache.absolutePath}:/var/cache/apt/archives",
                "-w",
                "/root",
                "/usr/bin/sh",
                "-c",
                GUEST_ENV +
                    "curl -fsSL https://cli.github.com/packages/githubcli-archive-keyring.gpg " +
                    "-o /usr/share/keyrings/githubcli-archive-keyring.gpg && " +
                    "echo \"deb [arch=$arch signed-by=/usr/share/keyrings/githubcli-archive-keyring.gpg] " +
                    "https://cli.github.com/packages stable main\" > /etc/apt/sources.list.d/github-cli.list && " +
                    "apt-get update -qq && " +
                    "DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends gh && " +
                    APT_AUTOCLEAN +
                    APT_LISTS_CLEANUP,
            )
        val installLog =
            File(runtimeDirectory, "logs/debian-gh-install.log").apply {
                parentFile?.mkdirs()
                delete()
            }
        InstallDetailsTracker.showLog(installLog)
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.to(installLog))
                .apply {
                    environment().putAll(suite.environment())
                    environment()["PROOT_TMP_DIR"] = prootTmp.absolutePath
                }
                .start()
        awaitInstall(process, installLog, isActive) { InstallerErrors.Debian.githubCliTimedOut() }
        if (process.exitValue() != 0) throw InstallerErrors.Debian.githubCliFailed(installLog.readText().takeLast(4000))
    }

    private fun ensureGlibcLoader(rootfs: File) {
        val loaderName = if (abi == "arm64-v8a") "ld-linux-aarch64.so.1" else "ld-linux-x86-64.so.2"
        val source =
            listOf(
                File(rootfs, "lib/aarch64-linux-gnu/$loaderName"),
                File(rootfs, "lib/x86_64-linux-gnu/$loaderName"),
            ).firstOrNull { it.isFile }
                ?: throw InstallerErrors.Debian.glibcLoaderMissing(loaderName)
        val loader = File(rootfs, "lib/$loaderName")
        if (!loader.isFile) {
            loader.parentFile?.mkdirs()
            source.copyTo(loader, overwrite = true)
            loader.setExecutable(true, false)
        }
    }

    internal companion object {
        private const val TERMINATION_WAIT_SECONDS = 15L

        /** Frees the package index apt-get downloaded, once the packages are in. */
        private const val APT_LISTS_CLEANUP = "rm -rf /var/lib/apt/lists/*"

        /** Drops cached .deb versions no source offers any more; a failed clean never fails the install. */
        private const val APT_AUTOCLEAN = "{ apt-get autoclean -qq || true; } && "

        val REQUIRED_RUNTIME_PACKAGES =
            listOf(
                "git",
                "curl",
                "wget",
                "jq",
                "openssh-client",
                "ripgrep",
                // fd (installed as fdfind) and universal-ctags back the and-code-files MCP server.
                "fd-find",
                "universal-ctags",
                "ca-certificates",
                "adb",
                "python3",
                "python3-pil",
            )

        val OPTIONAL_DEVELOPMENT_PACKAGES =
            listOf(
                "tree",
                "file",
                "less",
                "nano",
                "vim",
                "gh",
                "openjdk-17-jdk-headless",
                "gradle",
                "python3-pip",
                "nodejs",
                "npm",
                "make",
                "cmake",
                "gcc",
                "g++",
                "libc6-dev",
                "pkg-config",
                "patch",
                "zip",
                "unzip",
                "sqlite3",
                "golang-go",
                "util-linux",
            )

        /**
         * Guest-side environment for every `proot ... /usr/bin/sh -c` run here.
         *
         * PRoot hands the child the host process's environment, so without this the guest inherits
         * `TMPDIR` and `HOME` pointing at Android paths that do not exist inside the rootfs. That is
         * not cosmetic: ca-certificates' postinst died with "mktemp: failed to create file via
         * template '/data/user/0/.../command-suite/tmp/ca-certificates.tmp.XXXXXX': No such file or
         * directory", which failed the whole apt run.
         */
        const val GUEST_ENV =
            "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                "TMPDIR=/tmp HOME=/root && "
    }
}
