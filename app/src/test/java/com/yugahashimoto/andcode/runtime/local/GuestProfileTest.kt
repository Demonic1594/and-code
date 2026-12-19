package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class GuestProfileTest {
    @get:Rule
    val temp = TemporaryFolder()

    // One folder per test: JUnit makes a new instance of the class for each.
    private val rootfs: File by lazy { temp.newFolder() }

    private val profile: File get() = File(rootfs, LOGIN_PROFILE)

    private val older: String get() = "export HOME=/root\nexport PATH=$LEGACY_GUEST_AGENT_PATH\nexport TMPDIR=/tmp\n"

    /** What a profile gains on a start that brings it up to date: a line for each folder the tools keep. */
    private val toolLines: String get() = GUEST_TOOL_FOLDERS.entries.joinToString("") { "${guestExport(it.key, it.value)}\n" }

    private fun exported(): List<String> =
        profile.readLines().filter { it.startsWith("export ") }.map { it.substringAfter("export ").substringBefore('=') }

    private fun writeProfile(text: String) {
        profile.parentFile?.mkdirs()
        profile.writeText(text)
    }

    @Test
    fun `an older environment's profile is brought up to date, its PATH first, then the folders the tools keep`() {
        writeProfile(older)

        assertTrue(updateGuestProfile(rootfs))
        assertEquals("export HOME=/root\nexport PATH=$GUEST_AGENT_PATH\nexport TMPDIR=/tmp\n" + toolLines, profile.readText())
        assertFalse("a second start finds nothing to do", updateGuestProfile(rootfs))
    }

    @Test
    fun `a PATH the user wrote into the profile is left alone`() {
        val own = "export PATH=/opt/mine/bin:/usr/bin:/bin\n"
        writeProfile(own)

        assertTrue("the folders the tools keep are still added", updateGuestProfile(rootfs))
        assertEquals(own + toolLines, profile.readText())
    }

    @Test
    fun `a folder the user named in the profile keeps its line, and each tool is exported once`() {
        writeProfile(older + "export CARGO_HOME=/sdcard/cargo\n")

        assertTrue(updateGuestProfile(rootfs))

        assertEquals(listOf("export CARGO_HOME=/sdcard/cargo"), profile.readLines().filter { it.startsWith("export CARGO_HOME=") })
        assertEquals(GUEST_TOOL_FOLDERS.keys, exported().toSet().intersect(GUEST_TOOL_FOLDERS.keys))
        assertEquals("no name twice", exported().size, exported().toSet().size)
    }

    @Test
    fun `a line that exports a folder counts wherever it is indented`() {
        val own = "if true; then\n    export CARGO_HOME=/sdcard/cargo\nfi\n"

        assertEquals(1, withToolExports(own).lines().count { it.trimStart().startsWith("export CARGO_HOME=") })
    }

    @Test
    fun `a line that exports several folders at once names each, as one spaced with a tab does`() {
        val own = "export CARGO_HOME=/sdcard/cargo ANDROID_HOME=/sdcard/sdk\nexport\tPIP_CACHE_DIR=/sdcard/pip\n"

        val profile = withToolExports(own)

        // Each is named once, by the user's line: none has the default added after it.
        assertEquals(1, profile.lines().count { it.contains("CARGO_HOME=") })
        assertEquals(1, profile.lines().count { it.contains("ANDROID_HOME=") })
        assertEquals(1, profile.lines().count { it.contains("PIP_CACHE_DIR=") })
    }

    @Test
    fun `a bare export still names the folder a line before assigned`() {
        val own = "CARGO_HOME=/sdcard/cargo\nexport CARGO_HOME\n"

        // Named by the bare export alone: a line without `export` names nothing, and without it the default
        // would be added after the user's own.
        assertEquals(1, withToolExports(own).lines().count { it.contains("CARGO_HOME=") })
    }

    @Test
    fun `the lines come after a last line that has no newline of its own, and blank lines stay`() {
        assertEquals(toolLines, withToolExports(""))
        assertEquals("export HOME=/root\n" + toolLines, withToolExports("export HOME=/root"))
        assertEquals("export HOME=/root\n\n" + toolLines, withToolExports("export HOME=/root\n\n"))
    }

    @Test
    fun `an environment without the profile gets none`() {
        assertFalse(updateGuestProfile(rootfs))
        assertFalse(File(rootfs, "etc/profile.d").exists())
    }

    @Test
    fun `a link in the profile's place is refused, and nothing is written through it`() {
        val outside = temp.newFolder("outside")
        val precious = File(outside, "precious.sh").apply { writeText(older) }
        profile.parentFile?.mkdirs()
        Files.createSymbolicLink(profile.toPath(), precious.toPath())

        assertThrows(IOException::class.java) { updateGuestProfile(rootfs) }
        assertEquals(older, precious.readText())
    }
}
