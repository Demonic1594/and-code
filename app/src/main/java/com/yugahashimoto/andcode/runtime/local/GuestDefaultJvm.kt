package com.yugahashimoto.andcode.runtime.local

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/** The JDK a plain `java` runs in the Alpine sandbox: the one AndCode installs and sets as `JAVA_HOME`. */
internal const val PINNED_JDK = "java-17-openjdk"

/** Alpine's override: while it exists, java-common points `default-jvm` at it instead of the newest JDK. */
internal const val FORCED_JVM = "forced-jvm"

/** What `/usr/bin/java`, `javac` and the rest of java-common's links go through. */
internal const val DEFAULT_JVM = "default-jvm"

/**
 * Keeps `java` in the Alpine [rootfs] on JDK 17, whatever other JDK a package brings in.
 *
 * Alpine's java-common points `/usr/lib/jvm/default-jvm`, and through it `/usr/bin/java`, at the newest
 * JDK installed, unless `/usr/lib/jvm/forced-jvm` exists, which it then follows. The `gradle` package
 * depends on `openjdk21`, and JDK 21 cannot start under Android's SELinux policy (its start-up check
 * makes a page next to its own thread's stack executable, which Android never allows; see
 * docs/LOCAL_RUNTIME.md). So a sandbox with the development tools ran JDK 21 for `java` and
 * failed, while JDK 17 was installed beside it. A `forced-jvm` link to JDK 17 keeps java-common on it
 * through later installs and upgrades, and `default-jvm` is pointed at that link here, so no package
 * has to run first.
 *
 * A `forced-jvm` that is already there is left alone, so one the user points at another JDK stays,
 * and so is a `default-jvm` that is not a link. Nothing happens without JDK 17; like java-common, a
 * JDK counts only when it has `bin/java`, so a folder a removed JDK left behind is not picked.
 * Idempotent and cheap, so it runs after the installer's own package installs and whenever the
 * runtime is opened, which repairs sandboxes set up before this. The links java-common made in
 * `/usr/bin` for a tool only JDK 21 has (`jwebserver`) dangle until its trigger next runs.
 */
internal fun pinDefaultJvm(rootfs: File) {
    // The runtime can be opened from several threads at once; they would share the staged link's name.
    synchronized(pinLock) {
        val jvm = File(rootfs, "usr/lib/jvm").toPath()
        val forced = jvm.resolve(FORCED_JVM)
        if (!Files.exists(forced, LinkOption.NOFOLLOW_LINKS)) {
            if (!hasJava(jvm.resolve(PINNED_JDK))) return
            replaceWithLink(forced, PINNED_JDK)
        }
        // A forced-jvm that names no JDK would leave java with nothing to run; java-common's own choice stays.
        if (!hasJava(forced)) return
        val default = jvm.resolve(DEFAULT_JVM)
        val isLink = Files.isSymbolicLink(default)
        if (isLink && Files.readSymbolicLink(default).toString() == FORCED_JVM) return
        if (!isLink && Files.exists(default, LinkOption.NOFOLLOW_LINKS)) return
        replaceWithLink(default, FORCED_JVM)
    }
}

private val pinLock = Any()

/** Whether [jdk] is a JDK java-common would choose: one with a `bin/java` to run. */
private fun hasJava(jdk: Path): Boolean = Files.isRegularFile(jdk.resolve("bin/java"))

/**
 * Makes [link] a relative symbolic link to [target] in one rename, so a `java` started meanwhile finds
 * either the old JDK or the new one, never no link at all.
 */
private fun replaceWithLink(
    link: Path,
    target: String,
) {
    val staged = link.resolveSibling("${link.fileName}.andcode-new")
    Files.deleteIfExists(staged)
    Files.createSymbolicLink(staged, Paths.get(target))
    try {
        Files.move(staged, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (error: IOException) {
        Files.deleteIfExists(staged)
        throw error
    }
}
