package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.net.HttpResponse
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Pure classification and receipt-parsing rules of the 0.16.1+ asynchronous
 * claim protocol (mirrored from @flop-labs/sdk 0.17.0 `postFunding`). No HTTP
 * and no clock of its own: [FaucetClientV2] feeds raw responses in.
 *
 * Outcome rules (SDK-definitive refusals stay hard, everything else retries):
 * - 200 + `{success:true, amount>0, txHash}` → Granted (a receipt-followed
 *   answer additionally requires transferStatus included/finalized);
 * - while a receipt is held: every answer except a definitive
 *   `transfer_failed` (HTTP 502) is `grant_pending` Unknown — the transfer was
 *   reserved and only the receipt/status lane can settle it;
 * - JSON payload carrying a definitive server refusal (`faucet_busy`,
 *   `signing_held`, `transfer_failed`, `transfer_preparation_failed`) → Refused;
 * - plain 4xx refusals (invalid signature, bad nonce …) → Refused (they can
 *   never succeed on retry); other 5xx / 408 without a definitive reason stay
 *   Unknown — reconcile the SAME address+nonce+signature, never a fresh nonce;
 * - captcha-gated pools → RequiresWeb (the official web faucet completes them);
 * - proxy/WAF HTML pages are never echoed: they are summarized with the
 *   Cloudflare Ray ID attached.
 */
internal object FaucetClaimProtocol {
    /** Server refusals that are final for the request (SDK: DEFINITIVE_SERVER_REFUSALS). */
    private val definitiveRefusals =
        setOf("faucet_busy", "signing_held", "transfer_failed", "transfer_preparation_failed")

    private val txHashRegex = Regex("^0x[0-9a-fA-F]{64}$")

    /** SDK receipt shape: `0x` + 32 lowercase hex chars. */
    private val receiptRegex = Regex("^0x[0-9a-f]{32}$")

    /** Cloudflare Ray ID: 16–32 hex chars, optional `-XXX` airport suffix. */
    private val rayIdRegex = Regex("^[a-f0-9]{16,32}(-[a-z]{3})?$", RegexOption.IGNORE_CASE)

    private val rayIdBodyRegex = Regex("""Ray ID:\s*(?:<[^>]+>\s*)*([a-f0-9]{16,32})\b""", RegexOption.IGNORE_CASE)

    /** SDK refusal reasons surfaced on results. */
    const val REASON_FAUCET_BUSY = "faucet_busy"
    const val REASON_GRANT_PENDING = "grant_pending"

    // ------------------------------------------------------------------
    // Classification
    // ------------------------------------------------------------------

    /**
     * Classifies one HTTP answer. [receipt] is set when this answer arrived on
     * the receipt-follow lane: then only a definitive `transfer_failed` (502)
     * reads as a final refusal — everything else keeps the reserved transfer
     * in play as `grant_pending` Unknown.
     */
    fun classify(
        response: HttpResponse,
        receipt: String? = null,
    ): FaucetClaimV2Result =
        if (response.isSuccessful) {
            classifySuccess(response, receipt)
        } else {
            classifyFailure(response, receipt)
        }

    /** A 2xx answer: only the definitive HTTP 200 success payload is Granted. */
    private fun classifySuccess(
        response: HttpResponse,
        receipt: String?,
    ): FaucetClaimV2Result {
        if (response.code != 200) return unknown(response.code, "unparseable success response")
        val obj = parseObject(response.body) ?: return unknown(response.code, "unparseable success response")
        obj.str("error")?.let { return refused(response.code, obj.str("reason"), obj.str("action"), it) }
        val amount = obj.longOrNull("amount")
        val txHash = obj.str("txHash")
        val transferStatus = obj.str("status")?.takeIf { it == "included" || it == "finalized" }
        // SDK success contract: explicit success flag, positive amount and a
        // well-formed tx hash — and a receipt-followed answer must also report
        // that the transfer was included or finalized.
        val granted =
            isGrantedPayload(obj.boolOrNull("success"), amount, txHash) &&
                (receipt == null || transferStatus != null)
        return if (granted) {
            FaucetClaimV2Result(
                kind = ClaimOutcomeKind.Granted,
                amountFlop = amount,
                txHash = txHash,
                transferStatus = transferStatus,
                receipt = receipt,
                tier = obj.str("tier"),
                message = obj.str("message"),
                rewardGuidance = obj.str("rewardGuidance"),
                inferenceSpendUrl = obj.str("inferenceSpendUrl"),
                httpStatus = response.code,
            )
        } else {
            unknown(response.code, "incomplete success payload")
        }
    }

    /** A non-2xx answer: definitive refusals stand, receipt-held errors pend, the rest classify. */
    private fun classifyFailure(
        response: HttpResponse,
        receipt: String?,
    ): FaucetClaimV2Result {
        val retryAfter = parseRetryAfterSeconds(response.header("Retry-After"))
        val obj = parseObject(response.body)
        val reason = obj?.str("reason")
        val details = obj?.obj("details")
        val queueBusy = obj?.str("queue") == "busy"
        var message = obj?.str("error")?.takeIf { it.isNotBlank() } ?: response.body.take(200)
        val rayId =
            if (isHtmlResponse(response)) {
                val (summarized, ray) = summarizeHtmlError(response)
                message = if (ray != null) "$summarized (Ray ID $ray)" else summarized
                ray
            } else {
                null
            }
        // Only a JSON payload carrying a definitive server refusal is final.
        // WAF/CDN HTML block pages, empty bodies and any other unrecognized
        // reason stay Unknown (retryable with the SAME nonce) — never a hard
        // Refused, and such outcomes never start the wallet cooldown.
        val definitive = reason != null && reason in definitiveRefusals
        val kind =
            when {
                reason?.contains("captcha", ignoreCase = true) == true || message.contains("captcha", ignoreCase = true) -> ClaimOutcomeKind.RequiresWeb
                receipt != null && !(response.code == 502 && reason == "transfer_failed") -> ClaimOutcomeKind.Unknown
                (response.code >= 500 || response.code == 408) && !definitive -> ClaimOutcomeKind.Unknown
                else -> ClaimOutcomeKind.Refused
            }
        if (receipt != null && kind == ClaimOutcomeKind.Unknown) {
            // The transfer is reserved; only the receipt lane can settle it.
            return FaucetClaimV2Result(
                kind = ClaimOutcomeKind.Unknown,
                reason = REASON_GRANT_PENDING,
                receipt = receipt,
                message = "Claim status unavailable. Reconcile the original nonce.",
                retryAfterSeconds = retryAfter,
                rayId = rayId,
                httpStatus = response.code,
            )
        }
        return FaucetClaimV2Result(
            kind = kind,
            reason = reason,
            action = obj?.str("action"),
            message = message.take(300),
            retryAfterSeconds = retryAfter,
            queueBusy = queueBusy,
            rayId = rayId,
            nextEligibleAtEpochMs = if (reason == "agent_daily_cap") isoToEpochMs(details?.str("nextEligibleAt")) else null,
            nextFreeAtEpochMs = if (reason == "daily_cap") isoToEpochMs(details?.str("nextFreeAt")) else null,
            httpStatus = response.code,
        )
    }

    /** SDK success contract: explicit success flag, positive amount and a well-formed tx hash. */
    fun isGrantedPayload(
        success: Boolean?,
        amount: Long?,
        txHash: String?,
    ): Boolean = success == true && amount != null && amount > 0 && txHash != null && txHashRegex.matches(txHash)

    /**
     * retryBusy (SDK claimTestnetAgentFunds): one pre-origin capacity shed —
     * HTTP 503 + `faucet_busy` + `queue:"busy"` — is retried with the SAME
     * signed bytes after a `Retry-After` of 1–36 s.
     */
    fun isBusyShed(
        result: FaucetClaimV2Result,
        delay: Long?,
    ): Boolean =
        result.kind == ClaimOutcomeKind.Refused &&
            result.reason == REASON_FAUCET_BUSY &&
            result.httpStatus == 503 &&
            result.queueBusy == true &&
            delay != null &&
            delay in 1..BUSY_RETRY_MAX_SECONDS

    /**
     * Summarizes a proxy/WAF HTML error page (never echo it — it can include
     * the caller's IP or scripts): (message, Cloudflare Ray ID or null).
     */
    private fun summarizeHtmlError(response: HttpResponse): Pair<String, String?> {
        val summarized =
            if (response.code == 429) {
                if (response.body.contains("1015")) "Cloudflare rate limit (1015)" else "Rate limited"
            } else {
                "Gateway returned an HTML error page"
            }
        val ray =
            response.header("cf-ray")?.takeIf { rayIdRegex.matches(it) }
                ?: rayIdBodyRegex
                    .find(response.body)
                    ?.groupValues
                    ?.get(1)
                    ?.takeIf { rayIdRegex.matches(it) }
        return summarized to ray
    }

    // ------------------------------------------------------------------
    // Receipt shapes
    // ------------------------------------------------------------------

    /** `{status:"pending", success:false, receipt}` with a shape-valid, stable receipt. */
    fun parsePendingReceipt(
        body: String,
        previous: String?,
    ): String? {
        val obj = parseObject(body) ?: return null
        val receipt = obj.str("receipt")
        val shapeValid =
            receipt != null &&
                receiptRegex.matches(receipt) &&
                obj.str("status") == "pending" &&
                obj.boolOrNull("success") == false &&
                (previous == null || receipt == previous)
        return receipt?.takeIf { shapeValid }
    }

    /** 503 status-lane answer with `queue:"busy"` in the body. */
    fun statusQueueBusy(body: String): Boolean = parseObject(body)?.str("queue") == "busy"

    // ------------------------------------------------------------------
    // Header / time parsing
    // ------------------------------------------------------------------

    /** `Retry-After` as delay-seconds, ISO instant or RFC-1123 HTTP-date; null when absent/unparsable. */
    fun parseRetryAfterSeconds(header: String?): Long? =
        header
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { value ->
                value.toLongOrNull()?.coerceAtLeast(0)
                    ?: isoRetryAfterSeconds(value)
                    ?: httpDateRetryAfterSeconds(value)
            }

    /** ISO-8601 instant form (`2026-12-09T04:00:00Z`) → seconds from now. */
    private fun isoRetryAfterSeconds(value: String): Long? = runCatching { ChronoUnit.SECONDS.between(Instant.now(), Instant.parse(value)) }.getOrNull()?.coerceAtLeast(0)

    /** RFC-1123 HTTP-date form (`Tue, 09 Dec 2026 04:00:00 GMT`) resolved against UTC. */
    private fun httpDateRetryAfterSeconds(value: String): Long? =
        runCatching {
            val httpDate = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).withZoneSameInstant(ZoneOffset.UTC)
            ChronoUnit.SECONDS.between(Instant.now(), httpDate.toInstant())
        }.getOrNull()?.coerceAtLeast(0)

    /** ISO-8601 instant → epoch ms, or null when absent/unparsable. */
    fun isoToEpochMs(iso: String?): Long? = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    // ------------------------------------------------------------------
    // Result constructors
    // ------------------------------------------------------------------

    /** The deadline-exceeded receipt answer: the transfer stays reserved and followable. */
    fun grantPending(
        receipt: String,
        httpStatus: Int,
        retryAfterSeconds: Long?,
        message: String,
    ): FaucetClaimV2Result =
        FaucetClaimV2Result(
            kind = ClaimOutcomeKind.Unknown,
            reason = REASON_GRANT_PENDING,
            receipt = receipt,
            message = message,
            retryAfterSeconds = retryAfterSeconds,
            httpStatus = httpStatus,
        )

    fun unknown(
        httpStatus: Int,
        detail: String,
    ): FaucetClaimV2Result = FaucetClaimV2Result(kind = ClaimOutcomeKind.Unknown, message = detail, httpStatus = httpStatus)

    fun refused(
        httpStatus: Int,
        reason: String?,
        action: String?,
        message: String,
    ): FaucetClaimV2Result = FaucetClaimV2Result(kind = ClaimOutcomeKind.Refused, reason = reason, action = action, message = message.take(300), httpStatus = httpStatus)

    /** An HTML answer: declared by its content type, or a body that starts with a tag. */
    private fun isHtmlResponse(response: HttpResponse): Boolean =
        response.header("Content-Type")?.startsWith("text/html", ignoreCase = true) == true ||
            response.body.trimStart().startsWith("<")

    private fun parseObject(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()

    /** Upper bound for one pre-origin busy retry (SDK retryBusy: 1–36 s). */
    const val BUSY_RETRY_MAX_SECONDS: Long = 36L
}
