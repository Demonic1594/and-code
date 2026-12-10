package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Downloads and verifies the Codex native binaries into the shared Alpine rootfs, the same one
 * OpenCode and Claude Code already run in.
 *
 * Unlike [ClaudeCodeInstaller] (an Alpine package) or the Antigravity installer (a whole-CLI GitHub
 * release archive), Codex ships as native binaries inside an npm tarball that also bundles a
 * voice runtime, a bundled `bwrap`, and `ripgrep` this app does not need - so only the
 * `vendor/<target>/bin/` binaries in [INSTALLED_BINARIES] are extracted (see docs/CODEX.md).
 */
object CodexInstaller {
    const val CODEX_BINARY = "codex"
    private const val BIN_DIR = "usr/local/bin"

    /**
     * What is installed from `vendor/<target>/bin/`: the CLI, and the host it runs model tool calls
     * in. Codex's "code mode" executes every tool call - image generation, MCP tools - by spawning
     * `codex-code-mode-host` from the directory `codex` itself lives in; without it each call fails
     * with "failed to spawn code-mode host" (seen on a device, 0.155.1).
     */
    internal val INSTALLED_BINARIES = listOf(CODEX_BINARY, "codex-code-mode-host")

    /** `bin/codex.js`'s `PLATFORM_PACKAGE_BY_TARGET`: the Rust target triple per Android ABI. */
    private val TARGET_TRIPLE_BY_ABI =
        mapOf(
            "arm64-v8a" to "aarch64-unknown-linux-musl",
            "x86_64" to "x86_64-unknown-linux-musl",
        )

    /** Both binaries: an install that predates the code-mode host counts as not installed, so it is redone. */
    fun isInstalledIn(rootfs: File): Boolean = INSTALLED_BINARIES.all { GuestFiles.isRegularFile(rootfs, "$BIN_DIR/$it") }

    /** Removes the installed binaries from [rootfs] (#602); `/root/.codex` (sign-in, history) stays. */
    fun uninstallFrom(rootfs: File) {
        // Through GuestFiles: the folders above the binaries are the guest's, and a link planted
        // there must not turn the removal into a delete of whatever it points at.
        val removed = INSTALLED_BINARIES.map { name -> GuestFiles.deleteTree(rootfs, "$BIN_DIR/$name") }
        check(removed.all { it }) { "Could not remove the Codex binaries" }
    }

    /**
     * Downloads the release for [abi], verifies it against the npm registry's own recorded SHA-512
     * integrity, and installs the extracted [INSTALLED_BINARIES] into [rootfs].
     */
    suspend fun install(
        rootfs: File,
        abi: String,
        runtimeDirectory: File,
        accessCoordinator: LocalRuntimeAccessCoordinator,
        httpClient: OkHttpClient = OkHttpClient(),
        releaseClient: CodexReleaseClient = CodexReleaseClient(httpClient),
        onBytes: (done: Long, total: Long?) -> Unit = { _, _ -> },
    ): String =
        withContext(Dispatchers.IO) {
            val targetTriple = TARGET_TRIPLE_BY_ABI[abi] ?: throw InstallerErrors.Codex.unsupportedAbi(abi)
            val release = releaseClient.latest(abi)
            val downloadDir = File(runtimeDirectory, "tmp").apply { mkdirs() }
            // A unique filename per invocation: a fixed name would let two concurrent installs
            // (e.g. two callers racing to install Codex) overwrite each other's in-progress download.
            val downloadFile = File.createTempFile("codex-download-", ".tgz", downloadDir)
            try {
                // The network fetch happens outside the lock (slow, and touches nothing shared); only
                // the rootfs write below needs it, the same guarantee every other writer to this shared
                // Alpine rootfs holds (ClaudeCodeInstaller's package install, LocalRuntimeInstaller's
                // environment activation) so a concurrent base-runtime update cannot swap or remove
                // `environment/rootfs` out from under this extraction.
                downloadTo(httpClient, release.tarballUrl, downloadFile, onBytes)
                verifySha512(downloadFile, release.integrity)

                accessCoordinator.write {
                    extractBinaries(downloadFile, targetTriple, rootfs)
                    INSTALLED_BINARIES.forEach { name ->
                        if (!GuestFiles.isRegularFile(rootfs, "$BIN_DIR/$name")) throw InstallerErrors.Codex.binaryMissing("$BIN_DIR/$name")
                    }
                }
            } finally {
                downloadFile.delete()
            }
            release.version
        }

    private fun downloadTo(
        httpClient: OkHttpClient,
        url: String,
        destination: File,
        onBytes: (Long, Long?) -> Unit,
    ) {
        val request = Request.Builder().url(url).header("User-Agent", "AndCode").get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw InstallerErrors.Codex.downloadHttp(response.code)
            val body = response.body ?: throw InstallerErrors.Codex.downloadEmpty()
            val total = body.contentLength().takeIf { it > 0L }
            FileOutputStream(destination).use { output -> copyReporting(body.byteStream(), output, total, onBytes) }
        }
    }

    private fun copyReporting(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        total: Long?,
        onBytes: (Long, Long?) -> Unit,
    ) {
        val buffer = ByteArray(64 * 1024)
        var done = 0L
        input.use {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                done += count
                onBytes(done, total)
            }
        }
    }

    internal fun verifySha512(
        file: File,
        expectedIntegrity: String,
    ) {
        val expectedBase64 = expectedIntegrity.removePrefix("sha512-")
        val digest = MessageDigest.getInstance("SHA-512")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actualBase64 = Base64.getEncoder().encodeToString(digest.digest())
        if (actualBase64 != expectedBase64) throw InstallerErrors.Codex.checksumMismatch(expectedBase64, actualBase64)
    }

    /**
     * Extracts the named files from `vendor/<targetTriple>/bin/` into [BIN_DIR] in [rootfs]; everything
     * else in the tarball (voice runtime, bundled `bwrap`, `ripgrep`) is skipped.
     *
     * Each file is written to a temporary name and moved into place only once fully copied: these are
     * the live install paths [isInstalledIn] checks (existence only, not integrity), so a copy
     * interrupted mid-write - cancellation, the app killed, disk full - must not leave a truncated
     * binary reporting itself installed forever. Fails when any of [names] is missing.
     *
     * Through [GuestFiles]: this also runs on the live rootfs, where the guest could have made a
     * binary, its old fixed temporary name, or `usr/local/bin` itself a link to one of this app's
     * own files.
     */
    internal fun extractBinaries(
        tarball: File,
        targetTriple: String,
        rootfs: File,
        names: List<String> = INSTALLED_BINARIES,
    ) {
        val prefix = "package/vendor/$targetTriple/bin/"
        val pending = names.toMutableSet()
        GzipCompressorInputStream(BufferedInputStream(tarball.inputStream())).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var entry = tar.nextEntry
                while (entry != null && pending.isNotEmpty()) {
                    val entryName = entry.name
                    // The written name is the expected one from [pending], never the archive's own,
                    // so an entry cannot steer the path (GuestFiles.write refuses links on the way).
                    val matchedName =
                        if (entry.isFile && entryName.startsWith(prefix)) {
                            pending.firstOrNull { it == entryName.removePrefix(prefix) }
                        } else {
                            null
                        }
                    if (matchedName != null) {
                        GuestFiles.write(rootfs, "$BIN_DIR/$matchedName", GuestFiles.EXECUTABLE) { output -> tar.copyTo(output) }
                        pending -= matchedName
                    }
                    entry = tar.nextEntry
                }
            }
        }
        if (pending.isNotEmpty()) throw InstallerErrors.Codex.tarballIncomplete(pending.joinToString { "$prefix$it" })
    }
}
