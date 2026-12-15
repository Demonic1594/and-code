package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

class GuestDefaultJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `java runs JDK 17 once pinned, though java-common had made JDK 21 the default`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK, JDK_21), default = JDK_21)

        pinDefaultJvm(rootfs)

        assertEquals(PINNED_JDK, link(rootfs, FORCED_JVM))
        assertEquals(FORCED_JVM, link(rootfs, DEFAULT_JVM))
        assertEquals(jvm(rootfs).resolve("$PINNED_JDK/bin/java").toRealPath(), File(rootfs, "usr/bin/java").toPath().toRealPath())
    }

    @Test
    fun `a forced-jvm already there is kept, and default-jvm follows it`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK, JDK_21), default = PINNED_JDK)
        Files.createSymbolicLink(jvm(rootfs).resolve(FORCED_JVM), Paths.get(JDK_21))

        pinDefaultJvm(rootfs)

        assertEquals(JDK_21, link(rootfs, FORCED_JVM))
        assertEquals(FORCED_JVM, link(rootfs, DEFAULT_JVM))
    }

    @Test
    fun `without JDK 17 nothing changes`() {
        val rootfs = sandbox(jdks = listOf(JDK_21), default = JDK_21)

        pinDefaultJvm(rootfs)

        assertFalse(Files.exists(jvm(rootfs).resolve(FORCED_JVM), LinkOption.NOFOLLOW_LINKS))
        assertEquals(JDK_21, link(rootfs, DEFAULT_JVM))
    }

    @Test
    fun `a JDK 17 folder without a java in it is not pinned`() {
        val rootfs = sandbox(jdks = listOf(JDK_21), default = JDK_21)
        File(jvm(rootfs).toFile(), "$PINNED_JDK/lib").mkdirs()

        pinDefaultJvm(rootfs)

        assertFalse(Files.exists(jvm(rootfs).resolve(FORCED_JVM), LinkOption.NOFOLLOW_LINKS))
        assertEquals(JDK_21, link(rootfs, DEFAULT_JVM))
    }

    @Test
    fun `a sandbox without any JDK is left as it is`() {
        val rootfs = temporaryFolder.newFolder("rootfs")

        pinDefaultJvm(rootfs)

        assertFalse(File(rootfs, "usr").exists())
    }

    @Test
    fun `a forced-jvm that names no JDK leaves default-jvm alone`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK, JDK_21), default = JDK_21)
        Files.createSymbolicLink(jvm(rootfs).resolve(FORCED_JVM), Paths.get("java-11-openjdk"))

        pinDefaultJvm(rootfs)

        assertEquals("java-11-openjdk", link(rootfs, FORCED_JVM))
        assertEquals(JDK_21, link(rootfs, DEFAULT_JVM))
    }

    @Test
    fun `a default-jvm that is not a link is left alone`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK), default = null)
        val folder = File(jvm(rootfs).toFile(), DEFAULT_JVM).apply { mkdirs() }

        pinDefaultJvm(rootfs)

        assertTrue(folder.isDirectory && !Files.isSymbolicLink(folder.toPath()))
        assertEquals(PINNED_JDK, link(rootfs, FORCED_JVM))
    }

    @Test
    fun `a missing default-jvm is made`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK), default = null)

        pinDefaultJvm(rootfs)

        assertEquals(FORCED_JVM, link(rootfs, DEFAULT_JVM))
    }

    @Test
    fun `pinning again changes nothing and leaves no staged link behind`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK, JDK_21), default = JDK_21)
        pinDefaultJvm(rootfs)
        val links = listOf(DEFAULT_JVM, FORCED_JVM).map { name -> identity(rootfs, name) }

        pinDefaultJvm(rootfs)

        assertEquals(listOf(DEFAULT_JVM, FORCED_JVM, PINNED_JDK, JDK_21).sorted(), jvm(rootfs).toFile().list()!!.sorted())
        assertEquals(links, listOf(DEFAULT_JVM, FORCED_JVM).map { name -> identity(rootfs, name) })
    }

    @Test
    fun `a staged link a stopped pin left behind is replaced`() {
        val rootfs = sandbox(jdks = listOf(PINNED_JDK, JDK_21), default = JDK_21)
        Files.createSymbolicLink(jvm(rootfs).resolve("$DEFAULT_JVM.andcode-new"), Paths.get(JDK_21))

        pinDefaultJvm(rootfs)

        assertEquals(FORCED_JVM, link(rootfs, DEFAULT_JVM))
        assertEquals(listOf(DEFAULT_JVM, FORCED_JVM, PINNED_JDK, JDK_21).sorted(), jvm(rootfs).toFile().list()!!.sorted())
    }

    /**
     * An Alpine rootfs with [jdks] under `/usr/lib/jvm`, `default-jvm` linked to [default] as java-common
     * leaves it (none when null), and java-common's `/usr/bin/java`.
     */
    private fun sandbox(
        jdks: List<String>,
        default: String?,
    ): File {
        val rootfs = temporaryFolder.newFolder("rootfs")
        jdks.forEach { jdk -> File(rootfs, "usr/lib/jvm/$jdk/bin/java").apply { parentFile!!.mkdirs() }.writeText(jdk) }
        if (default != null) Files.createSymbolicLink(jvm(rootfs).resolve(DEFAULT_JVM), Paths.get(default))
        File(rootfs, "usr/bin").mkdirs()
        Files.createSymbolicLink(File(rootfs, "usr/bin/java").toPath(), Paths.get("../lib/jvm/default-jvm/bin/java"))
        return rootfs
    }

    private fun jvm(rootfs: File): Path = File(rootfs, "usr/lib/jvm").toPath()

    private fun link(
        rootfs: File,
        name: String,
    ): String = Files.readSymbolicLink(jvm(rootfs).resolve(name)).toString()

    /** The link's own file, which a replacement would change even when it names the same target. */
    private fun identity(
        rootfs: File,
        name: String,
    ): Any? = Files.readAttributes(jvm(rootfs).resolve(name), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    private companion object {
        const val JDK_21 = "java-21-openjdk"
    }
}
