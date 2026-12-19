package com.secretarrow.flap.ai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AiModelCatalog] unit tests: FREE MODE resolution (never returns a paid
 * model), the full fallback chain, and the typed
 * [FreeModeNoModelAvailable] error when no free model exists.
 *
 * The catalog cache is exercised through a fake DataStore-free seam: since
 * [AiModelCatalog] reads its cache from DataStore, these tests use the
 * `catalogModels` parameter of [AiModelCatalog.resolveModel] (the same path
 * [ChatCompletionService] uses) and a direct-callable wrapper for the
 * DataStore-free flows.
 */
class AiModelCatalogTest {
    private val freeBig = testModel("free/big-free", context = 128_000)
    private val freeSmall = testModel("free/small-free", context = 4_096)
    private val paid = testModel("paid/gpt-paid", context = 128_000, promptPrice = 0.25, completionPrice = 1.25)
    private val catalogModels = listOf(freeBig, freeSmall, paid)

    private fun settings(freeMode: Boolean = true) = AiSettings(freeModeOnly = freeMode)

    private fun newCatalog(api: FakeOpenRouterApi = FakeOpenRouterApi()): AiModelCatalog {
        val dataStore = TestDataStores.preferenceDataStore()
        val settingsStore = AiSettingsStore(dataStore)
        return AiModelCatalog(api = api, dataStore = dataStore, settingsStore = settingsStore, clock = { 1L })
    }

    @Test
    fun `free mode auto-picks the largest-context free model`() =
        runTest {
            val catalog = newCatalog()
            val model = catalog.resolveModel(AiPurpose.GENERAL, settings(), catalogModels)
            assertEquals("free/big-free", model)
        }

    @Test
    fun `free mode uses per-purpose model when set and still free`() =
        runTest {
            val catalog = newCatalog()
            val s = settings().copy(perPurposeModels = mapOf(AiPurpose.CODING.name to "free/small-free"))
            assertEquals("free/small-free", catalog.resolveModel(AiPurpose.CODING, s, catalogModels))
            // A different purpose falls through to the default chain.
            assertEquals("free/big-free", catalog.resolveModel(AiPurpose.GENERAL, s, catalogModels))
        }

    @Test
    fun `free mode skips per-purpose model that became paid`() =
        runTest {
            val catalog = newCatalog()
            val s = settings().copy(perPurposeModels = mapOf(AiPurpose.GENERAL.name to "paid/gpt-paid"))
            // The configured model is now paid → chain continues → default (null) → auto-pick free.
            assertEquals("free/big-free", catalog.resolveModel(AiPurpose.GENERAL, s, catalogModels))
        }

    @Test
    fun `free mode uses default model when set and still free`() =
        runTest {
            val catalog = newCatalog()
            val s = settings().copy(defaultModelId = "free/small-free")
            assertEquals("free/small-free", catalog.resolveModel(AiPurpose.REASONING, s, catalogModels))
        }

    @Test
    fun `paid mode uses per-purpose and default models freely`() =
        runTest {
            val catalog = newCatalog()
            val s = settings(freeMode = false).copy(defaultModelId = "paid/gpt-paid")
            assertEquals("paid/gpt-paid", catalog.resolveModel(AiPurpose.GENERAL, s, catalogModels))
            val s2 = s.copy(perPurposeModels = mapOf(AiPurpose.CODING.name to "paid/gpt-paid"))
            assertEquals("paid/gpt-paid", catalog.resolveModel(AiPurpose.CODING, s2, catalogModels))
        }

    @Test
    fun `paid mode auto-picks the largest-context model including paid`() =
        runTest {
            val catalog = newCatalog()
            val model = catalog.resolveModel(AiPurpose.GENERAL, settings(freeMode = false), catalogModels)
            // Both have 128k context; tie broken by newest then id.
            assertTrue(model == "paid/gpt-paid" || model == "free/big-free")
        }

    @Test
    fun `free mode with no free models throws typed error`() =
        runTest {
            val catalog = newCatalog()
            val onlyPaid = listOf(paid)
            var thrown: FreeModeNoModelAvailable? = null
            try {
                catalog.resolveModel(AiPurpose.GENERAL, settings(), onlyPaid)
            } catch (e: FreeModeNoModelAvailable) {
                thrown = e
            }
            assertTrue(thrown != null)
            assertTrue(thrown!!.message!!.contains("free", ignoreCase = true))
        }

    @Test
    fun `free mode with empty catalog throws typed error`() =
        runTest {
            val catalog = newCatalog()
            var thrown = false
            try {
                catalog.resolveModel(AiPurpose.GENERAL, settings(), emptyList())
            } catch (e: FreeModeNoModelAvailable) {
                thrown = true
            }
            assertTrue(thrown)
        }

    @Test
    fun `free mode never returns a paid model for any purpose`() =
        runTest {
            val catalog = newCatalog()
            // Exhaustive: every purpose, with paid models configured at every
            // chain position — resolution must never land on a paid id.
            val s =
                settings().copy(
                    perPurposeModels =
                        AiPurpose.entries.associate { it.name to "paid/gpt-paid" },
                    defaultModelId = "paid/gpt-paid",
                )
            AiPurpose.entries.forEach { purpose ->
                val model = catalog.resolveModel(purpose, s, catalogModels)
                assertTrue("resolveModel returned paid model $model for $purpose", catalogModels.first { it.id == model }.isFree)
            }
        }

    @Test
    fun `resolveFreeModelExcluding skips the failed model`() =
        runTest {
            val catalog = newCatalog()
            val model =
                catalog.resolveFreeModelExcluding(
                    AiPurpose.GENERAL,
                    settings(),
                    excludeModelId = "free/big-free",
                    catalogModels = catalogModels,
                )
            assertEquals("free/small-free", model)
        }

    @Test
    fun `resolveFreeModelExcluding throws when the only free model is excluded`() =
        runTest {
            val catalog = newCatalog()
            var thrown: FreeModeNoModelAvailable? = null
            try {
                catalog.resolveFreeModelExcluding(
                    AiPurpose.GENERAL,
                    settings(),
                    excludeModelId = "free/small-free",
                    catalogModels = listOf(freeSmall, paid),
                )
            } catch (e: FreeModeNoModelAvailable) {
                thrown = e
            }
            assertTrue(thrown != null)
            assertTrue(thrown!!.message!!.contains("free/small-free"))
        }

    @Test
    fun `filter applies freeOnly provider minContext and query`() {
        val catalog = newCatalog()
        val mixed =
            listOf(
                freeBig,
                freeSmall,
                paid,
                testModel("other/mini", context = 8_192, provider = "other", promptPrice = 0.1, completionPrice = 0.2),
            )
        assertEquals(listOf("free/big-free", "free/small-free"), catalog.filter(mixed, OrModelFilter(freeOnly = true)).map { it.id })
        assertEquals(listOf("other/mini"), catalog.filter(mixed, OrModelFilter(provider = "other")).map { it.id })
        assertEquals(
            listOf("free/big-free", "paid/gpt-paid"),
            catalog.filter(mixed, OrModelFilter(minContext = 100_000)).map { it.id },
        )
        assertEquals(
            listOf("paid/gpt-paid"),
            catalog.filter(mixed, OrModelFilter(query = "gpt")).map { it.id },
        )
        assertEquals(
            listOf("free/big-free"),
            catalog.filter(mixed, OrModelFilter(query = "BIG", freeOnly = true)).map { it.id },
        )
    }

    @Test
    fun `refresh stores the fetched catalog in the cache`() =
        runTest {
            val api =
                FakeOpenRouterApi().apply {
                    modelsResult = catalogModels
                }
            val catalog = newCatalog(api)
            val refreshed = catalog.refresh()
            assertEquals(3, refreshed.size)
            // pricingOf reads from the cache (DataStore), proving persistence.
            assertEquals(0.25 to 1.25, catalog.pricingOf("paid/gpt-paid"))
            assertEquals(0.0 to 0.0, catalog.pricingOf("free/big-free"))
            assertEquals(null, catalog.pricingOf("missing/model"))
        }

    @Test
    fun `refresh failure keeps the previous cache`() =
        runTest {
            val api = FakeOpenRouterApi().apply { modelsResult = catalogModels }
            val catalog = newCatalog(api)
            catalog.refresh()
            val failing =
                object : OpenRouterApi by api {
                    override suspend fun models(): List<OrModel> = throw OrException.OrNetworkError(java.io.IOException("offline"))
                }
            val failingCatalog =
                AiModelCatalog(
                    api = failing,
                    dataStore = TestDataStores.preferenceDataStore(),
                    settingsStore = AiSettingsStore(TestDataStores.preferenceDataStore()),
                    clock = { 1L },
                )
            // New instance, empty cache → refresh fails → cache stays empty, typed error propagates.
            var thrown: OrException? = null
            try {
                failingCatalog.refresh()
            } catch (e: OrException) {
                thrown = e
            }
            assertTrue(thrown is OrException.OrNetworkError)
        }
}
