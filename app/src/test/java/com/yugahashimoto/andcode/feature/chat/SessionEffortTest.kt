package com.yugahashimoto.andcode.feature.chat

import com.yugahashimoto.andcode.core.api.OpenCodeModel
import com.yugahashimoto.andcode.core.api.OpenCodeProvider
import com.yugahashimoto.andcode.core.api.ProviderCatalog
import com.yugahashimoto.andcode.data.settings.SessionEffort
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEffortTest {
    private companion object {
        // Named once: DeepSource reports a string literal that occurs three times in one file.
        const val RUNTIME_ID = "local"
    }

    private val high = SessionEffort("p", "m", "high")
    private val model = OpenCodeModel("m", variants = mapOf("low" to JsonPrimitive("low")))
    private val provider = OpenCodeProvider("p", models = mapOf("m" to model))
    private val catalogue = RuntimeModelCatalogue(RUNTIME_ID, ProviderCatalog(all = listOf(provider)), isRefreshing = false)

    @Test
    fun `effort belongs to the provider as well as the model`() {
        assertTrue(high.matches("p", "m"))
        assertFalse(high.matches("p", "other"))
        assertFalse(high.matches("other", "m"))
    }

    @Test
    fun `a placeholder model without effort metadata cannot erase a saved choice`() {
        val placeholder = provider.copy(models = mapOf("m" to OpenCodeModel("m")))
        val snapshot = catalogue.copy(providers = ProviderCatalog(all = listOf(placeholder)))
        assertEquals(high, high.validated(RUNTIME_ID, snapshot))
        val reset = high.copy(variant = null)
        assertEquals(reset, reset.validated(RUNTIME_ID, snapshot))
    }

    @Test
    fun `only a settled matching catalogue can discard a removed level`() {
        assertEquals(high, high.validated(RUNTIME_ID, null))
        assertEquals(high, high.validated(RUNTIME_ID, catalogue.copy(isRefreshing = true)))
        assertEquals(high, high.validated("remote", catalogue))
        assertEquals(high.copy(variant = null), high.validated(RUNTIME_ID, catalogue))
        val low = high.copy(variant = "low")
        assertEquals(low, low.validated(RUNTIME_ID, catalogue))
    }
}
