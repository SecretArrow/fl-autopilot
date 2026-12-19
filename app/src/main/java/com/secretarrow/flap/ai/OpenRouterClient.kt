package com.secretarrow.flap.ai

import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.core.net.HttpResponse
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Typed OpenRouter failures. Every message is built WITHOUT key material —
 * callers pass redacted identifiers only (the client never sees the raw key
 * outside the Authorization header, and error paths never echo the header).
 */
sealed class OrException(
    message: String,
) : Exception(message) {
    /** HTTP 429 — retry after [retryAfterSec] (from the Retry-After header or the default). */
    class OrRateLimited(
        val retryAfterSec: Long,
    ) : OrException("rate limited (retry after ${retryAfterSec}s)")

    /** HTTP 401 — key does not exist or was revoked. */
    class OrInvalidKey : OrException("invalid API key")

    /** HTTP 402 — key has no credits. */
    class OrNoCredits : OrException("key has no credits")

    /** HTTP 5xx — server side, transient. */
    class OrServerError(
        val code: Int,
    ) : OrException("OpenRouter server error (HTTP $code)")

    /** HTTP 404 on a chat completion — the requested model id is unavailable. */
    class OrModelUnavailable(
        val modelId: String,
    ) : OrException("model unavailable: $modelId")

    /** Transport failure (DNS / connect / TLS / read timeout). */
    class OrNetworkError(
        cause: Throwable,
    ) : OrException("network error: ${cause.message ?: cause.javaClass.simpleName}")

    /** Call exceeded the configured timeout. */
    class OrTimeout(
        cause: Throwable,
    ) : OrException("request timed out")
}

/** Result of `GET /api/v1/auth/key` (key validation + usage info). */
data class OrKeyInfo(
    val status: KeyStatus,
    /** OpenRouter reports usage as a JSON string field; null when absent. */
    val usage: KeyUsage?,
    val label: String?,
    val limitRemaining: Double?,
    val rateLimitRequestsPerMin: Long?,
    val rateLimitTokensPerMin: Long?,
)

/**
 * Client surface for OpenRouter. [OpenRouterClient] is the production
 * implementation; tests provide fakes. Keeping this an interface lets
 * [AiKeyManager], [AiModelCatalog] and [ChatCompletionService] be unit
 * tested without HTTP.
 */
interface OpenRouterApi {
    /** Validates one raw API key via `GET /api/v1/auth/key` (never stores it). */
    suspend fun validateKey(apiKey: String): OrKeyInfo

    /** Fetches the full model catalog via `GET /api/v1/models` (public, no auth). */
    suspend fun models(): List<OrModel>

    /**
     * Runs one chat completion via `POST /api/v1/chat/completions`.
     *
     * @param pricing prompt/completion USD per 1M tokens for cost estimation
     *   (from the catalog); free models pass 0.0/0.0.
     */
    suspend fun chatCompletion(
        model: String,
        messages: List<AiChatMessage>,
        apiKey: String,
        temperature: Double?,
        maxTokens: Long?,
        promptPricePerMToken: Double,
        completionPricePerMToken: Double,
    ): OrChatResult
}

/** Wire shape of one entry in the `/api/v1/models` `data` array. */
@Serializable
private data class OrModelDto(
    val id: String = "",
    val name: String = "",
    val created: Long = 0,
    val context_length: Long = 0,
    val pricing: OrPricingDto? = null,
    val top_provider: OrTopProviderDto? = null,
    val supported_parameters: List<String> = emptyList(),
)

@Serializable
private data class OrPricingDto(
    val prompt: String = "0",
    val completion: String = "0",
)

@Serializable
private data class OrTopProviderDto(
    val context_length: Long? = null,
)

/**
 * Production [OpenRouterApi] over [FlHttp].
 *
 * Attribution headers (both optional, both recommended by OpenRouter):
 * - `HTTP-Referer` — identifies the app to model providers on public
 *   leaderboards; OpenRouter routes/attributes traffic by it;
 * - `X-Title` — the human-readable app name shown in those rankings.
 * Neither contains secrets; OpenRouter uses them for app identification,
 * not billing.
 *
 * Endpoints (all HTTPS, covered by the app's network security config):
 * - GET  https://openrouter.ai/api/v1/auth/key          (auth required)
 * - GET  https://openrouter.ai/api/v1/models            (public)
 * - POST https://openrouter.ai/api/v1/chat/completions  (auth required)
 */
@Singleton
class OpenRouterClient
    @Inject
    constructor() : OpenRouterApi {
        private val http = FlHttp()

        /**
         * Longer timeout budget for chat generations: reasoning models with
         * large prompts routinely exceed 60 s (same rationale as
         * [FlHttp.AI_TOTAL_TIMEOUT_SECONDS]).
         */
        private val httpAi = FlHttp(totalTimeoutSeconds = FlHttp.AI_TOTAL_TIMEOUT_SECONDS)

        override suspend fun validateKey(apiKey: String): OrKeyInfo {
            val response =
                try {
                    http.getRaw(
                        url = AUTH_KEY_URL,
                        bearerToken = apiKey,
                        extraHeaders = attributionHeaders(),
                    )
                } catch (e: IOException) {
                    throw OrException.OrNetworkError(e)
                }
            return when {
                response.isSuccessful -> parseKeyInfo(response.body)
                response.code == 401 -> throw OrException.OrInvalidKey()
                response.code == 429 ->
                    throw OrException.OrRateLimited(retryAfterSeconds(response) ?: DEFAULT_RETRY_AFTER_SEC)
                else -> throw OrException.OrServerError(response.code)
            }
        }

        override suspend fun models(): List<OrModel> {
            val response =
                try {
                    http.getRaw(url = MODELS_URL, extraHeaders = attributionHeaders())
                } catch (e: IOException) {
                    throw OrException.OrNetworkError(e)
                }
            if (!response.isSuccessful) throw OrException.OrServerError(response.code)
            return parseModels(response.body)
        }

        override suspend fun chatCompletion(
            model: String,
            messages: List<AiChatMessage>,
            apiKey: String,
            temperature: Double?,
            maxTokens: Long?,
            promptPricePerMToken: Double,
            completionPricePerMToken: Double,
        ): OrChatResult {
            val body =
                buildMap {
                    put("model", model)
                    put("messages", messages.map { mapOf("role" to it.role, "content" to it.content) })
                    temperature?.let { put("temperature", it) }
                    maxTokens?.let { put("max_tokens", it) }
                }
            val response =
                try {
                    // Non-idempotent, paid request: no transport retry — a re-send
                    // after a lost response would spend the tokens twice.
                    httpAi.postJson(
                        url = CHAT_COMPLETIONS_URL,
                        jsonBody = json.encodeToString(body),
                        bearerToken = apiKey,
                        extraHeaders = attributionHeaders(),
                        retryOnTransportError = false,
                    )
                } catch (e: IOException) {
                    val msg = e.message.orEmpty()
                    throw if (msg.contains("timeout", ignoreCase = true)) {
                        OrException.OrTimeout(e)
                    } else {
                        OrException.OrNetworkError(e)
                    }
                }
            if (response.isSuccessful) return parseChatResponse(response.body, model, promptPricePerMToken, completionPricePerMToken)
            throw mapChatError(response, model)
        }

        /** Maps a non-2xx chat response onto the typed exception hierarchy. */
        private fun mapChatError(
            response: HttpResponse,
            model: String,
        ): OrException =
            when (response.code) {
                401 -> OrException.OrInvalidKey()
                402 -> OrException.OrNoCredits()
                429 -> OrException.OrRateLimited(retryAfterSeconds(response) ?: DEFAULT_RETRY_AFTER_SEC)
                404 -> OrException.OrModelUnavailable(model)
                in 500..599 -> OrException.OrServerError(response.code)
                else -> OrException.OrServerError(response.code)
            }

        /** Parses the key info payload: `{"data": {"label": …, "usage": "…", "limit_remaining": …}}`. */
        private fun parseKeyInfo(body: String): OrKeyInfo {
            val data =
                runCatching { json.parseToJsonElement(body).jsonObject["data"]?.jsonObject }.getOrNull()
                    ?: return OrKeyInfo(status = KeyStatus.VALID, usage = null, label = null, limitRemaining = null, null, null)

            fun str(name: String): String? = data[name]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }

            fun dbl(name: String): Double? = str(name)?.toDoubleOrNull()

            fun lng(name: String): Long? = str(name)?.toLongOrNull()
            val usage =
                str("usage")?.let { usageJson ->
                    runCatching { json.decodeFromString<OrUsageDto>(usageJson) }.getOrNull()?.let { dto ->
                        KeyUsage(
                            requests = 0,
                            tokensIn = dto.promptTokens,
                            tokensOut = dto.completionTokens,
                            costUsd = dto.totalCost,
                            lastUsedEpochMs = null,
                        )
                    }
                }
            return OrKeyInfo(
                status = KeyStatus.VALID,
                usage = usage,
                label = str("label"),
                limitRemaining = dbl("limit_remaining"),
                rateLimitRequestsPerMin = lng("rate_limit_requests_per_minute"),
                rateLimitTokensPerMin = lng("rate_limit_tokens_per_minute"),
            )
        }

        /** Parses `/api/v1/models`: `{"data": [ {id, name, created, context_length, pricing, …} ]}`. */
        internal fun parseModels(body: String): List<OrModel> {
            val data =
                runCatching { json.parseToJsonElement(body).jsonObject["data"]?.jsonArray }.getOrNull()
                    ?: return emptyList()
            return data
                .mapNotNull { element ->
                    runCatching { json.decodeFromJsonElement(OrModelDto.serializer(), element) }.getOrNull()
                }.filter { it.id.isNotBlank() }
                .map { dto ->
                    OrModel(
                        id = dto.id,
                        name = dto.name.ifBlank { dto.id },
                        provider = providerOf(dto.id),
                        contextLength = dto.context_length.takeIf { it > 0 } ?: dto.top_provider?.context_length ?: 0,
                        // OpenRouter prices are USD per single token (string);
                        // the domain stores USD per 1M tokens.
                        promptPricePerMToken =
                            dto.pricing
                                ?.prompt
                                ?.toDoubleOrNull()
                                ?.times(1e6) ?: 0.0,
                        completionPricePerMToken =
                            dto.pricing
                                ?.completion
                                ?.toDoubleOrNull()
                                ?.times(1e6) ?: 0.0,
                        capabilities = dto.supported_parameters,
                        createdAtEpochMs = dto.created * 1000L,
                    )
                }
        }

        /** Parses a successful chat response: choices[0].message.content + usage. */
        private fun parseChatResponse(
            body: String,
            model: String,
            promptPricePerMToken: Double,
            completionPricePerMToken: Double,
        ): OrChatResult {
            val root =
                runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: throw OrException.OrServerError(-1)
            val content =
                runCatching {
                    root["choices"]!!
                        .jsonArray[0]
                        .jsonObject["message"]!!
                        .jsonObject["content"]!!
                        .jsonPrimitive.content
                }.getOrNull()
                    ?: throw OrException.OrServerError(-1)
            val usageObj = runCatching { root["usage"]?.jsonObject }.getOrNull()
            val tokensIn = usageObj?.get("prompt_tokens")?.let { runCatching { it.jsonPrimitive.content.toLongOrNull() }.getOrNull() } ?: 0L
            val tokensOut = usageObj?.get("completion_tokens")?.let { runCatching { it.jsonPrimitive.content.toLongOrNull() }.getOrNull() } ?: 0L
            val cost = estimateCost(tokensIn, tokensOut, promptPricePerMToken, completionPricePerMToken)
            return OrChatResult(
                content = content,
                model = runCatching { root["model"]?.jsonPrimitive?.content }.getOrNull() ?: model,
                tokensIn = tokensIn,
                tokensOut = tokensOut,
                costUsd = cost,
            )
        }

        /** `Retry-After` header (seconds) — OpenRouter sends it on 429s. */
        private fun retryAfterSeconds(response: HttpResponse): Long? =
            response
                .header("Retry-After")
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it >= 0 }

        /** OpenRouter app attribution (see class KDoc). */
        private fun attributionHeaders(): Map<String, String> =
            mapOf(
                "HTTP-Referer" to APP_REFERER,
                "X-Title" to APP_TITLE,
            )

        companion object {
            const val BASE_URL: String = "https://openrouter.ai/api/v1"
            const val AUTH_KEY_URL: String = "$BASE_URL/auth/key"
            const val MODELS_URL: String = "$BASE_URL/models"
            const val CHAT_COMPLETIONS_URL: String = "$BASE_URL/chat/completions"

            /** Attribution values OpenRouter shows on its public app leaderboards. */
            const val APP_REFERER: String = "https://flop.network"
            const val APP_TITLE: String = "FLOP AutoPilot"

            /** Default 429 cooldown when the response carries no Retry-After. */
            const val DEFAULT_RETRY_AFTER_SEC: Long = 60L

            private val json = Json { ignoreUnknownKeys = true }

            /**
             * Cost estimation: tokens × USD-per-1M-token price / 1e6. Free models
             * (both prices 0.0) cost exactly 0.0 — no floating residue.
             */
            fun estimateCost(
                tokensIn: Long,
                tokensOut: Long,
                promptPricePerMToken: Double,
                completionPricePerMToken: Double,
            ): Double = (tokensIn * promptPricePerMToken + tokensOut * completionPricePerMToken) / 1e6

            /** Derives a display provider from the model id prefix (`openai/gpt-4o` → `openai`). */
            fun providerOf(modelId: String): String = modelId.substringBefore('/').ifBlank { modelId }
        }
    }

/**
 * Wire shape of the stringified `usage` field of /auth/key, e.g.
 * `{"prompt_tokens":438,"completion_tokens":0,"total_cost":0.0007}`.
 */
@Serializable
private data class OrUsageDto(
    @SerialName("prompt_tokens") val promptTokens: Long = 0,
    @SerialName("completion_tokens") val completionTokens: Long = 0,
    @SerialName("total_cost") val totalCost: Double = 0.0,
)
