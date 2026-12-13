package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * The language servers behind the files MCP server's code navigation, as one optional install.
 *
 * The server runs whichever program it finds for a file's language and, finding none, lists every
 * definition by name. Nothing installed them: a runtime had pyright, gopls or clangd only when the
 * user had added them. This is that install, started by the user from Local runtime or the
 * first-run guide because of what it downloads, into the shared Alpine sandbox that OpenCode,
 * Claude Code and Codex run in. Antigravity's Debian environment is left out: Debian 12 packages
 * neither rust-analyzer nor lua-language-server, so the same set cannot be had there.
 *
 * - Alpine's repositories: gopls, rust-analyzer with cargo and the Rust sources it reads a
 *   workspace with, lua-language-server, clangd, npm, and the JDK the Kotlin server runs on.
 * - npm, pinned: pyright and typescript-language-server, with the TypeScript they work with.
 * - kotlin-language-server, which no distribution packages: the upstream release archive, checked
 *   against the SHA-256 pinned here.
 *
 * Unlike ast-grep and tgrep these are what the user asked for, so a step that fails fails the
 * install it belongs to instead of being skipped.
 */
internal object GuestLanguageServers {
    /** Pinned so every install gets the same servers. */
    const val PYRIGHT_NPM_PACKAGE = "pyright@1.1.414"
    const val TYPESCRIPT_LANGUAGE_SERVER_NPM_PACKAGE = "typescript-language-server@6.1.0"
    const val TYPESCRIPT_NPM_PACKAGE = "typescript@5.9.2"

    /** Alpine's own servers, and what they need to run. */
    val ALPINE_PACKAGES =
        listOf(
            "cargo",
            "clang22-extra-tools",
            "gopls",
            "lua-language-server",
            "npm",
            "openjdk17-jre-headless",
            "rust-analyzer",
        )

    const val KOTLIN_VERSION = "1.3.13"

    /** Of the release's `server.zip`, which is the same on every architecture: it holds jars. */
    const val KOTLIN_SHA256 = "4fe7d71d087b307c7869036171bd9d8c6a4284cd7c25b89098b0a24eb2d9b6d2"

    const val KOTLIN_URL = "https://github.com/fwcd/kotlin-language-server/releases/download/$KOTLIN_VERSION/server.zip"

    /** Long enough for a slow connection to fetch the lot, which is about half a gigabyte to download. */
    const val TIMEOUT_MINUTES: Long = 30

    private const val KOTLIN_HOME = "/opt/kotlin-language-server"
    private const val KOTLIN_JAVA = "/usr/lib/jvm/java-17-openjdk/bin/java"
    private const val KOTLIN_MAIN_CLASS = "org.javacs.kt.MainKt"
    private const val KOTLIN_LAUNCHER = "usr/local/bin/kotlin-language-server"
    private const val KOTLIN_DOWNLOAD_DIR = "/opt/kotlin-language-server.download"

    /**
     * The programs the files server runs: one per language family it knows, and the alternatives
     * it accepts. Keep in step with `SERVERS` in andcode-files-lsp.py.
     */
    internal val PROGRAMS =
        listOf(
            "pyright-langserver",
            "basedpyright-langserver",
            "pylsp",
            "jedi-language-server",
            "typescript-language-server",
            "vtsls",
            "gopls",
            "rust-analyzer",
            "clangd",
            "kotlin-language-server",
            "solargraph",
            "ruby-lsp",
            "lua-language-server",
            "sourcekit-lsp",
            "dart",
            "zls",
        )

    /** Where npm and a package manager put a program in the guest. */
    private val SYSTEM_PROGRAM_DIRS = listOf("usr/local/bin", "usr/bin")

    /** The home folders the files server looks in as well; keep in step with its `HOME_BIN_DIRS`. */
    internal val HOME_PROGRAM_DIRS = listOf(".local/bin", "go/bin", ".cargo/bin", ".npm-global/bin", ".bun/bin")

    /** The guest's own `PATH`, as its login shell sets it. */
    private const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /**
     * The shell command that installs the servers into the Alpine guest it runs in, as root. Each
     * step runs only when the one before it succeeded, and the command's status is that of the
     * first one to fail. [path] is what the steps look their programs up in.
     */
    fun script(path: String = GUEST_PATH): String = "export PATH=$path && ${apkStep()} && ${npmStep()} && ${kotlinStep()}"

    /** Alpine's servers from its own repositories, with everything they depend on. */
    internal fun apkStep(): String = "apk --cache-dir /var/cache/apk add ${ALPINE_PACKAGES.joinToString(" ")}"

    /** pyright and typescript-language-server, into npm's global folder: `/usr/local/bin` on Alpine. */
    internal fun npmStep(): String =
        "npm install -g --no-fund --no-audit $PYRIGHT_NPM_PACKAGE $TYPESCRIPT_LANGUAGE_SERVER_NPM_PACKAGE $TYPESCRIPT_NPM_PACKAGE"

    /**
     * kotlin-language-server from its release archive, unpacked only once its digest has been
     * checked. The archive lands in a folder of AndCode's own that is emptied first, so one a
     * killed install left behind is gone by the next.
     */
    internal fun kotlinStep(): String =
        "{ d=$KOTLIN_DOWNLOAD_DIR && rm -rf \"\$d\" && mkdir -p \"\$d\" && " +
            "curl -fsSL -o \"\$d/server.zip\" \"$KOTLIN_URL\" && " +
            "echo \"$KOTLIN_SHA256  \$d/server.zip\" | sha256sum -c - >/dev/null 2>&1 && " +
            "rm -rf $KOTLIN_HOME && python3 -m zipfile -e \"\$d/server.zip\" $KOTLIN_HOME; " +
            "r=\$?; rm -rf \"\$d\"; exit \$r; }"

    /**
     * AndCode's launcher, in place of the archive's own. That one runs whichever `java` the
     * guest's PATH or JAVA_HOME names; this one the JDK AndCode installed, so a JDK the user adds
     * later (one that does not start under PRoot, say) cannot take the server down with it.
     */
    fun kotlinLauncher(): String =
        "#!/bin/sh\n" +
            "exec $KOTLIN_JAVA -DkotlinLanguageServer.version=$KOTLIN_VERSION " +
            "\$JAVA_OPTS \$KOTLIN_LANGUAGE_SERVER_OPTS -classpath '$KOTLIN_HOME/server/lib/*' $KOTLIN_MAIN_CLASS \"\$@\"\n"

    /** Puts [kotlinLauncher] where the files server looks for the program. */
    fun installKotlinLauncher(rootfs: File) {
        GuestFiles.write(rootfs, KOTLIN_LAUNCHER, kotlinLauncher(), GuestFiles.EXECUTABLE)
    }

    /**
     * Whether any of [PROGRAMS] is in [rootfs]: what AndCode installed, or what the user did. The
     * Settings switch asks for the download only when there is nothing to run.
     */
    fun anyInstalled(rootfs: File): Boolean =
        (SYSTEM_PROGRAM_DIRS + HOME_PROGRAM_DIRS.map { "root/$it" }).any { directory ->
            // Most of the home folders are not there at all; one look saves a check per program.
            File(rootfs, directory).isDirectory && PROGRAMS.any { exists(rootfs, "$directory/$it") }
        }

    /** True for a file or a link: npm links its programs, often to a guest path the host cannot resolve. */
    private fun exists(
        rootfs: File,
        relativePath: String,
    ): Boolean = Files.exists(File(rootfs, relativePath).toPath(), LinkOption.NOFOLLOW_LINKS)
}
