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

    private fun writeProfile(text: String) {
        profile.parentFile?.mkdirs()
        profile.writeText(text)
    }

    @Test
    fun `an older environment's profile is brought to the current PATH, and nothing else in it changes`() {
        writeProfile(older)

        assertTrue(updateGuestProfile(rootfs))
        assertEquals("export HOME=/root\nexport PATH=$GUEST_AGENT_PATH\nexport TMPDIR=/tmp\n", profile.readText())
        assertFalse("a second start finds nothing to do", updateGuestProfile(rootfs))
    }

    @Test
    fun `a PATH the user wrote into the profile is left alone`() {
        val own = "export PATH=/opt/mine/bin:/usr/bin:/bin\n"
        writeProfile(own)

        assertFalse(updateGuestProfile(rootfs))
        assertEquals(own, profile.readText())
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
