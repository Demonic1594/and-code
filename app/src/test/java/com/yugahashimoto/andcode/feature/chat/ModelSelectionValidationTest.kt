package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.runtime.LocalAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers the catalogue validation that stops a chat restoring a model its runtime dropped. */
class ModelSelectionValidationTest {
    private val catalogue =
        ProviderCatalog(
            all =
                listOf(
                    OpenCodeProvider("open", models = mapOf("good" to OpenCodeModel("good"))),
                    OpenCodeProvider("empty", models = emptyMap()),
                ),
            connected = listOf("open", "empty"),
        )

    @Test
    fun `a model missing from a listed non-empty provider is detected`() {
        assertTrue(isModelMissingFromCatalogue(ProviderModelSelection("open", "gone"), catalogue))
    }

    @Test
    fun `a listed model is not missing`() {
        assertFalse(isModelMissingFromCatalogue(ProviderModelSelection("open", "good"), catalogue))
    }

    /**
     * An empty model map is not evidence that the selection is gone: a runtime can list a provider
     * before its models arrive, and clearing on that would wipe a valid selection mid-refresh.
     * An unknown provider is likewise unconfirmed, not missing.
     */
    @Test
    fun `an empty model map or an unlisted provider is unconfirmed`() {
        assertFalse(isModelMissingFromCatalogue(ProviderModelSelection("empty", "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ProviderModelSelection("unknown", "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ProviderModelSelection(null, "anything"), catalogue))
        assertFalse(isModelMissingFromCatalogue(ProviderModelSelection("open", null), catalogue))
    }

    @Test
    fun `a missing selection falls back to the saved preference when it is still listed`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertEquals(ProviderModelSelection("open", "good"), corrected)
    }

    @Test
    fun `a missing selection falls back to no selection when the saved preference is invalid`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "also-gone",
                    ),
            )

        assertEquals(ProviderModelSelection(null, null), corrected)
    }

    /** The picker only offers connected providers, so the fallback must not pick another. */
    @Test
    fun `a saved preference on a disconnected provider is not used`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue.copy(connected = emptyList()),
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertEquals(ProviderModelSelection(null, null), corrected)
    }

    @Test
    fun `a valid selection is left untouched`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "good"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `a catalogue for another runtime is ignored`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-2",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `a catalogue that is still refreshing is ignored`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = true,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `Claude aliases are not checked against the OpenCode catalogue`() {
        val corrected =
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.CLAUDE_CODE,
                catalogue =
                    RuntimeModelCatalogue(
                        runtimeId = "runtime-1",
                        providers = catalogue,
                        isRefreshing = false,
                        preferredProviderId = "open",
                        preferredModelId = "good",
                    ),
            )

        assertNull(corrected)
    }

    @Test
    fun `Codex waits for a settled connected provider with a nonempty model list`() {
        val runtimeId = "codex"
        val settled = RuntimeModelCatalogue(runtimeId, catalogue, isRefreshing = false)
        val selection = ProviderModelSelection("open", "gone")

        fun correction(snapshot: RuntimeModelCatalogue) =
            selectionAfterCatalogueValidation(selection, runtimeId, LocalAgent.CODEX, snapshot)

        assertNull(correction(settled.copy(runtimeId = "another")))
        assertNull(correction(settled.copy(isRefreshing = true)))
        assertNull(correction(settled.copy(providers = catalogue.copy(connected = emptyList()))))
        assertNull(correction(settled.copy(providers = catalogue.copy(all = listOf(OpenCodeProvider("open"))))))
        assertEquals(ProviderModelSelection(null, null), correction(settled))
        assertNull(selectionAfterCatalogueValidation(selection, runtimeId, LocalAgent.ANTIGRAVITY, settled))
    }

    @Test
    fun `no catalogue means no decision`() {
        assertNull(
            selectionAfterCatalogueValidation(
                selection = ProviderModelSelection("open", "gone"),
                runtimeId = "runtime-1",
                agent = LocalAgent.OPEN_CODE,
                catalogue = null,
            ),
        )
    }
}
