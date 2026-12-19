package com.secretarrow.flap.ai

import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [ChatCompletionService] unit tests: key failover (429 → next key
 * succeeds), 401 marking a key INVALID, free-mode model re-resolution,
 * usage/records bookkeeping, redaction of stored errors, and the failure
 * notification path.
 */
class ChatCompletionServiceTest {
    private val now = 500_000L
    private val freeBig = testModel("free/big-free", context = 128_000)
    private val freeSmall = testModel("free/small-free", context = 4_096)
    private val paid = testModel("paid/gpt-paid", context = 128_000, promptPrice = 0.25, completionPrice = 1.25)
    private val catalogModels = listOf(freeBig, freeSmall, paid)

    private lateinit var api: FakeOpenRouterApi
    private lateinit var keyDao: FakeAiKeyDao
    private lateinit var requestDao: FakeAiRequestDao
    private lateinit var notifier: RecordingAiNotifier
    private lateinit var dataStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    private lateinit var settingsStore: AiSettingsStore
    private lateinit var catalog: AiModelCatalog
    private lateinit var service: ChatCompletionService
    private lateinit var keyManager: AiKeyManager

    @Before
    fun setUp() {
        api = FakeOpenRouterApi().apply { modelsResult = catalogModels }
        keyDao = FakeAiKeyDao()
        requestDao = FakeAiRequestDao()
        notifier = RecordingAiNotifier()
        dataStore = TestDataStores.preferenceDataStore()
        settingsStore = AiSettingsStore(dataStore)
        catalog = AiModelCatalog(api, dataStore, settingsStore) { now }
        keyManager =
            AiKeyManager(
                keyDao,
                com.secretarrow.flap.testing
                    .FakeCryptoVault(),
                api,
            ) { now }
        service = ChatCompletionService(api, keyManager, catalog, settingsStore, requestDao, notifier) { now }
        // Populate the DataStore catalog cache (the service resolves against it).
        kotlinx.coroutines.runBlocking { catalog.refresh() }
    }

    @After
    fun tearDown() {
        TestDataStores.cleanup()
    }

    private suspend fun addKeys(vararg plaintexts: String) {
        plaintexts.forEachIndexed { index, plaintext ->
            keyManager.addKey(label = "k$index", plaintextKey = plaintext, priority = index, validate = false)
        }
    }

    @Test
    fun `happy path completes with the auto-picked free model and records usage`() =
        runTest {
            addKeys("sk-or-key1111111111111111111111")
            api.chatResults["sk-or-key1111111111111111111111"] =
                OrChatResult("hello world", "free/big-free", tokensIn = 12, tokensOut = 34, costUsd = 0.0)
            val completion =
                service.complete(
                    purpose = AiPurpose.GENERAL,
                    messages = listOf(AiChatMessage("user", "hi")),
                )
            assertEquals("hello world", completion.content)
            assertEquals("free/big-free", completion.model)
            assertEquals(12, completion.tokensIn)
            assertEquals(34, completion.tokensOut)
            assertEquals(0.0, completion.costUsd, 0.0)
            assertEquals(1, requestDao.rows.value.size)
            assertTrue(
                requestDao.rows.value
                    .single()
                    .success,
            )
            // Key usage aggregated.
            assertEquals(1, keyManager.getKey(keyManager.allKeys().single().id)!!.usage.requests)
        }

    @Test
    fun `failover first key 429 then second key succeeds`() =
        runTest {
            addKeys(
                "sk-or-first999999999999999999999",
                "sk-or-second99999999999999999999",
            )
            api.chatResults["sk-or-first999999999999999999999"] = OrException.OrRateLimited(retryAfterSec = 30)
            api.chatResults["sk-or-second99999999999999999999"] =
                OrChatResult("from second", "free/big-free", tokensIn = 1, tokensOut = 2, costUsd = 0.0)

            val completion = service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))

            assertEquals("from second", completion.content)
            // Both keys were tried with their plaintext (never leaked elsewhere).
            assertEquals(2, api.chatCalls.size)
            assertEquals(listOf("sk-or-first999999999999999999999", "sk-or-second99999999999999999999"), api.chatCalls.map { it.apiKey })
            // First key got RATE_LIMITED + cooldown from Retry-After.
            val first = keyManager.allKeys().first { it.label == "k0" }
            assertEquals(KeyStatus.RATE_LIMITED, first.status)
            assertEquals(now + 30_000, first.cooldownUntilEpochMs)
            // Success recorded exactly once.
            assertEquals(1, requestDao.rows.value.count { it.success })
        }

    @Test
    fun `401 marks the key INVALID and rotates`() =
        runTest {
            addKeys(
                "sk-or-first999999999999999999999",
                "sk-or-second99999999999999999999",
            )
            api.chatResults["sk-or-first999999999999999999999"] = OrException.OrInvalidKey()
            api.chatResults["sk-or-second99999999999999999999"] =
                OrChatResult("ok", "free/big-free", tokensIn = 0, tokensOut = 0, costUsd = 0.0)

            val completion = service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            assertEquals("ok", completion.content)
            val first = keyManager.allKeys().first { it.label == "k0" }
            assertEquals(KeyStatus.INVALID, first.status)
            assertEquals(null, first.cooldownUntilEpochMs)
        }

    @Test
    fun `free mode model unavailable re-resolves to another free model`() =
        runTest {
            addKeys("sk-or-key1111111111111111111111")
            // The per-purpose model is a free one that 404s; resolution must
            // land on the OTHER free model, never the paid one.
            settingsStore.update { it.copy(perPurposeModels = mapOf(AiPurpose.GENERAL.name to "free/big-free")) }
            api.chatResultsByModel["sk-or-key1111111111111111111111" to "free/big-free"] = OrException.OrModelUnavailable("free/big-free")
            api.chatResultsByModel["sk-or-key1111111111111111111111" to "free/small-free"] =
                OrChatResult("fallback ok", "free/small-free", tokensIn = 3, tokensOut = 4, costUsd = 0.0)

            val completion = service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            assertEquals("fallback ok", completion.content)
            assertEquals("free/small-free", completion.model)
            // The paid model was never even attempted.
            assertTrue(api.chatCalls.none { it.model == "paid/gpt-paid" })
        }

    @Test
    fun `all keys failing records a redacted error and posts an AUTOMATION notification`() =
        runTest {
            addKeys("sk-or-secret99999999999999999999")
            api.chatResults["sk-or-secret99999999999999999999"] =
                OrException.OrNetworkError(RuntimeException("boom with sk-or-secret99999999999999999999"))

            var thrown: AiCompletionException? = null
            try {
                service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            } catch (e: AiCompletionException) {
                thrown = e
            }
            assertNotNull(thrown)
            // Stored error is fully redacted.
            val record = requestDao.rows.value.single { !it.success }
            assertFalse(record.errorRedacted!!.contains("sk-or-secret99999999999999999999"))
            assertTrue(record.errorRedacted!!.contains("sk-or…9999"))
            // Notification posted on the AUTOMATION category, failure-prefixed.
            val post = notifier.posts.single()
            assertEquals(NotifCategory.AUTOMATION, post.category)
            assertTrue(post.title.startsWith(NOTIF_FAIL_PREFIX))
            assertFalse(post.text.contains("sk-or-secret"))
        }

    @Test
    fun `free mode override with a paid model fails clearly without spending`() =
        runTest {
            addKeys("sk-or-key1111111111111111111111")
            var thrown: AiCompletionException? = null
            try {
                service.complete(
                    purpose = AiPurpose.GENERAL,
                    messages = listOf(AiChatMessage("user", "hi")),
                    overrideModelId = "paid/gpt-paid",
                )
            } catch (e: AiCompletionException) {
                thrown = e
            }
            assertNotNull(thrown)
            assertTrue(thrown!!.message!!.contains("free mode"))
            // No HTTP call was made — nothing was spent.
            assertTrue(api.chatCalls.isEmpty())
        }

    @Test
    fun `no keys at all throws NoAiKeyAvailable`() =
        runTest {
            var thrown: NoAiKeyAvailable? = null
            try {
                service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            } catch (e: NoAiKeyAvailable) {
                thrown = e
            }
            assertNotNull(thrown)
        }

    @Test
    fun `free mode with no free models throws FreeModeNoModelAvailable before any request`() =
        runTest {
            addKeys("sk-or-key1111111111111111111111")
            // Replace the catalog cache with a paid-only catalog.
            api.modelsResult = listOf(paid)
            catalog.refresh()
            var thrown: FreeModeNoModelAvailable? = null
            try {
                service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            } catch (e: FreeModeNoModelAvailable) {
                thrown = e
            }
            assertNotNull(thrown)
            assertTrue(api.chatCalls.none { it.model == "paid/gpt-paid" })
        }

    @Test
    fun `failover disabled fails on first key error`() =
        runTest {
            addKeys(
                "sk-or-first999999999999999999999",
                "sk-or-second99999999999999999999",
            )
            settingsStore.update { it.copy(autoFailover = false) }
            api.chatResults["sk-or-first999999999999999999999"] = OrException.OrRateLimited(retryAfterSec = 30)
            api.chatResults["sk-or-second99999999999999999999"] =
                OrChatResult("never", "free/big-free", tokensIn = 0, tokensOut = 0, costUsd = 0.0)

            var thrown: AiCompletionException? = null
            try {
                service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            } catch (e: AiCompletionException) {
                thrown = e
            }
            assertNotNull(thrown)
            assertEquals(1, api.chatCalls.size)
        }

    @Test
    fun `usage stats disabled records nothing but still completes`() =
        runTest {
            settingsStore.update { it.copy(collectUsageStats = false) }
            addKeys("sk-or-key1111111111111111111111")
            api.chatResults["sk-or-key1111111111111111111111"] =
                OrChatResult("quiet", "free/big-free", tokensIn = 1, tokensOut = 1, costUsd = 0.0)
            val completion = service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            assertEquals("quiet", completion.content)
            assertTrue(requestDao.rows.value.isEmpty())
        }

    @Test
    fun `paid mode completes with a paid model and estimates cost`() =
        runTest {
            settingsStore.update { it.copy(freeModeOnly = false, defaultModelId = "paid/gpt-paid") }
            addKeys("sk-or-key1111111111111111111111")
            api.chatResults["sk-or-key1111111111111111111111"] =
                OrChatResult("paid answer", "paid/gpt-paid", tokensIn = 1000, tokensOut = 2000, costUsd = 0.0)
            val completion = service.complete(AiPurpose.GENERAL, listOf(AiChatMessage("user", "hi")))
            assertEquals("paid/gpt-paid", completion.model)
            // 1000 × $0.25/1M + 2000 × $1.25/1M = $0.00275
            assertEquals(0.00275, completion.costUsd, 1e-12)
        }

    @Test
    fun `temperature and max tokens overrides reach the API`() =
        runTest {
            addKeys("sk-or-key1111111111111111111111")
            api.chatResults["sk-or-key1111111111111111111111"] =
                OrChatResult("t", "free/big-free", tokensIn = 0, tokensOut = 0, costUsd = 0.0)
            service.complete(
                purpose = AiPurpose.GENERAL,
                messages = listOf(AiChatMessage("user", "hi")),
                temperature = 0.2,
                maxTokens = 512,
            )
            val call = api.chatCalls.single()
            assertEquals(0.2, call.temperature!!, 1e-9)
            assertEquals(512L, call.maxTokens!!)
        }
}
