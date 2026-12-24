package com.yugahashimoto.andcode.runtime.local

import com.yugahashimoto.andcode.core.ProjectLinks

/**
 * The tools the guest gets beyond its package manager's.
 *
 * - ast-grep, for syntax-aware search (the and-code-files MCP server's `files_structural_search`).
 *   Alpine's own ast-grep package is old and not confirmed for every architecture, and Debian
 *   bookworm has none, so it comes from npm, whose `@ast-grep/cli` ships prebuilt binaries for arm64
 *   and x86_64 on both musl and glibc.
 * - tgrep, Microsoft's trigram-indexed grep, which backs the files server's `files_search` and
 *   `files_find_references` (ripgrep stays the fallback). No distribution packages it, so the
 *   official static musl release is downloaded and checked against the SHA-256 pinned here; the
 *   same binary runs on Alpine and Debian.
 * - uv, Astral's Python package manager. Its environments share one package cache, so agents stop
 *   building a private virtual environment for each task. No distribution package is pinned by
 *   version this way, so the official release is downloaded and checked against the SHA-256 pinned
 *   here: the musl build on Alpine, which is statically linked, and the glibc build on Debian.
 * - The syntax trees of the files server: tree-sitter and its grammars, the Python packages it reads
 *   a source file's definitions from. No distribution has them, PyPI has no musl arm64 build of
 *   several (the phone's guest), and a wheel built for one CPython loads in no other, so this
 *   repository's own workflow builds them for each guest and attaches them to a pre-release; the
 *   archive is downloaded and checked against the SHA-256 pinned here. Where they are missing the
 *   files server reads Kotlin by line patterns, as it did before.
 */
internal object GuestSearchTools {
    /** Pinned so every install gets the same ast-grep. */
    const val AST_GREP_NPM_PACKAGE = "@ast-grep/cli@0.51.3"

    /** Long enough for a slow mobile connection, short enough not to stall the whole install. */
    private const val AST_GREP_INSTALL_TIMEOUT_SECONDS = 300

    /**
     * The shell step appended to a package install that installs ast-grep, when [packages] bring
     * npm (the full development toolchain). Best effort: without a network or npm it is skipped and
     * the install still succeeds, because ast-grep is a convenience the files server reports missing.
     */
    fun astGrepStep(packages: List<String>): String =
        if ("npm" in packages) {
            " && { timeout $AST_GREP_INSTALL_TIMEOUT_SECONDS npm install -g --no-fund --no-audit " +
                "$AST_GREP_NPM_PACKAGE >/dev/null 2>&1 || true; }"
        } else {
            ""
        }

    /** Pinned so every install gets the same tgrep; bump the version and both digests together. */
    const val TGREP_VERSION = "v1.3.0"

    /** The two machines tgrep and uv are published for, by the name `uname -m` gives them. */
    private const val AARCH64 = "aarch64"
    private const val X86_64 = "x86_64"

    /** SHA-256 of each release archive, from the release's own checksums.txt. */
    val TGREP_SHA256 =
        mapOf(
            AARCH64 to "4d1cf675791e6ed7352c88b99c36bb99552e8551ad5be2e0b84f42f14f7df68c",
            X86_64 to "9d6966e6234243f9afc05d8e9c6644acbcc4c8f8b0d910c378adacc5921803b1",
        )

    /**
     * What each download step opens and closes with. The machine is asked for and its digest chosen
     * in a `case`; the download goes to a folder made for it; and whatever happened inside, the
     * command ends well and the folder is gone.
     */
    private const val BY_MACHINE = " && { a=\$(uname -m); s=; case \"\$a\" in "
    private const val AFTER_THE_DIGEST = " esac; d=; "
    private const val TO_A_FRESH_FOLDER = "[ -n \"\$s\" ] && d=\$(mktemp -d) && "
    private const val ENDING_WELL = "[ -n \"\$d\" ] && rm -rf \"\$d\"; true; }"

    private const val TGREP_INSTALL_TIMEOUT_SECONDS = 300

    /**
     * curl's own limits for the steps that download a release: the seconds it may take to open a
     * connection, and the speed in bytes per second it may not stay under for 30 seconds. They
     * come after the output file, so a stub in a test still finds it as curl's third argument.
     */
    private const val DOWNLOAD_GUARDS = "--connect-timeout 15 --speed-limit 1024 --speed-time 30"

    /**
     * The shell step appended to a package install that installs tgrep into /usr/local/bin for the
     * guest's architecture. Best effort like [astGrepStep]: an unknown architecture, no network or a
     * digest mismatch skips it, and the files server then searches with ripgrep.
     *
     * It prints nothing, and an installer that sees no output for ten minutes gives up, so a
     * connection that stalls costs it half a minute, not its timeout; see [DOWNLOAD_GUARDS].
     */
    fun tgrepStep(): String {
        val digests = digestArms(TGREP_SHA256)
        val url =
            "https://github.com/microsoft/tgrep/releases/download/$TGREP_VERSION/" +
                "tgrep-$TGREP_VERSION-\$a-unknown-linux-musl.tar.gz"
        return BY_MACHINE + digests + AFTER_THE_DIGEST +
            TO_A_FRESH_FOLDER +
            "timeout $TGREP_INSTALL_TIMEOUT_SECONDS curl -fsSL -o \"\$d/tgrep.tar.gz\" $DOWNLOAD_GUARDS \"$url\" && " +
            "echo \"\$s  \$d/tgrep.tar.gz\" | sha256sum -c - >/dev/null 2>&1 && " +
            "tar -xzf \"\$d/tgrep.tar.gz\" -C \"\$d\" && install -m 755 \"\$d/tgrep\" /usr/local/bin/tgrep; " +
            ENDING_WELL
    }

    /** Each machine's digest as the arm of a `case` that chooses by `uname -m`. */
    private fun digestArms(digests: Map<String, String>): String = digests.entries.joinToString(" ") { (arch, sha) -> "$arch) s=$sha;;" }

    /** Pinned so every install gets the same uv; bump the version and all four digests together. */
    const val UV_VERSION = "0.14.0"

    /** SHA-256 of each Alpine release archive, the musl build, from the release's own .sha256 files. */
    val UV_SHA256_MUSL =
        mapOf(
            AARCH64 to "b2e6fd5c9810c7a510850c23d53b673c46c38cbdf88c20c20a4e2f2fcc6c699c",
            X86_64 to "faea6f7a44be208b108a0356a889cad02491e558920276c8622cf8c9d2caca08",
        )

    /** SHA-256 of each Debian release archive, the glibc build, from the release's own .sha256 files. */
    val UV_SHA256_GNU =
        mapOf(
            AARCH64 to "8c02faed8eca1fba99194a9ee56c4795ff78d894bb28559cc2898257d7a88fef",
            X86_64 to "5ef099434875a9c9178db4c6d058b829f9b0619aaf9258ee38dec848acc216b9",
        )

    private const val UV_INSTALL_TIMEOUT_SECONDS = 240

    /** The digests of the uv archives built for [flavor]'s C library. */
    fun uvSha256(flavor: GuestToolUpdate.Flavor): Map<String, String> =
        when (flavor) {
            GuestToolUpdate.Flavor.ALPINE -> UV_SHA256_MUSL
            GuestToolUpdate.Flavor.DEBIAN -> UV_SHA256_GNU
        }

    /**
     * The shell step appended to a package install that installs uv and uvx into /usr/local/bin for
     * the guest's machine, from the release built for [flavor]'s C library. Best effort like
     * [tgrepStep]: an unknown machine, no network, a host that refuses the address or a digest
     * mismatch skips it, and the start-up check installs uv on a later day.
     *
     * The step prints nothing, and an installer that sees no output for ten minutes gives up on the
     * whole install, so neither download may fall silent for long: with [DOWNLOAD_GUARDS], curl
     * gives up on a connection it cannot open in 15 seconds and on a transfer that stays under
     * 1 KB/s for 30. The download as a whole has [UV_INSTALL_TIMEOUT_SECONDS], so that this step at
     * its slowest and tgrep's before it, 240 and 300, stay under that limit.
     */
    fun uvStep(flavor: GuestToolUpdate.Flavor): String {
        val libc = if (flavor == GuestToolUpdate.Flavor.ALPINE) "musl" else "gnu"
        val digests = digestArms(uvSha256(flavor))
        val url = "https://github.com/astral-sh/uv/releases/download/$UV_VERSION/uv-$UV_VERSION-\$a-unknown-linux-$libc.tar.gz"
        val unpacked = "\$d/uv-\$a-unknown-linux-$libc"
        return BY_MACHINE + digests + AFTER_THE_DIGEST +
            TO_A_FRESH_FOLDER +
            "timeout $UV_INSTALL_TIMEOUT_SECONDS curl -fsSL -o \"\$d/uv.tar.gz\" $DOWNLOAD_GUARDS \"$url\" && " +
            "echo \"\$s  \$d/uv.tar.gz\" | sha256sum -c - >/dev/null 2>&1 && " +
            "tar -xzf \"\$d/uv.tar.gz\" -C \"\$d\" && " +
            "install -m 755 \"$unpacked/uv\" /usr/local/bin/uv && " +
            "install -m 755 \"$unpacked/uvx\" /usr/local/bin/uvx; " +
            ENDING_WELL
    }

    /**
     * Pinned so every install gets the same syntax trees; bump it and all four digests together. The archives, the
     * marker in each and the release are all named by it. The versions of the packages stand in the marker's text.
     */
    const val SYNTAX_TREES_VERSION = "v2"

    /** The pre-release that .github/workflows/file-tools-deps.yml attaches the archives to. */
    const val SYNTAX_TREES_RELEASE = "file-tools-deps-$SYNTAX_TREES_VERSION"

    /** SHA-256 of each Alpine archive of that release, the musl build, from the release's own SHA256SUMS. */
    val SYNTAX_TREES_SHA256_MUSL =
        mapOf(
            AARCH64 to "85bfd47a4e476937875c3e35478fb4ba140428636fb8f600f67db195e0966a6d",
            X86_64 to "960a1a6f075535d94d11ca0d6d6a67cd45602f57e6699dfacd844a3e23c70ffc",
        )

    /** SHA-256 of each Debian archive, the glibc build, from the release's own SHA256SUMS. */
    val SYNTAX_TREES_SHA256_GNU =
        mapOf(
            AARCH64 to "2dfbb5a01c4fa53bae9743605022ffc0e030ec4d72a4f2904955fed3d1086ee2",
            X86_64 to "43dbe2c1e6f139beaf0ee518c7d72e31153150a8632b61dd64a192faef308fda",
        )

    /** Where an archive unpacks in the guest, and the file, last in the archive, whose presence says it unpacked whole. */
    const val SYNTAX_TREES_HOME = "/usr/local/lib/andcode/syntax"
    const val SYNTAX_TREES_MARKER = "syntax-trees-$SYNTAX_TREES_VERSION"

    /**
     * The archive is about 2.5 MB. The step prints nothing, and an installer that sees no output for
     * ten minutes gives up on the whole install: with tgrep's 300 and uv's 240 before it, 50 stays under that.
     */
    private const val SYNTAX_TREES_INSTALL_TIMEOUT_SECONDS = 50

    /** The same for the start-up check, which nothing waits for: enough at 11 KB/s. */
    const val SYNTAX_TREES_UPDATE_TIMEOUT_SECONDS = 240

    /** The digests of the archives built for [flavor]'s C library. */
    fun syntaxSha256(flavor: GuestToolUpdate.Flavor): Map<String, String> =
        when (flavor) {
            GuestToolUpdate.Flavor.ALPINE -> SYNTAX_TREES_SHA256_MUSL
            GuestToolUpdate.Flavor.DEBIAN -> SYNTAX_TREES_SHA256_GNU
        }

    /**
     * The shell step appended to a package install that unpacks the syntax trees into [SYNTAX_TREES_HOME]
     * for the guest's machine, from the archive built for [flavor]'s C library. Best effort like
     * [uvStep]: an unknown machine, no network or a digest mismatch skips it, and the files server reads
     * Kotlin by line pattern until the start-up check installs it on a later day. The archive unpacks beside
     * [SYNTAX_TREES_HOME] and takes its place, by a rename, only when all of it is there: with no space left, or
     * stopped on the way, the packages of an earlier release stay and keep working, and no half of a library is
     * ever loaded. Stopped just between the two renames, they are put back by the next run.
     * Nothing in the archive runs in the guest but the files server's own Python importing it.
     */
    fun syntaxStep(
        flavor: GuestToolUpdate.Flavor,
        timeoutSeconds: Int = SYNTAX_TREES_INSTALL_TIMEOUT_SECONDS,
    ): String {
        val libc = if (flavor == GuestToolUpdate.Flavor.ALPINE) "musl" else "gnu"
        val digests = digestArms(syntaxSha256(flavor))
        val archive = "$SYNTAX_TREES_MARKER-$libc-\$a"
        val url = "${ProjectLinks.GITHUB_RELEASES}/download/$SYNTAX_TREES_RELEASE/$archive.tar.gz"
        val beside = "$SYNTAX_TREES_HOME.new"
        val before = "$SYNTAX_TREES_HOME.old"
        return BY_MACHINE + digests + AFTER_THE_DIGEST +
            TO_A_FRESH_FOLDER +
            "timeout $timeoutSeconds curl -fsSL -o \"\$d/syntax.tar.gz\" $DOWNLOAD_GUARDS \"$url\" && " +
            "echo \"\$s  \$d/syntax.tar.gz\" | sha256sum -c - >/dev/null 2>&1 && " +
            "{ { [ -e $SYNTAX_TREES_HOME ] || [ ! -e $before ] || mv $before $SYNTAX_TREES_HOME; } && " +
            "rm -rf $beside $before && install -d $beside && tar -xzf \"\$d/syntax.tar.gz\" -C $beside && " +
            "{ [ ! -e $SYNTAX_TREES_HOME ] || mv $SYNTAX_TREES_HOME $before; } && " +
            "{ mv $beside $SYNTAX_TREES_HOME || mv $before $SYNTAX_TREES_HOME; }; rm -rf $beside $before; }; " +
            ENDING_WELL
    }
}
