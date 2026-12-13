package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class GuestLanguageServersTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `Alpine's packages are the servers and what they need to run, none of them part of the base runtime`() {
        assertEquals(
            listOf("cargo", "clang22-extra-tools", "gopls", "lua-language-server", "npm", "openjdk17-jre-headless", "rust-analyzer"),
            GuestLanguageServers.ALPINE_PACKAGES,
        )
        assertTrue(
            LocalRuntimeInstaller.REQUIRED_RUNTIME_PACKAGES.intersect(GuestLanguageServers.ALPINE_PACKAGES.toSet()).isEmpty(),
        )
    }

    @Test
    fun `every server is pinned, so an install is the same on every phone and every day`() {
        assertEquals("pyright@1.1.414", GuestLanguageServers.PYRIGHT_NPM_PACKAGE)
        assertEquals("typescript-language-server@6.1.0", GuestLanguageServers.TYPESCRIPT_LANGUAGE_SERVER_NPM_PACKAGE)
        assertEquals("typescript@5.9.2", GuestLanguageServers.TYPESCRIPT_NPM_PACKAGE)
        assertEquals("1.3.13", GuestLanguageServers.KOTLIN_VERSION)
        assertEquals("4fe7d71d087b307c7869036171bd9d8c6a4284cd7c25b89098b0a24eb2d9b6d2", GuestLanguageServers.KOTLIN_SHA256)
        assertEquals("https://github.com/fwcd/kotlin-language-server/releases/download/1.3.13/server.zip", GuestLanguageServers.KOTLIN_URL)
    }

    @Test
    fun `the command adds the packages, then the npm servers, then the Kotlin server, on the path it is given`() {
        assertEquals(
            "export PATH=/stubbed:/bin && " +
                "apk --cache-dir /var/cache/apk add ${GuestLanguageServers.ALPINE_PACKAGES.joinToString(" ")} && " +
                "npm install -g --no-fund --no-audit ${GuestLanguageServers.PYRIGHT_NPM_PACKAGE} " +
                "${GuestLanguageServers.TYPESCRIPT_LANGUAGE_SERVER_NPM_PACKAGE} ${GuestLanguageServers.TYPESCRIPT_NPM_PACKAGE} && " +
                "{ d=/opt/kotlin-language-server.download && rm -rf \"\$d\" && mkdir -p \"\$d\" && " +
                "curl -fsSL -o \"\$d/server.zip\" \"${GuestLanguageServers.KOTLIN_URL}\" && " +
                "echo \"${GuestLanguageServers.KOTLIN_SHA256}  \$d/server.zip\" | sha256sum -c - >/dev/null 2>&1 && " +
                "rm -rf /opt/kotlin-language-server && python3 -m zipfile -e \"\$d/server.zip\" /opt/kotlin-language-server; " +
                "r=\$?; rm -rf \"\$d\"; exit \$r; }",
            GuestLanguageServers.script("/stubbed:/bin"),
        )
        assertEquals(
            "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin && ",
            GuestLanguageServers.script().substringBefore("apk "),
        )
    }

    @Test
    fun `the Kotlin server replaces the one there only after its archive matched the pinned digest`() {
        val step = GuestLanguageServers.kotlinStep()
        assertTrue(step, step.contains("echo \"${GuestLanguageServers.KOTLIN_SHA256}  \$d/server.zip\" | sha256sum -c -"))
        val cleared = step.indexOf("rm -rf \"\$d\"")
        val downloaded = step.indexOf("curl -fsSL")
        val checked = step.indexOf("sha256sum -c -")
        val replaced = step.indexOf("rm -rf /opt/kotlin-language-server")
        // The folder a killed install left behind goes before anything is downloaded into it.
        assertTrue(step, cleared in 0 until downloaded)
        assertTrue(step, downloaded < checked)
        assertTrue(step, checked < replaced)
        assertTrue(step, replaced < step.indexOf("python3 -m zipfile -e"))
    }

    @Test
    fun `each step runs only after the one before it succeeded, and the command fails with the first that did not`() {
        assumeTrue("needs sh", File("/bin/sh").canExecute())

        data class Case(
            /** What each stub exits with; a stub not named succeeds. */
            val exits: Map<String, Int>,
            /** The stubs called, in order. */
            val calls: List<String>,
            val succeeds: Boolean,
        )

        listOf(
            Case(mapOf(), listOf("apk", "npm", "rm", "mkdir", "curl", "sha256sum", "rm", "python3", "rm"), succeeds = true),
            Case(mapOf("apk" to 1), listOf("apk"), succeeds = false),
            Case(mapOf("npm" to 3), listOf("apk", "npm"), succeeds = false),
            Case(mapOf("curl" to 22), listOf("apk", "npm", "rm", "mkdir", "curl", "rm"), succeeds = false),
            Case(mapOf("sha256sum" to 1), listOf("apk", "npm", "rm", "mkdir", "curl", "sha256sum", "rm"), succeeds = false),
            Case(mapOf("python3" to 2), listOf("apk", "npm", "rm", "mkdir", "curl", "sha256sum", "rm", "python3", "rm"), succeeds = false),
        ).forEach { case ->
            val stubs = folder.newFolder()
            val log = File(stubs, "calls.log")
            val exit = { name: String -> "exit ${case.exits[name] ?: 0}" }

            fun stub(
                name: String,
                body: String,
            ) = File(stubs, name).apply {
                writeText("#!/bin/sh\necho $name >> '${log.path}'\n$body\n")
                setExecutable(true)
            }
            stub("apk", exit("apk"))
            stub("npm", exit("npm"))
            // Writes nothing: the folder it names is the device's own, and the digest check is stubbed too.
            stub("curl", "[ ${case.exits["curl"] ?: 0} = 0 ] || exit ${case.exits["curl"] ?: 0}")
            stub("sha256sum", "cat >/dev/null\n${exit("sha256sum")}")
            stub("python3", exit("python3"))
            // Nothing is removed or created for real: the folders named are the device's own.
            stub("rm", "true")
            stub("mkdir", "true")

            val output = File(stubs, "output.log")
            val process =
                ProcessBuilder("/bin/sh", "-c", GuestLanguageServers.script("${stubs.path}:/usr/bin:/bin"))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(output))
                    .start()
            // Waited for before anything is read: a hung step must not hang the test with it.
            assertTrue(output.readText(), process.waitFor(30, TimeUnit.SECONDS))
            val text = output.readText()
            assertEquals("${case.exits}: $text", case.succeeds, process.exitValue() == 0)
            assertEquals("${case.exits}: $text", case.calls, if (log.exists()) log.readLines() else emptyList())
        }
    }

    @Test
    fun `the Kotlin launcher runs the JDK AndCode installed, whichever java the guest points at`() {
        assertEquals(
            "#!/bin/sh\n" +
                "exec /usr/lib/jvm/java-17-openjdk/bin/java -DkotlinLanguageServer.version=1.3.13 " +
                "\$JAVA_OPTS \$KOTLIN_LANGUAGE_SERVER_OPTS -classpath '/opt/kotlin-language-server/server/lib/*' " +
                "org.javacs.kt.MainKt \"\$@\"\n",
            GuestLanguageServers.kotlinLauncher(),
        )
    }

    @Test
    fun `the launcher goes where the files server looks for it, executable, and replaces the one there`() {
        val rootfs = folder.newFolder("rootfs")
        val launcher = File(rootfs, "usr/local/bin/kotlin-language-server")
        launcher.parentFile.mkdirs()
        launcher.writeText("the archive's own launcher")

        GuestLanguageServers.installKotlinLauncher(rootfs)

        assertEquals(GuestLanguageServers.kotlinLauncher(), launcher.readText())
        assertTrue(launcher.canExecute())
    }

    @Test
    fun `a server counts wherever npm, a package manager or the user's home folders put it, and nothing else does`() {
        assertFalse(GuestLanguageServers.anyInstalled(folder.newFolder("rootfs")))

        val packaged = folder.newFolder("packaged")
        write(packaged, "usr/bin/gcc")
        assertFalse("a program that is no server", GuestLanguageServers.anyInstalled(packaged))
        write(packaged, "usr/bin/gopls")
        assertTrue(GuestLanguageServers.anyInstalled(packaged))

        // npm links its programs to a guest path the host cannot resolve: the link itself counts.
        val linked = folder.newFolder("linked")
        File(linked, "usr/local/bin").mkdirs()
        Files.createSymbolicLink(
            File(linked, "usr/local/bin/pyright-langserver").toPath(),
            File("/usr/lib/node_modules/pyright/langserver.index.js").toPath(),
        )
        assertTrue(GuestLanguageServers.anyInstalled(linked))

        val home = folder.newFolder("home")
        write(home, "root/.cargo/bin/rust-analyzer")
        assertTrue(GuestLanguageServers.anyInstalled(home))
    }

    private fun write(
        root: File,
        relativePath: String,
    ) = File(root, relativePath).apply {
        parentFile.mkdirs()
        writeText("program")
    }
}
