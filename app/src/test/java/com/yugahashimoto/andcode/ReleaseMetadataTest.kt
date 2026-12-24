package com.yugahashimoto.andcode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReleaseMetadataTest {
    @Test
    fun `android package metadata matches the release tag`() {
        val releaseVersion = repositoryRoot().resolve(".release-version").readText().trim().removePrefix("v")

        assertEquals(releaseVersion, BuildConfig.VERSION_NAME)
        assertEquals(106, BuildConfig.VERSION_CODE)
    }

    @Test
    fun `every store language has release notes for this version code`() {
        // An upstream sync can silently bring in upstream's version code; Fork release reads these.
        val changelogs = repositoryRoot().resolve("fastlane/metadata/android")
        for (language in listOf("en-US", "ja-JP")) {
            val notes = changelogs.resolve("$language/changelogs/${BuildConfig.VERSION_CODE}.txt")
            assertTrue("Missing release notes: $notes", notes.isFile && notes.readText().isNotBlank())
        }
    }

    private fun repositoryRoot(): File {
        val workingDirectory = System.getProperty("user.dir") ?: error("Test working directory is unavailable")
        var directory = File(workingDirectory)
        while (true) {
            if (directory.resolve(".release-version").isFile) return directory
            directory = directory.parentFile ?: error("Could not locate .release-version from $workingDirectory")
        }
    }
}
