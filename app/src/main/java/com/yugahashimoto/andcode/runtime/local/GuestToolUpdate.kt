package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Brings the tools this app version expects into a Linux environment set up by an older one.
 *
 * Packages are installed only when an environment is built, so a phone set up before ripgrep's
 * companions (fd, universal-ctags), tgrep or ast-grep joined the install never gets them, and the
 * files MCP server falls back to slower paths. This is the start-time check that closes that gap,
 * shaped like Ansible's package modules: read the package manager's own record, install only what
 * is missing. The check runs on the Android side and only reads a few files, so a start with
 * nothing missing never launches the guest.
 *
 * - Alpine: `/etc/apk/world`, the packages asked for by name (what `apk add` writes; Ansible's
 *   apk module reads the same file for `state: present`).
 * - Debian: dpkg's per-package file list under `/var/lib/dpkg/info`, which exists exactly while a
 *   package is unpacked, without reading the whole status database.
 * - tgrep, ast-grep and uv do not come from the package manager, so their programs are looked for.
 *   ast-grep counts only where npm is installed (the full development toolchain), as on a new
 *   install, and tgrep and uv only on the architectures they are published for.
 * - The syntax trees of the files server (Python packages, [GuestSearchTools.syntaxStep]) are
 *   known by the file that is last in their archive: it is there only where one unpacked whole.
 *
 * Only [LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES] and its Debian counterpart are checked: the
 * optional toolchain is hundreds of megabytes, and legacy environments are flagged as having it.
 */
internal object GuestToolUpdate {
    enum class Flavor { ALPINE, DEBIAN }

    /** What [Flavor]'s environment lacks; empty when it is up to date. */
    data class Missing(
        val packages: List<String>,
        val astGrep: Boolean,
        val tgrep: Boolean,
        val uv: Boolean = false,
        val syntaxTrees: Boolean = false,
    ) {
        val isEmpty: Boolean get() = packages.isEmpty() && !astGrep && !tgrep && !uv && !syntaxTrees

        /** A stable description, so a retry is skipped only while the same things are missing. */
        fun describe(): String =
            (
                packages.sorted() +
                    listOfNotNull(
                        AST_GREP.takeIf {
                            astGrep
                        },
                        TGREP.takeIf { tgrep },
                        UV.takeIf { uv },
                        SYNTAX_TREES.takeIf { syntaxTrees },
                    )
            )
                .joinToString(",")
    }

    private const val AST_GREP = "ast-grep"
    private const val TGREP = "tgrep"
    private const val UV = "uv"
    private const val SYNTAX_TREES = "syntax-trees"

    /** Where npm and the tgrep and uv steps put their programs. */
    private val AST_GREP_PATHS = listOf("usr/local/bin/ast-grep", "usr/bin/ast-grep")
    private val TGREP_PATHS = listOf("usr/local/bin/tgrep")
    private val UV_PATHS = listOf("usr/local/bin/uv")
    private val SYNTAX_TREES_PATHS = listOf("${GuestSearchTools.SYNTAX_TREES_HOME.trimStart('/')}/${GuestSearchTools.SYNTAX_TREES_MARKER}")

    /** How long a failed or skipped attempt waits before the next app start tries again. */
    const val RETRY_AFTER_MILLIS: Long = 24L * 60 * 60 * 1000

    /** Long enough for a slow connection to fetch a few packages, short enough not to hold apk's lock for long. */
    const val TIMEOUT_MINUTES: Long = 15

    fun requiredPackages(flavor: Flavor): List<String> =
        when (flavor) {
            Flavor.ALPINE -> LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES
            // gh is the optional toolchain's, from its own repository; it is never required.
            Flavor.DEBIAN -> DebianRootfsInstaller.REQUIRED_RUNTIME_PACKAGES.filterNot { it == "gh" }
        }

    /**
     * What [rootfs] lacks, or null when its package record cannot be read (a link, an unknown
     * architecture, an environment this code does not recognise): nothing is installed then,
     * rather than guessing and reinstalling on every start.
     */
    fun missing(
        rootfs: File,
        flavor: Flavor,
        abi: String,
    ): Missing? {
        val installed: (String) -> Boolean =
            when (flavor) {
                Flavor.ALPINE -> {
                    val world = alpineWorld(rootfs) ?: return null
                    world::contains
                }
                Flavor.DEBIAN -> {
                    val arch = debianArchitecture(abi) ?: return null
                    if (!isDirectory(rootfs, "var/lib/dpkg/info")) return null
                    val unpacked: (String) -> Boolean = { name -> dpkgUnpacked(rootfs, name, arch) }
                    unpacked
                }
            }
        return Missing(
            packages = requiredPackages(flavor).filterNot(installed),
            astGrep = installed("npm") && AST_GREP_PATHS.none { exists(rootfs, it) },
            tgrep = tgrepArchitecture(abi) != null && TGREP_PATHS.none { exists(rootfs, it) },
            uv = uvTarget(flavor, abi) != null && UV_PATHS.none { exists(rootfs, it) },
            syntaxTrees = syntaxTreesTarget(flavor, abi) != null && SYNTAX_TREES_PATHS.none { exists(rootfs, it) },
        )
    }

    /** The guest shell command that installs [missing]; every step is best effort and the command always succeeds. */
    fun script(
        flavor: Flavor,
        missing: Missing,
    ): String {
        val packages = missing.packages.joinToString(" ")
        val install =
            when {
                missing.packages.isEmpty() -> ""
                // --update-cache: an old environment's cached index can name versions the mirror has dropped.
                flavor == Flavor.ALPINE ->
                    " && { /sbin/apk --cache-dir /var/cache/apk add --update-cache $packages && " +
                        "/usr/sbin/update-ca-certificates; true; }"
                else ->
                    " && { apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -q " +
                        "--no-install-recommends $packages; rm -rf /var/lib/apt/lists/*; true; }"
            }
        val environment =
            when (flavor) {
                Flavor.ALPINE -> "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin && "
                Flavor.DEBIAN -> DebianRootfsInstaller.GUEST_ENV
            }
        return environment + "true" + install +
            (if (missing.astGrep) GuestSearchTools.astGrepStep(listOf("npm")) else "") +
            (if (missing.tgrep) GuestSearchTools.tgrepStep() else "") +
            (if (missing.uv) GuestSearchTools.uvStep(flavor) else "") +
            (if (missing.syntaxTrees) syntaxStep(flavor) else "")
    }

    /** Nothing waits for the check, so its download may take longer than that of a first install. */
    private fun syntaxStep(flavor: Flavor): String =
        GuestSearchTools.syntaxStep(flavor, GuestSearchTools.SYNTAX_TREES_UPDATE_TIMEOUT_SECONDS)

    /** Debian's name for [abi], as in dpkg's multi-arch file names. */
    fun debianArchitecture(abi: String): String? =
        when (abi) {
            "arm64-v8a" -> "arm64"
            "x86_64" -> "amd64"
            else -> null
        }

    /** The `uname -m` tgrep is published for on [abi]. */
    fun tgrepArchitecture(abi: String): String? = machine(abi)?.takeIf { it in GuestSearchTools.TGREP_SHA256 }

    /** The uv release target for [flavor] on [abi] (`aarch64-unknown-linux-musl`), or null where none is published. */
    fun uvTarget(
        flavor: Flavor,
        abi: String,
    ): String? {
        val arch = machine(abi) ?: return null
        if (arch !in GuestSearchTools.uvSha256(flavor)) return null
        val libc = if (flavor == Flavor.ALPINE) "musl" else "gnu"
        return "$arch-unknown-linux-$libc"
    }

    /**
     * The archive the syntax trees come from for [flavor] on [abi] (`syntax-trees-v2-musl-aarch64`), or null
     * where none is built.
     */
    fun syntaxTreesTarget(
        flavor: Flavor,
        abi: String,
    ): String? {
        val arch = machine(abi) ?: return null
        if (arch !in GuestSearchTools.syntaxSha256(flavor)) return null
        val libc = if (flavor == Flavor.ALPINE) "musl" else "gnu"
        return "${GuestSearchTools.SYNTAX_TREES_MARKER}-$libc-$arch"
    }

    /** The `uname -m` name of [abi], where tgrep and uv are published. */
    private fun machine(abi: String): String? =
        when (abi) {
            "arm64-v8a" -> "aarch64"
            "x86_64" -> "x86_64"
            else -> null
        }

    /** Package names in `/etc/apk/world`, without version or repository constraints (`fd>=9`, `foo@edge`). */
    internal fun alpineWorld(rootfs: File): Set<String>? {
        val text = runCatching { GuestFiles.readText(rootfs, "etc/apk/world", WORLD_MAX_BYTES) }.getOrNull() ?: return null
        return text
            .split(Regex("\\s+"))
            .map { it.substringBefore('@').split('<', '>', '=', '~').first() }
            .filter(String::isNotEmpty)
            .toSet()
    }

    private fun dpkgUnpacked(
        rootfs: File,
        name: String,
        arch: String,
    ): Boolean =
        GuestFiles.isRegularFile(rootfs, "var/lib/dpkg/info/$name.list") ||
            GuestFiles.isRegularFile(rootfs, "var/lib/dpkg/info/$name:$arch.list")

    private fun isDirectory(
        rootfs: File,
        relativePath: String,
    ): Boolean = Files.isDirectory(File(rootfs, relativePath).toPath(), LinkOption.NOFOLLOW_LINKS)

    /** True for a file or a link (npm links its programs, often to an absolute guest path the host cannot resolve). */
    private fun exists(
        rootfs: File,
        relativePath: String,
    ): Boolean = Files.exists(File(rootfs, relativePath).toPath(), LinkOption.NOFOLLOW_LINKS)

    private const val WORLD_MAX_BYTES = 256L * 1024

    /**
     * When each environment last tried, so an attempt that cannot succeed (offline, a mirror down, a
     * package the guest's release does not have) runs at most once a day instead of on every start.
     * A new app version, or a different set of missing tools, tries again at once.
     */
    class Attempts(
        private val file: File,
    ) {
        fun due(
            flavor: Flavor,
            signature: String,
            now: Long,
        ): Boolean {
            val (lastSignature, at) = read()[flavor] ?: return true
            if (lastSignature != signature) return true
            // A clock set back would otherwise hold the retry off until it catches up.
            return now < at || now - at >= RETRY_AFTER_MILLIS
        }

        fun record(
            flavor: Flavor,
            signature: String,
            now: Long,
        ) = write(read() + (flavor to (signature to now)))

        fun clear(flavor: Flavor) {
            val entries = read()
            if (flavor in entries) write(entries - flavor)
        }

        private fun read(): Map<Flavor, Pair<String, Long>> =
            runCatching { file.readLines() }
                .getOrDefault(emptyList())
                .mapNotNull { line ->
                    val parts = line.split('\t')
                    val flavor = Flavor.entries.firstOrNull { it.name == parts.getOrNull(0) } ?: return@mapNotNull null
                    val at = parts.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null
                    flavor to (parts[1] to at)
                }.toMap()

        private fun write(entries: Map<Flavor, Pair<String, Long>>) {
            if (entries.isEmpty()) {
                file.delete()
                return
            }
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(entries.entries.joinToString("") { (flavor, value) -> "${flavor.name}\t${value.first}\t${value.second}\n" })
            if (!temporary.renameTo(file)) {
                file.delete()
                temporary.renameTo(file)
            }
        }
    }
}
