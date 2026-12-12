package com.yugahashimoto.andcode.runtime.local

/**
 * The search tools the guest gets beyond its package manager's.
 *
 * - ast-grep, for syntax-aware search (the and-code-files MCP server's `files_structural_search`).
 *   Alpine's own ast-grep package is old and not confirmed for every architecture, and Debian
 *   bookworm has none, so it comes from npm, whose `@ast-grep/cli` ships prebuilt binaries for arm64
 *   and x86_64 on both musl and glibc.
 * - tgrep, Microsoft's trigram-indexed grep, which backs the files server's `files_search` and
 *   `files_find_references` (ripgrep stays the fallback). No distribution packages it, so the
 *   official static musl release is downloaded and checked against the SHA-256 pinned here; the
 *   same binary runs on Alpine and Debian.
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

    /** SHA-256 of each release archive, from the release's own checksums.txt. */
    val TGREP_SHA256 =
        mapOf(
            "aarch64" to "4d1cf675791e6ed7352c88b99c36bb99552e8551ad5be2e0b84f42f14f7df68c",
            "x86_64" to "9d6966e6234243f9afc05d8e9c6644acbcc4c8f8b0d910c378adacc5921803b1",
        )

    private const val TGREP_INSTALL_TIMEOUT_SECONDS = 300

    /**
     * The shell step appended to a package install that installs tgrep into /usr/local/bin for the
     * guest's architecture. Best effort like [astGrepStep]: an unknown architecture, no network or a
     * digest mismatch skips it, and the files server then searches with ripgrep.
     */
    fun tgrepStep(): String {
        val digests = TGREP_SHA256.entries.joinToString(" ") { (arch, sha) -> "$arch) s=$sha;;" }
        val url =
            "https://github.com/microsoft/tgrep/releases/download/$TGREP_VERSION/" +
                "tgrep-$TGREP_VERSION-\$a-unknown-linux-musl.tar.gz"
        return " && { a=\$(uname -m); s=; case \"\$a\" in $digests esac; d=; " +
            "[ -n \"\$s\" ] && d=\$(mktemp -d) && " +
            "timeout $TGREP_INSTALL_TIMEOUT_SECONDS curl -fsSL -o \"\$d/tgrep.tar.gz\" \"$url\" && " +
            "echo \"\$s  \$d/tgrep.tar.gz\" | sha256sum -c - >/dev/null 2>&1 && " +
            "tar -xzf \"\$d/tgrep.tar.gz\" -C \"\$d\" && install -m 755 \"\$d/tgrep\" /usr/local/bin/tgrep; " +
            "[ -n \"\$d\" ] && rm -rf \"\$d\"; true; }"
    }
}
