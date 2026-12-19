package com.secretarrow.flap.ai

import kotlinx.serialization.Serializable

/*
 * Domain models for the OpenRouter AI integration (multi-key management,
 * model catalog, usage tracking).
 *
 * Persistence notes:
 * - keys live in Room (`core/data/db/AiDb.kt`) with the raw key material
 *   encrypted via CryptoVault — the domain object only ever carries the
 *   ciphertext ([AiApiKey.encryptedKey]);
 * - the model catalog cache and AI settings live in DataStore as JSON
 *   (kotlinx.serialization, `ignoreUnknownKeys = true` — OpenRouter adds
 *   fields to its responses without notice);
 * - request records live in Room for aggregation.
 */

/**
 * Lifecycle status of one OpenRouter API key, derived from real API
 * responses (`GET /api/v1/auth/key`, chat completions) — never guessed.
 */
@Serializable
enum class KeyStatus {
    /** Never validated (freshly added) — eligible for selection, verified on first use. */
    UNKNOWN,

    /** /auth/key returned 200 with key data. */
    VALID,

    /** 401 from OpenRouter — the key does not exist / was revoked. */
    INVALID,

    /** 429 — rate limited right now; cools down and becomes eligible again. */
    RATE_LIMITED,

    /** 402 — the key has no credits left (less than the minimum spend). */
    NO_CREDITS,

    /** Any other failure (network, 5xx, malformed response). */
    ERROR,
}

/** Aggregated usage of one key (updated after every successful completion). */
@Serializable
data class KeyUsage(
    val requests: Long = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    /** Estimated spend in USD (from the per-model pricing × token counts). */
    val costUsd: Double = 0.0,
    val lastUsedEpochMs: Long? = null,
)

/**
 * One stored OpenRouter API key. [encryptedKey] is CryptoVault ciphertext —
 * plaintext exists only inside [AiKeyManager.useKey] callbacks and is never
 * stored, logged, or shown. For any display use [toDisplay] (redacted).
 */
@Serializable
data class AiApiKey(
    val id: String,
    val label: String,
    val encryptedKey: ByteArray,
    val enabled: Boolean = true,
    /** Lower value = tried first (user-configurable priority). */
    val priority: Int = 0,
    /** Preferred keys win over non-preferred keys of the same priority. */
    val preferred: Boolean = false,
    val status: KeyStatus = KeyStatus.UNKNOWN,
    val lastCheckedEpochMs: Long? = null,
    /** Selection cooldown deadline (epoch ms); keys before it are skipped. */
    val cooldownUntilEpochMs: Long? = null,
    val usage: KeyUsage = KeyUsage(),
    val createdAtEpochMs: Long = 0,
) {
    /**
     * Display-safe representation: this data class only ever holds ciphertext,
     * and its [toString] never includes key material. The redacted
     * `sk-or…ABCD` form of the plaintext is produced exclusively by
     * [AiKeyManager.displayKey], the one place allowed to decrypt.
     */
    override fun toString(): String = "AiApiKey(id=$id, label=$label, status=$status, key=<redacted>)"

    override fun equals(other: Any?): Boolean =
        other is AiApiKey &&
            other.id == id &&
            other.label == label &&
            other.encryptedKey.contentEquals(encryptedKey) &&
            other.enabled == enabled &&
            other.priority == priority &&
            other.preferred == preferred &&
            other.status == status &&
            other.lastCheckedEpochMs == lastCheckedEpochMs &&
            other.cooldownUntilEpochMs == cooldownUntilEpochMs &&
            other.usage == usage &&
            other.createdAtEpochMs == createdAtEpochMs

    override fun hashCode(): Int = id.hashCode() * 31 + encryptedKey.contentHashCode()
}

/**
 * One model of the OpenRouter catalog (`GET /api/v1/models`).
 *
 * Pricing conversion: OpenRouter reports `pricing.prompt` and
 * `pricing.completion` as *string USD per single token*, e.g.
 * `"0.00000025"` = $0.25 per 1M tokens. This model stores the per-1M-token
 * value: `promptPricePerMToken = pricing.prompt.toDouble() * 1e6`.
 */
@Serializable
data class OrModel(
    val id: String,
    val name: String,
    /** First provider name (OpenRouter models can be served by several). */
    val provider: String,
    val contextLength: Long,
    /** USD per 1M prompt tokens (0.0 when free). */
    val promptPricePerMToken: Double,
    /** USD per 1M completion tokens (0.0 when free). */
    val completionPricePerMToken: Double,
    val capabilities: List<String> = emptyList(),
    val createdAtEpochMs: Long = 0,
) {
    /**
     * FREE MODE definition: a model is free only when BOTH prices are exactly
     * zero (prompt AND completion). One-sided-zero models are not free.
     */
    val isFree: Boolean
        get() = promptPricePerMToken == 0.0 && completionPricePerMToken == 0.0
}

/** One message of a chat completion request. */
@Serializable
data class AiChatMessage(
    val role: String,
    val content: String,
    /** Token count when known (last assistant message), else 0. */
    val tokens: Long = 0,
)

/** Purpose a completion is requested for — drives per-purpose model selection. */
@Serializable
enum class AiPurpose { GENERAL, REASONING, CODING, ANALYSIS, AUTOMATION, LIGHTWEIGHT }

/** Aggregated usage across all keys/models (AiUsageTracker). */
@Serializable
data class AiUsageSummary(
    val totalRequests: Long = 0,
    /** Successful requests / total requests (0.0 when no requests yet). */
    val successRate: Double = 0.0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val costUsd: Double = 0.0,
    /** Successful request count per model id. */
    val byModel: Map<String, Long> = emptyMap(),
    /** Successful request count per epoch day (UTC, milliseconds / 86400000). */
    val byDay: Map<Long, Long> = emptyMap(),
)

/** One persisted AI request record (success or failure) for history + stats. */
@Serializable
data class AiRequestRecord(
    val id: Long = 0,
    val success: Boolean,
    val model: String,
    val keyId: String?,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val costUsd: Double = 0.0,
    /** Error message with key material redacted — NEVER raw. */
    val errorRedacted: String? = null,
    val durationMs: Long = 0,
    val atEpochMs: Long,
)

/** Result of one successful chat completion (transport + accounting view). */
data class OrChatResult(
    val content: String,
    val model: String,
    val tokensIn: Long,
    val tokensOut: Long,
    /** Estimated cost in USD computed from the catalog pricing (0.0 for free models). */
    val costUsd: Double,
)

/** Final result of [ChatCompletionService.complete] — the assistant wave consumes this. */
data class AiCompletion(
    val content: String,
    val model: String,
    val tokensIn: Long,
    val tokensOut: Long,
    val costUsd: Double,
    val keyIdUsed: String?,
    val durationMs: Long,
)
