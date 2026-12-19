package com.secretarrow.flap.ai

import com.secretarrow.flap.core.data.db.AiRequestDao
import com.secretarrow.flap.core.data.db.AiRequestEntity
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Result of the full failover loop when every attempt failed: the last typed
 * error, with key material already redacted.
 */
class AiCompletionException(
    message: String,
) : Exception(message)

/**
 * The facade the app-wide assistant/tool-execution wave consumes.
 *
 * [complete] implements the whole request pipeline:
 *
 * 1. resolve the model for [purpose] via [AiModelCatalog.resolveModel]
 *    (FREE MODE honored: never a paid model, [FreeModeNoModelAvailable] when
 *    none exists);
 * 2. pick a key via [AiKeyManager.nextAvailableKey];
 * 3. call OpenRouter with the plaintext key — the key only ever exists
 *    inside [AiKeyManager.useKeyMapped]'s callback scope;
 * 4. on 401/402/429/5xx: [AiKeyManager.markResult] (cooldown/backoff), then
 *    rotate to the next key (up to `maxRetries × keyCount` attempts, bounded
 *    by [MAX_ATTEMPTS] overall) while [AiSettings.autoFailover] is on;
 * 5. on model-unavailable in FREE MODE: re-resolve a free model once per
 *    fresh model, excluding the failed id;
 * 6. record every terminal outcome as an [AiRequestEntity] (success with
 *    usage, or failure with a REDACTED error message) and aggregate key
 *    usage — only when [AiSettings.collectUsageStats] is on;
 * 7. post an AUTOMATION-category failure notification when the whole loop
 *    fails, so background assistant runs surface to the user.
 *
 * SECURITY: key material never appears in any persisted error string, log
 * line, or notification — every message passes through [redactKeyMaterial]
 * before storage.
 */
@Singleton
class ChatCompletionService
    @Inject
    constructor(
        private val api: OpenRouterApi,
        private val keyManager: AiKeyManager,
        private val catalog: AiModelCatalog,
        private val settingsStore: AiSettingsStore,
        private val requestDao: AiRequestDao,
        private val notifier: Notifier,
        private val clock: () -> Long = System::currentTimeMillis,
    ) {
        /**
         * Runs one chat completion with automatic model resolution, key
         * rotation, free-mode enforcement and usage recording.
         *
         * @param purpose drives per-purpose model selection.
         * @param messages the conversation (assistant wave trims to the
         *   configured memory window before calling).
         * @param overrideModelId explicit model (still checked against FREE MODE;
         *   a paid override in free mode fails with a clear message).
         * @param temperature optional per-call override of the global setting.
         * @param maxTokens optional per-call override of the global setting.
         * @return [AiCompletion] with content, accounting data and the key id used.
         * @throws FreeModeNoModelAvailable free mode on, no free model.
         * @throws NoAiKeyAvailable no selectable key.
         * @throws AiCompletionException every attempt failed (redacted message).
         */
        suspend fun complete(
            purpose: AiPurpose,
            messages: List<AiChatMessage>,
            overrideModelId: String? = null,
            temperature: Double? = null,
            maxTokens: Long? = null,
        ): AiCompletion {
            val settings = settingsStore.settings.first()
            val catalogModels = catalog.catalog.first()
            val startedAt = clock()

            // ---- Model resolution (free mode enforced) ----
            var modelId =
                overrideModelId?.let { override ->
                    val model = catalogModels.firstOrNull { it.id == override }
                    if (settings.freeModeOnly && (model == null || !model.isFree)) {
                        throw AiCompletionException(
                            "Model $override is not a free model and free mode is ON; " +
                                "pick a free model or disable free mode",
                        )
                    }
                    override
                } ?: catalog.resolveModel(purpose, settings, catalogModels)

            val triedModels = mutableSetOf<String>()
            var lastError: Exception? = null

            // ---- Key rotation loop ----
            val maxAttempts =
                minOf(
                    if (settings.autoFailover) (settings.maxRetries + 1) * maxOf(keyManagerCount(), 1) else 1,
                    MAX_ATTEMPTS,
                )
            val excludedKeys = mutableSetOf<String>()
            var attempt = 0
            while (attempt < maxAttempts) {
                attempt++
                val key = keyManager.nextAvailableKey(excludedKeys)
                if (key == null) {
                    if (attempt == 1 && excludedKeys.isEmpty()) throw NoAiKeyAvailable(noKeyMessage())
                    lastError = lastError ?: NoAiKeyAvailable(noKeyMessage())
                    break
                }

                val pricing = catalog.pricingOf(modelId)
                val promptPrice = pricing?.first ?: 0.0
                val completionPrice = pricing?.second ?: 0.0

                try {
                    val result =
                        keyManager.useKeyMapped(key.id) { plaintext ->
                            api.chatCompletion(
                                model = modelId,
                                messages = messages,
                                apiKey = plaintext,
                                temperature = temperature ?: settings.temperature,
                                maxTokens = maxTokens ?: settings.maxTokens.toLong(),
                                promptPricePerMToken = promptPrice,
                                completionPricePerMToken = completionPrice,
                            )
                        }
                    keyManager.markResult(key.id, KeyStatus.VALID)
                    if (settings.collectUsageStats) {
                        keyManager.addUsage(key.id, result.tokensIn, result.tokensOut, result.costUsd)
                    }
                    val completion =
                        AiCompletion(
                            content = result.content,
                            model = result.model,
                            tokensIn = result.tokensIn,
                            tokensOut = result.tokensOut,
                            costUsd = result.costUsd,
                            keyIdUsed = key.id,
                            durationMs = clock() - startedAt,
                        )
                    if (settings.collectUsageStats) recordSuccess(completion)
                    return completion
                } catch (e: OrException) {
                    lastError = e
                    when (e) {
                        is OrException.OrInvalidKey -> keyManager.markResult(key.id, KeyStatus.INVALID)
                        is OrException.OrNoCredits -> keyManager.markResult(key.id, KeyStatus.NO_CREDITS)
                        is OrException.OrRateLimited -> keyManager.markResult(key.id, KeyStatus.RATE_LIMITED, e.retryAfterSec)
                        is OrException.OrServerError -> keyManager.markResult(key.id, KeyStatus.ERROR)
                        // Network/timeout/model: nothing wrong with the key itself.
                        is OrException.OrNetworkError, is OrException.OrTimeout -> keyManager.markResult(key.id, KeyStatus.ERROR)
                        is OrException.OrModelUnavailable ->
                            if (settings.freeModeOnly && modelId !in triedModels) {
                                triedModels += modelId
                                // Free mode: re-resolve a FREE model, excluding the failed one.
                                modelId = catalog.resolveFreeModelExcluding(purpose, settings, modelId)
                                continue // retry without consuming a key attempt… but keep attempt counting
                            } else {
                                throw AiCompletionException(
                                    "Model $modelId unavailable after ${triedModels.size + 1} tries",
                                )
                            }
                    }
                    excludedKeys += key.id
                    if (!settings.autoFailover) break
                }
            }

            val redacted = redactKeyMaterial(lastError?.message ?: "all attempts failed")
            val failureMessage = "AI completion failed after $attempt attempt(s): $redacted"
            if (settings.collectUsageStats) {
                recordFailure(modelId, startedAt, failureMessage)
            }
            notifyFailure(failureMessage)
            throw AiCompletionException(failureMessage)
        }

        /** Number of stored keys (snapshot for the attempt budget). */
        private suspend fun keyManagerCount(): Int = keyManager.allKeys().size

        private fun noKeyMessage(): String =
            "No OpenRouter API key available: add a key in AI settings, or wait for " +
                "rate-limit/credit cooldowns to expire"

        private suspend fun recordSuccess(completion: AiCompletion) {
            requestDao.insert(
                AiRequestEntity(
                    success = true,
                    model = completion.model,
                    keyId = completion.keyIdUsed,
                    tokensIn = completion.tokensIn,
                    tokensOut = completion.tokensOut,
                    costUsd = completion.costUsd,
                    errorRedacted = null,
                    durationMs = completion.durationMs,
                    atEpochMs = clock(),
                ),
            )
        }

        private suspend fun recordFailure(
            modelId: String,
            startedAt: Long,
            messageRedacted: String,
        ) {
            requestDao.insert(
                AiRequestEntity(
                    success = false,
                    model = modelId,
                    keyId = null,
                    tokensIn = 0,
                    tokensOut = 0,
                    costUsd = 0.0,
                    errorRedacted = messageRedacted,
                    durationMs = clock() - startedAt,
                    atEpochMs = clock(),
                ),
            )
        }

        /**
         * Failure notification on the AUTOMATION category (stable id — repeated
         * failures replace, never stack). Body never contains key material (the
         * message is already redacted).
         */
        private fun notifyFailure(message: String) {
            runCatching {
                notifier.post(
                    category = NotifCategory.AUTOMATION,
                    id = NotifIds.eventId(NotifCategory.AUTOMATION, AI_FAILURE_SEQ),
                    title = NOTIF_FAIL_PREFIX + " AI request failed",
                    text = message,
                    deeplink = com.secretarrow.flap.core.notifications.NotifDeeplinks.SETTINGS,
                )
            }
        }

        companion object {
            /** Hard cap on total attempts (keys × retries) per completion. */
            const val MAX_ATTEMPTS: Int = 8

            /** Stable notification seq within the AUTOMATION category window. */
            private const val AI_FAILURE_SEQ: Int = 9
        }
    }
