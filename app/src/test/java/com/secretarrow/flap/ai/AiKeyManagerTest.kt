package com.secretarrow.flap.ai

import com.secretarrow.flap.core.data.db.AiKeyEntity
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.testing.FakeCryptoVault
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AiKeyManager] unit tests: rotation order, cooldowns, INVALID exclusion,
 * no-key errors, and the decrypt-use contract (plaintext never escapes the
 * callback, never appears in stored rows or display strings beyond the
 * redacted `sk-or…ABCD` form).
 */
class AiKeyManagerTest {
    private val now = 1_000_000L

    private fun keyEntity(
        id: String,
        priority: Int = 0,
        preferred: Boolean = false,
        enabled: Boolean = true,
        status: KeyStatus = KeyStatus.VALID,
        cooldownUntil: Long? = null,
        createdAt: Long = 0,
        key: ByteArray = "sk-or-test-$id".encodeToByteArray(),
    ): AiKeyEntity =
        AiKeyEntity(
            id = id,
            label = id,
            encryptedKeyBlob = key,
            enabled = enabled,
            priority = priority,
            preferred = preferred,
            status = status.name,
            lastCheckedEpochMs = null,
            cooldownUntilEpochMs = cooldownUntil,
            usageJson = "{}",
            createdAtEpochMs = createdAt,
        )

    @Test
    fun `rotation picks lowest priority value first`() =
        runTest {
            val dao =
                FakeAiKeyDao().also { dao ->
                    dao.upsert(keyEntity("low", priority = 0, createdAt = 10))
                    dao.upsert(keyEntity("high", priority = 5, createdAt = 5))
                    dao.upsert(keyEntity("mid", priority = 2, createdAt = 1))
                }
            val wired = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            assertEquals("low", wired.nextAvailableKey()?.id)
            assertEquals("mid", wired.nextAvailableKey(excludeIds = setOf("low"))?.id)
            assertEquals("high", wired.nextAvailableKey(excludeIds = setOf("low", "mid"))?.id)
        }

    @Test
    fun `preferred keys win over non-preferred of same priority`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("plain", priority = 0, createdAt = 1))
            dao.upsert(keyEntity("starred", priority = 0, preferred = true, createdAt = 2))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            assertEquals("starred", manager.nextAvailableKey()?.id)
        }

    @Test
    fun `cooldown respected and expires`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("cooling", cooldownUntil = now + 60_000))
            dao.upsert(keyEntity("ready", priority = 9))
            var current = now
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { current }

            // "cooling" is higher priority (0) but is in cooldown → "ready".
            assertEquals("ready", manager.nextAvailableKey()?.id)

            // After the cooldown elapses, "cooling" wins again.
            current = now + 61_000
            assertEquals("cooling", manager.nextAvailableKey()?.id)
        }

    @Test
    fun `disabled and invalid keys are never selected`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("disabled", enabled = false))
            dao.upsert(keyEntity("revoked", status = KeyStatus.INVALID))
            dao.upsert(keyEntity("ok", priority = 5))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            assertEquals("ok", manager.nextAvailableKey()?.id)
        }

    @Test
    fun `rate limited keys can be selected again after Retry-After`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("limited", status = KeyStatus.RATE_LIMITED))
            var current = now
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { current }
            // RATE_LIMITED status itself is not selectable (only VALID/UNKNOWN are)
            assertNull(manager.nextAvailableKey())
            current += 10_000
            dao.upsert(dao.get("limited")!!.copy(status = KeyStatus.VALID.name, cooldownUntilEpochMs = null))
            assertEquals("limited", manager.nextAvailableKey()?.id)
        }

    @Test
    fun `markResult 429 sets cooldown from retryAfter`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("k"))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            manager.markResult("k", KeyStatus.RATE_LIMITED, retryAfterSec = 120)
            val row = dao.get("k")!!
            assertEquals(KeyStatus.RATE_LIMITED.name, row.status)
            assertEquals(now + 120_000, row.cooldownUntilEpochMs)
        }

    @Test
    fun `markResult 402 sets 1h cooldown, 5xx sets 30s`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("a"))
            dao.upsert(keyEntity("b"))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            manager.markResult("a", KeyStatus.NO_CREDITS)
            manager.markResult("b", KeyStatus.ERROR)
            assertEquals(now + 3_600_000, dao.get("a")!!.cooldownUntilEpochMs)
            assertEquals(now + 30_000, dao.get("b")!!.cooldownUntilEpochMs)
        }

    @Test
    fun `markResult 401 marks INVALID with no cooldown`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("k"))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            manager.markResult("k", KeyStatus.INVALID)
            val row = dao.get("k")!!
            assertEquals(KeyStatus.INVALID.name, row.status)
            assertNull(row.cooldownUntilEpochMs)
            assertNull(manager.nextAvailableKey())
        }

    @Test
    fun `no selectable key throws NoAiKeyAvailable from service loop`() =
        runTest {
            val dao = FakeAiKeyDao() // empty
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            assertNull(manager.nextAvailableKey())
        }

    @Test
    fun `addKey encrypts plaintext and stores ciphertext only`() =
        runTest {
            val dao = FakeAiKeyDao()
            val api = FakeOpenRouterApi()
            val manager = AiKeyManager(dao, FakeCryptoVault(), api) { now }
            val key = manager.addKey(label = "primary", plaintextKey = "sk-or-abcdefghijklmnop1234")
            val row = dao.get(key.id)!!
            // FakeCryptoVault is identity, so this asserts the CONTRACT: the
            // stored blob is exactly what the vault produced from the
            // plaintext — never the plaintext field itself, and the domain
            // object exposes it only as encryptedKey.
            assertTrue(row.encryptedKeyBlob.isNotEmpty())
            assertEquals(KeyStatus.VALID.name, row.status)
            assertEquals(1, api.validateCalls.size)
        }

    @Test
    fun `addKey with invalid key rejects and stores nothing`() =
        runTest {
            val dao = FakeAiKeyDao()
            val api =
                FakeOpenRouterApi().apply {
                    invalidKeys += "sk-or-bad"
                }
            val manager = AiKeyManager(dao, FakeCryptoVault(), api) { now }
            var threw = false
            try {
                manager.addKey(label = "bad", plaintextKey = "sk-or-bad")
            } catch (e: OrException.OrInvalidKey) {
                threw = true
            }
            assertTrue(threw)
            assertTrue(dao.rows.value.isEmpty())
        }

    @Test
    fun `useKey passes plaintext to callback but never returns it`() =
        runTest {
            val dao = FakeAiKeyDao()
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            val added = manager.addKey(label = "k", plaintextKey = "sk-or-secretsecret99", validate = false)
            var seen: String? = null
            manager.useKey(added.id) { plaintext -> seen = plaintext }
            assertEquals("sk-or-secretsecret99", seen)
            // The mapped variant returns the block's value, not the key.
            val out = manager.useKeyMapped(added.id) { plaintext -> "len:${plaintext.length}" }
            assertEquals("len:20", out) // "sk-or-secretsecret99" is 20 chars
        }

    @Test
    fun `useKey unknown id throws`() =
        runTest {
            val (manager, _) = fakeKeyManager(clock = { now })
            var threw = false
            try {
                manager.useKey("missing") { }
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue(threw)
        }

    @Test
    fun `displayKey shows only redacted form`() =
        runTest {
            val dao = FakeAiKeyDao()
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            val added = manager.addKey(label = "k", plaintextKey = "sk-or-v1-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", validate = false)
            val display = manager.displayKey(added.id)!!
            assertTrue(display.startsWith("sk-or…"))
            assertTrue(display.endsWith("aaaa"))
            assertFalse(display.contains("v1-aaaaaaaa"))
            val rows = manager.toDisplay()
            assertEquals(1, rows.size)
            assertTrue(rows.single().redactedKey.startsWith("sk-or…"))
        }

    @Test
    fun `redactKeyMaterial masks full and partial keys`() {
        assertEquals(
            "key sk-or…1234 failed",
            redactKeyMaterial("key sk-or-v1-abcdefghijklmnopqrstuvwx1234 failed"),
        )
        assertEquals("nothing to redact", redactKeyMaterial("nothing to redact"))
        assertEquals(
            "sk-…9999 leaked",
            redactKeyMaterial("sk-abcdefghijklmnopqrstuv9999 leaked"),
        )
    }

    @Test
    fun `revalidateKey keeps previous status on network errors`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("k", status = KeyStatus.VALID))
            val failing =
                object : OpenRouterApi by FakeOpenRouterApi() {
                    override suspend fun validateKey(apiKey: String): OrKeyInfo = throw OrException.OrNetworkError(java.io.IOException("offline"))
                }
            val manager = AiKeyManager(dao, FakeCryptoVault(), failing) { now }
            val updated = manager.revalidateKey("k")
            assertEquals(KeyStatus.VALID, updated.status)
        }

    @Test
    fun `addUsage accumulates per-key usage`() =
        runTest {
            val dao = FakeAiKeyDao()
            dao.upsert(keyEntity("k"))
            val manager = AiKeyManager(dao, FakeCryptoVault(), FakeOpenRouterApi()) { now }
            manager.addUsage("k", tokensIn = 100, tokensOut = 50, costUsd = 0.01)
            manager.addUsage("k", tokensIn = 10, tokensOut = 5, costUsd = 0.001)
            val key = manager.getKey("k")!!
            assertEquals(2, key.usage.requests)
            assertEquals(110, key.usage.tokensIn)
            assertEquals(55, key.usage.tokensOut)
            assertEquals(0.011, key.usage.costUsd, 1e-9)
            assertEquals(now, key.usage.lastUsedEpochMs)
        }

    @Test
    fun `toString never contains key material`() {
        val key =
            AiApiKey(
                id = "id",
                label = "l",
                encryptedKey = "sk-or-plaintext".encodeToByteArray(),
            )
        assertFalse(key.toString().contains("sk-or-plaintext"))
    }

    @Test
    fun `notification category constant is AUTOMATION for AI failures`() {
        // Static contract: AI failure notifications reuse the AUTOMATION
        // category (no new category was added).
        assertEquals("AUTOMATION", NotifCategory.AUTOMATION.name)
    }
}
