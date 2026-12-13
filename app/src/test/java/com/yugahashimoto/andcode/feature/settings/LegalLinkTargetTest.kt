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
        assertEquals("https://example.com/a", legalLinkTarget("https://example.com/a", "PRIVACY.md"))
        assertEquals("mailto:someone@example.com", legalLinkTarget("mailto:someone@example.com", "PRIVACY.md"))
    }

    @Test
    fun `links relative to a root document open the fork's copy on GitHub`() {
        assertEquals("$blob/LICENSE", legalLinkTarget("LICENSE", "THIRD_PARTY_NOTICES.md"))
        assertEquals(
            "$blob/docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server",
            legalLinkTarget("docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server", "PRIVACY.md"),
        )
    }

    @Test
    fun `links in a document under docs resolve against its folder`() {
        val auth = LegalDocument.AUTH_DATA_FLOW.repositoryPath
        assertEquals(
            "$blob/app/src/main/assets/local-runtime-manifest.json",
            legalLinkTarget("../app/src/main/assets/local-runtime-manifest.json", auth),
        )
        assertEquals("$blob/docs/OTHER.md", legalLinkTarget("OTHER.md", auth))
        assertEquals("$blob/docs/OTHER.md", legalLinkTarget("./OTHER.md", auth))
    }

    @Test
    fun `an anchor alone points into the document itself`() {
        assertEquals(
            "$blob/docs/AUTHENTICATION_AND_DATA_FLOW.md#sharing-a-dev-server",
            legalLinkTarget("#sharing-a-dev-server", LegalDocument.AUTH_DATA_FLOW.repositoryPath),
        )
    }

    @Test
    fun `every document's repository path exists`() {
        val root = listOf(File(".."), File(".")).first { File(it, "LICENSE").isFile }
        LegalDocument.entries.forEach { document ->
            assertTrue(document.repositoryPath, File(root, document.repositoryPath).isFile)
        }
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
