package com.secretarrow.flap.core.net

import com.secretarrow.flap.core.chain.FlConstants
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Shared blocking HTTP plumbing for every outbound request (port of core/src/http.rs).
 *
 * Policy (contract, 2026-12-07):
 * - one shared [OkHttpClient] (HTTP/2, gzip automatic via transparency);
 * - **User-Agent**: the Chrome-Android reduced UA for all requests;
 * - timeouts: 10 s connect, 60 s total (call timeout) — AI chat generations use
 *   [withAiTimeouts] for the long [AI_TOTAL_TIMEOUT_SECONDS] budget instead;
 * - exactly one retry when the transport itself fails (DNS / connect / TLS /
 *   read timeout). HTTP error statuses are *not* retried — callers inspect
 *   them (e.g. the captcha-gated faucet claim). Paid, non-idempotent AI chat
 *   POSTs opt out of the transport retry through [postJson]'s
 *   `retryOnTransportError` parameter: re-sending a lost generation response
 *   would spend the tokens twice.
 */
class FlHttp(
    private val connectTimeoutSeconds: Long = 10,
    totalTimeoutSeconds: Long = 60,
    private val userAgent: String = FlConstants.UA_CHROME_ANDROID,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(totalTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(totalTimeoutSeconds, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(
                    chain
                        .request()
                        .newBuilder()
                        .header("User-Agent", userAgent)
                        .build(),
                )
            }.build()

    /**
     * Client variant with the long timeout budget AI chat generations need
     * (reasoning models and large prompts can easily run past 60 s). Same
     * User-Agent, TLS and DNS setup as the shared client — only the total and
     * read timeouts grow to [AI_TOTAL_TIMEOUT_SECONDS].
     */
    fun withAiTimeouts(): FlHttp =
        FlHttp(
            connectTimeoutSeconds = connectTimeoutSeconds,
            totalTimeoutSeconds = AI_TOTAL_TIMEOUT_SECONDS,
            userAgent = userAgent,
        )

    /** Total call timeout of the underlying client (exposed for tests). */
    internal val callTimeoutSeconds: Long
        get() = TimeUnit.MILLISECONDS.toSeconds(client.callTimeoutMillis.toLong())

    /** Read timeout of the underlying client (exposed for tests). */
    internal val readTimeoutSeconds: Long
        get() = TimeUnit.MILLISECONDS.toSeconds(client.readTimeoutMillis.toLong())

    /** Sends a GET, returning the raw body text. Fails on non-2xx responses. */
    fun getText(url: String): String =
        execute(Request.Builder().url(url).get()) { response ->
            require(response.isSuccessful) { "GET $url returned HTTP ${response.code}" }
            response.body?.string().orEmpty()
        }

    /**
     * Sends a POST with a JSON body, returning the raw body text. HTTP statuses
     * are not thrown. Transport failures are retried once by default; pass
     * `retryOnTransportError = false` for non-idempotent, paid requests (AI
     * chat generations) where a re-send would double the spend.
     */
    fun postJson(
        url: String,
        jsonBody: String,
        bearerToken: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        retryOnTransportError: Boolean = true,
    ): HttpResponse {
        val builder =
            Request
                .Builder()
                .url(url)
                .post(jsonBody.toRequestBody(jsonMediaType))
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return execute(builder, retryOnTransportError) { response -> toHttpResponse(response) }
    }

    /** Sends a GET with an optional bearer token; throws on non-2xx. */
    fun getJson(
        url: String,
        bearerToken: String? = null,
    ): String {
        val builder = Request.Builder().url(url).get()
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        return execute(builder) { response ->
            require(response.isSuccessful) { "GET $url returned HTTP ${response.code}" }
            response.body?.string().orEmpty()
        }
    }

    /**
     * Sends a GET that must be inspected by status (e.g. the faucet's
     * asynchronous claim-receipt status lane, where 202/503 carry protocol
     * meaning). Like [postJson] it never throws for HTTP statuses; only a
     * transport failure (retried once) raises [IOException].
     */
    fun getRaw(
        url: String,
        bearerToken: String? = null,
    ): HttpResponse {
        val builder = Request.Builder().url(url).get()
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        return execute(builder) { response -> toHttpResponse(response) }
    }

    /**
     * Status-inspectable GET with arbitrary extra headers (additive; the
     * OpenRouter `/api/v1/auth/key` and `/api/v1/models` lanes need
     * `Authorization` plus optional attribution headers on a GET). Identical
     * semantics to [getRaw] — HTTP statuses are returned, never thrown.
     */
    fun getRaw(
        url: String,
        bearerToken: String? = null,
        extraHeaders: Map<String, String>,
    ): HttpResponse {
        val builder = Request.Builder().url(url).get()
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return execute(builder) { response -> toHttpResponse(response) }
    }

    /** Materializes one [HttpResponse] view (lowercased header map) from an OkHttp response. */
    private fun toHttpResponse(response: Response): HttpResponse =
        HttpResponse(
            code = response.code,
            body = response.body?.string().orEmpty(),
            headers =
                buildMap {
                    response.headers.names().forEach { name ->
                        val values = response.headers(name)
                        if (!values.isNullOrEmpty()) put(name.lowercase(), values.joinToString(", "))
                    }
                },
        )

    /**
     * Executes the request, retrying exactly once when the transport itself
     * fails (unless [retryOnTransportError] is false). HTTP error statuses are
     * returned to the caller as-is.
     */
    private fun <T> execute(
        builder: Request.Builder,
        retryOnTransportError: Boolean = true,
        handler: (Response) -> T,
    ): T {
        val maxAttempts = if (retryOnTransportError) 2 else 1
        var lastError: String = ""
        for (attempt in 1..maxAttempts) {
            try {
                client.newCall(builder.build()).execute().use { response -> return handler(response) }
            } catch (e: IOException) {
                lastError =
                    "network error (attempt $attempt/$maxAttempts): ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw IOException(lastError)
    }

    companion object {
        /**
         * Timeout budget for one AI chat/completions call: reasoning models
         * with large prompts routinely exceed the shared 60 s plumbing, so the
         * AI client runs on [withAiTimeouts] with this total and read timeout.
         */
        const val AI_TOTAL_TIMEOUT_SECONDS: Long = 300L
    }
}

/**
 * Minimal response view for callers that must inspect the HTTP status (and
 * selected headers, e.g. `Retry-After` on faucet refusals). Header names are
 * lowercased for case-insensitive lookup via [header].
 */
data class HttpResponse(
    val code: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    val isSuccessful: Boolean
        get() = code in 200..299

    /** Case-insensitive header lookup, e.g. `response.header("Retry-After")`. */
    fun header(name: String): String? =
        headers[name.lowercase()]
            ?: headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}
