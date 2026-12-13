package com.yugahashimoto.andcode.feature.settings

import com.yugahashimoto.andcode.core.ProjectLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LegalLinkTargetTest {
    private val blob = "${ProjectLinks.GITHUB_REPOSITORY}/blob/main"

    @Test
    fun `absolute links open as they are`() {
        assertEquals("https://example.com/a", legalLinkTarget("https://example.com/a"))
        assertEquals("mailto:someone@example.com", legalLinkTarget("mailto:someone@example.com"))
    }

    @Test
    fun `links relative to the repository open the fork's copy on GitHub`() {
        assertEquals("$blob/LICENSE", legalLinkTarget("LICENSE"))
        assertEquals(
            "$blob/docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server",
            legalLinkTarget("docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server"),
        )
        assertEquals(
            "$blob/app/src/main/assets/local-runtime-manifest.json",
            legalLinkTarget("../app/src/main/assets/local-runtime-manifest.json"),
        )
    }

    @Test
    fun `Markdown documents render as Markdown and license texts as plain text`() {
        assertTrue(LegalDocument.PRIVACY_POLICY.isMarkdown)
        assertFalse(LegalDocument.LICENSE_GPL_3_0.isMarkdown)
    }

    @Test
    fun `every legal document's asset is bundled`() {
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        LegalDocument.entries.forEach { document ->
            listOfNotNull(document.assetPath, document.assetPathJa).forEach { path ->
                assertTrue(path, File(assets, path).isFile)
            }
        }
    }

    @Test
    fun `the bundled AndCode license and dependency list match the repository's`() {
        val root = listOf(File(".."), File(".")).first { File(it, "LICENSE").isFile }
        assertEquals(
            File(root, "LICENSE").readText(),
            File(root, "app/src/main/assets/legal/licenses/MIT-AndCode.txt").readText(),
        )
        assertEquals(
            File(root, "THIRD_PARTY_LICENSES/release-dependencies-releaseRuntimeClasspath.txt").readText(),
            File(root, "app/src/main/assets/legal/licenses/release-dependencies.txt").readText(),
        )
    }
}
