package com.yugahashimoto.andcode.runtime.local

/**
 * The search tools the guest gets beyond its package manager's: ast-grep, for syntax-aware search
 * (the and-code-files MCP server's `files_structural_search`). Alpine's own ast-grep package is old
 * and not confirmed for every architecture, and Debian bookworm has none, so it comes from npm, whose
 * `@ast-grep/cli` ships prebuilt binaries for arm64 and x86_64 on both musl and glibc.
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
}
