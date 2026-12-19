package com.secretarrow.flap.ai

import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.data.db.AiKeyDao
import com.secretarrow.flap.core.data.db.AiKeyEntity
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Raised when a completion is requested but no key is selectable (none
 * stored, all disabled, all cooling down, or all known-invalid).
 */
class NoAiKeyAvailable(
    message: String,
) : Exception(message)

/**
 * Redacts raw key material from any string: every `sk-or…` style token is
 * replaced by `sk-or…LAST4`, and any long `sk-…`-prefixed secret is masked.
 * Used on every error message before it is stored, logged or displayed.
 */
fun redactKeyMaterial(text: String): String =
    text
        .replace(OPENROUTER_KEY_REGEX) { m ->
            val key = m.value
            if (key.length > 8) "sk-or…" + key.takeLast(4) else "sk-or…"
        }.replace(GENERIC_SECRET_REGEX) { m ->
            val secret = m.value
            if (secret.length > 8) "sk-…" + secret.takeLast(4) else "sk-…"
        }

private val OPENROUTER_KEY_REGEX = Regex("""sk-or-[A-Za-z0-9_-]{8,}""")
private val GENERIC_SECRET_REGEX = Regex("""sk-[A-Za-z0-9_-]{16,}""")

/**
 * Manages the user's OpenRouter API keys: CRUD, encrypted storage, network
 * validation, and the rotation/failover state machine.
 *
 * SECURITY CONTRACT
 * - The plaintext key exists ONLY (a) as a constructor/validation argument
 *   and (b) inside [useKey]'s callback. [useKey] decrypts, runs the block,
 *   rethrows — it never returns the plaintext.
 * - Everything persisted ([AiKeyEntity.encryptedKeyBlob]) is CryptoVault
 *   ciphertext (Android Keystore envelope encryption).
 * - Any user-facing form goes through [displayKey]/[toDisplay], which show
 *   `sk-or…ABCD` only — the same redaction is applied to error messages via
 *   [redactKeyMaterial] before they are stored or logged.
 *
 * ROTATION ([nextAvailableKey]): pick the highest-priority (lowest
 * [AiApiKey.priority] value) enabled key that is not in cooldown and whose
 * status is VALID or UNKNOWN. Keys marked INVALID are skipped until they are
 * re-validated manually or via [validateAll]. Preferred keys win over
 * non-preferred keys of the same priority (sort: preferred DESC, priority
 * ASC, createdAt ASC — stable and deterministic).
 *
 * COOLDOWNS ([markResult]):
 * - 429 RATE_LIMITED → cooldown = Retry-After (or 60 s default);
 * - 401 INVALID      → no cooldown: stays INVALID and unselected until
 *                      re-validation flips it back to VALID;
 * - 402 NO_CREDITS   → cooldown 1 h;
 * - 5xx ERROR        → cooldown 30 s.
 */
@Singleton
class AiKeyManager
    @Inject
    constructor(
        private val keyDao: AiKeyDao,
        private val vault: CryptoVault,
        private val api: OpenRouterApi,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        private val mutex = Mutex()

        /** Live view of every stored key (ciphertext only — display via [toDisplay]). */
        val keys: Flow<List<AiApiKey>> = keyDao.observeAll().map { rows -> rows.map { it.toDomain() } }

        /** All keys, snapshot form. */
        suspend fun allKeys(): List<AiApiKey> = keyDao.all().map { it.toDomain() }

        suspend fun getKey(id: String): AiApiKey? = keyDao.get(id)?.toDomain()

        /**
         * Adds a new key. The plaintext is encrypted immediately and only the
         * ciphertext is kept; the plaintext argument is not stored anywhere.
         * Optionally validates the key against OpenRouter first (throws the
         * typed [OrException] on invalid/network failure).
         */
        suspend fun addKey(
            label: String,
            plaintextKey: String,
            priority: Int = 0,
            preferred: Boolean = false,
            validate: Boolean = true,
        ): AiApiKey {
            if (validate) validateKey(plaintextKey)
            val now = clock()
            val key =
                AiApiKey(
                    id = UUID.randomUUID().toString(),
                    label = label.ifBlank { "Key ${now.toString(16)}" },
                    encryptedKey = vault.encrypt(plaintextKey.encodeToByteArray()),
                    enabled = true,
                    priority = priority,
                    preferred = preferred,
                    status = if (validate) KeyStatus.VALID else KeyStatus.UNKNOWN,
                    lastCheckedEpochMs = if (validate) now else null,
                    createdAtEpochMs = now,
                )
            keyDao.upsert(key.toEntity())
            return key
        }

        /** Edits label/priority/preferred/enabled (never the key material). */
        suspend fun updateKey(
            id: String,
            label: String? = null,
            priority: Int? = null,
            preferred: Boolean? = null,
            enabled: Boolean? = null,
        ) {
            mutex.withLock {
                val existing = keyDao.get(id) ?: throw IllegalArgumentException("no key $id")
                keyDao.upsert(
                    existing.copy(
                        label = label ?: existing.label,
                        priority = priority ?: existing.priority,
                        preferred = preferred ?: existing.preferred,
                        enabled = enabled ?: existing.enabled,
                    ),
                )
            }
        }

        suspend fun deleteKey(id: String) = keyDao.delete(id)

        /** Deletes every key ("Clear all AI data" privacy action). */
        suspend fun deleteAll() = keyDao.clear()

        /**
         * Decrypt-use-rethrow: runs [block] with the plaintext key. The
         * plaintext never escapes this function — it is not returned, stored
         * or logged.
         */
        suspend fun useKey(
            id: String,
            block: suspend (apiKey: String) -> Unit,
        ) {
            useKeyMapped(id, block)
        }

        /**
         * Rotating-selection variant of [useKey] returning a value; used by
         * [ChatCompletionService] to perform the HTTP call with the plaintext
         * without it ever leaving a callback scope.
         */
        suspend fun <T> useKeyMapped(
            id: String,
            block: suspend (apiKey: String) -> T,
        ): T {
            val entity = keyDao.get(id) ?: throw IllegalArgumentException("no key $id")
            val plaintext = vault.decrypt(entity.encryptedKeyBlob).decodeToString()
            return block(plaintext)
        }

        /**
         * Validates one raw (not stored) key against OpenRouter and returns
         * the server-reported info. Throws [OrException.OrInvalidKey] on 401.
         */
        suspend fun validateKey(plaintextKey: String): OrKeyInfo = api.validateKey(plaintextKey)

        /** Re-validates one stored key, updating its status/usage row. */
        suspend fun revalidateKey(id: String): AiApiKey {
            val entity = keyDao.get(id) ?: throw IllegalArgumentException("no key $id")
            var newStatus = KeyStatus.VALID
            var info: OrKeyInfo? = null
            try {
                info = useKeyMapped(id) { plaintext -> api.validateKey(plaintext) }
                newStatus = info.status
            } catch (e: OrException) {
                newStatus =
                    when (e) {
                        is OrException.OrInvalidKey -> KeyStatus.INVALID
                        is OrException.OrRateLimited -> KeyStatus.RATE_LIMITED
                        is OrException.OrNoCredits -> KeyStatus.NO_CREDITS
                        else -> KeyStatus.ERROR
                    }
                if (e is OrException.OrNetworkError || e is OrException.OrTimeout || e is OrException.OrServerError) {
                    // Network/server problems say nothing about the key: keep
                    // the previous status instead of slating a working key.
                    val previous = entity.status
                    newStatus = runCatching { KeyStatus.valueOf(previous) }.getOrDefault(KeyStatus.ERROR)
                }
            }
            val updated =
                entity.copy(
                    status = newStatus.name,
                    lastCheckedEpochMs = clock(),
                    usageJson = info?.usage?.let { json.encodeToString(KeyUsage.serializer(), it) } ?: entity.usageJson,
                )
            keyDao.upsert(updated)
            return updated.toDomain()
        }

        /**
         * Picks the next usable key per the rotation rules (see class KDoc).
         * Returns null when nothing is selectable right now.
         */
        suspend fun nextAvailableKey(excludeIds: Set<String> = emptySet()): AiApiKey? {
            val now = clock()
            return keyDao
                .all()
                .filter { it.enabled }
                .filter { it.id !in excludeIds }
                .filter { entity ->
                    val status = runCatching { KeyStatus.valueOf(entity.status) }.getOrDefault(KeyStatus.UNKNOWN)
                    status == KeyStatus.VALID || status == KeyStatus.UNKNOWN
                }.filter { entity -> (entity.cooldownUntilEpochMs ?: 0) <= now }
                .sortedWith(
                    compareByDescending<AiKeyEntity> { it.preferred }
                        .thenBy { it.priority }
                        .thenBy { it.createdAtEpochMs },
                ).firstOrNull()
                ?.toDomain()
        }

        /**
         * Records the outcome of one use of key [id], setting status and
         * cooldown per the failover policy (see class KDoc). [retryAfterSec]
         * overrides the default 429 cooldown when OpenRouter sent Retry-After.
         */
        suspend fun markResult(
            id: String,
            status: KeyStatus,
            retryAfterSec: Long? = null,
        ) {
            mutex.withLock {
                val existing = keyDao.get(id) ?: return@withLock
                val now = clock()
                val cooldown =
                    when (status) {
                        KeyStatus.RATE_LIMITED -> now + (retryAfterSec ?: RETRY_AFTER_DEFAULT_SEC) * 1000
                        KeyStatus.NO_CREDITS -> now + NO_CREDITS_COOLDOWN_MS
                        KeyStatus.ERROR -> now + SERVER_ERROR_COOLDOWN_MS
                        KeyStatus.INVALID, KeyStatus.VALID, KeyStatus.UNKNOWN -> null
                    }
                keyDao.upsert(
                    existing.copy(
                        status = status.name,
                        cooldownUntilEpochMs = cooldown ?: existing.cooldownUntilEpochMs,
                        lastCheckedEpochMs = if (status == KeyStatus.VALID) now else existing.lastCheckedEpochMs,
                    ),
                )
            }
        }

        /** Adds usage of one successful completion to the key's aggregate row. */
        suspend fun addUsage(
            id: String,
            tokensIn: Long,
            tokensOut: Long,
            costUsd: Double,
        ) {
            mutex.withLock {
                val existing = keyDao.get(id) ?: return@withLock
                val usage = decodeUsage(existing.usageJson)
                keyDao.upsert(
                    existing.copy(
                        usageJson =
                            json.encodeToString(
                                KeyUsage.serializer(),
                                usage.copy(
                                    requests = usage.requests + 1,
                                    tokensIn = usage.tokensIn + tokensIn,
                                    tokensOut = usage.tokensOut + tokensOut,
                                    costUsd = usage.costUsd + costUsd,
                                    lastUsedEpochMs = clock(),
                                ),
                            ),
                    ),
                )
            }
        }

        /**
         * Decrypts one key solely to produce its redacted display form
         * `sk-or…ABCD` — the ONLY sanctioned plaintext-to-display path.
         */
        suspend fun displayKey(id: String): String? {
            val entity = keyDao.get(id) ?: return null
            val plaintext = vault.decrypt(entity.encryptedKeyBlob).decodeToString()
            return redactKeyMaterial(plaintext)
        }

        /** Display rows for the UI: key + redacted form (never ciphertext/plaintext). */
        suspend fun toDisplay(): List<AiKeyDisplay> =
            keyDao
                .all()
                .map { it.toDomain() to displayKey(it.id) }
                .map { (key, redacted) -> AiKeyDisplay(key = key, redactedKey = redacted ?: "sk-or…") }

        private fun decodeUsage(raw: String?): KeyUsage = raw?.let { runCatching { json.decodeFromString(KeyUsage.serializer(), it) }.getOrNull() } ?: KeyUsage()

        private fun AiKeyEntity.toDomain(): AiApiKey =
            AiApiKey(
                id = id,
                label = label,
                encryptedKey = encryptedKeyBlob,
                enabled = enabled,
                priority = priority,
                preferred = preferred,
                status = runCatching { KeyStatus.valueOf(status) }.getOrDefault(KeyStatus.UNKNOWN),
                lastCheckedEpochMs = lastCheckedEpochMs,
                cooldownUntilEpochMs = cooldownUntilEpochMs,
                usage = decodeUsage(usageJson),
                createdAtEpochMs = createdAtEpochMs,
            )

        private fun AiApiKey.toEntity(): AiKeyEntity =
            AiKeyEntity(
                id = id,
                label = label,
                encryptedKeyBlob = encryptedKey,
                enabled = enabled,
                priority = priority,
                preferred = preferred,
                status = status.name,
                lastCheckedEpochMs = lastCheckedEpochMs,
                cooldownUntilEpochMs = cooldownUntilEpochMs,
                usageJson = json.encodeToString(KeyUsage.serializer(), usage),
                createdAtEpochMs = createdAtEpochMs,
            )

        companion object {
            const val RETRY_AFTER_DEFAULT_SEC: Long = 60
            const val NO_CREDITS_COOLDOWN_MS: Long = 60L * 60 * 1000
            const val SERVER_ERROR_COOLDOWN_MS: Long = 30L * 1000
            private val json = Json { ignoreUnknownKeys = true }
        }
    }

/** UI-facing row: domain key plus its redacted `sk-or…ABCD` form. */
data class AiKeyDisplay(
    val key: AiApiKey,
    val redactedKey: String,
)
