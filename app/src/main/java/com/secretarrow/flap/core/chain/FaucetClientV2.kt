package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.FaucetChainInfo
import com.secretarrow.flap.core.data.model.FaucetClaimV2Result
import com.secretarrow.flap.core.data.model.FaucetPerClientSnapshot
import com.secretarrow.flap.core.data.model.FaucetPoolSnapshot
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.core.net.HttpResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * FLOP Testnet faucet client — the official signed agent-claim protocol
 * (https://faucet.flop.network, contract mirrored from @flop-labs/sdk 0.17.0
 * `claimTestnetAgentFunds`, validated live 2026-12-09).
 *
 * - `GET /chain` → faucet identity; must report testnet + the D10 genesis
 *   before a claim is signed (defends against DNS hijack / stale endpoints).
 *   Since the 0.16.1 faucet it also reports `asyncClaims` — when true the
 *   claim POST must carry `async: true` and follow asynchronous receipts.
 * - `GET /limits` → pools, per-client caps, cooldowns, grant sizes, the
 *   claim-queue depth (`agent.queue`) and the signing hold.
 * - `POST /v1/testnet/agent-claims` `{address, nonce, signature, async?}` →
 *   either the final JSON answer or, while the queue is busy, `HTTP 202`
 *   `{status:"pending", success:false, receipt:"0x…"}` + `Retry-After`. The
 *   receipt is then polled on `GET {claimPath}/status` with
 *   `Authorization: Bearer <receipt>` (never a server-supplied URL, never a
 *   second transfer) within one request deadline. The message is
 *   `flop-faucet-agent/v1|<D10 genesis>|<address>|<nonce>` and the signature
 *   is the wallet's sr25519 (SigningContext "substrate").
 *
 * Outcome rules live in [FaucetClaimProtocol]; one `faucet_busy` +
 * `queue:"busy"` pre-origin shed (HTTP 503) is retried in-request with the
 * SAME signed bytes after `Retry-After` (SDK `retryBusy`).
 */
class FaucetClientV2(
    private val http: FlHttp,
    private val faucetUrl: String = FlConstants.FAUCET_URL,
    internal val claimDeadlineMs: Long = CLAIM_DEADLINE_MS,
) {
    // ------------------------------------------------------------------
    // Claim protocol
    // ------------------------------------------------------------------

    /** The exact UTF-8 text the wallet key signs for one claim (SDK: d10AgentClaimMessage). */
    fun claimMessage(
        address: String,
        nonce: String,
    ): String = listOf(CLAIM_MESSAGE_PREFIX, FlConstants.D10_GENESIS_HASH, address, nonce).joinToString("|")

    /** True when [info] is the FLOP Testnet faucet bound to the D10 genesis. */
    fun isTestnetFaucet(info: FaucetChainInfo): Boolean = info.network == "testnet" && info.genesisHash.equals(FlConstants.D10_GENESIS_HASH, ignoreCase = true)

    /**
     * POSTs one signed claim and follows the advertised asynchronous receipt
     * within one request deadline. Never throws for HTTP outcomes — every
     * response (or transport failure) is classified into a
     * [FaucetClaimV2Result]. Only a malformed [nonce] is rejected up-front
     * (SDK contract: canonical decimal, 1–19 digits).
     *
     * [claimPath] is the server-advertised claim route from the /limits
     * snapshot; when absent (or not an absolute path) the official
     * [AGENT_CLAIM_PATH] constant is used. [asyncClaims] mirrors the /chain
     * `asyncClaims` flag: when true the POST carries `async: true` and 202
     * receipts are followed on the status lane.
     */
    fun claim(
        address: String,
        nonce: String,
        signatureHex: String,
        chatStarterToken: String? = null,
        claimPath: String? = null,
        asyncClaims: Boolean = false,
    ): FaucetClaimV2Result {
        require(nonce.toLongOrNull() != null && nonce.length in 1..19 && !nonce.startsWith("0")) {
            "nonce must be a canonical decimal of 1-19 digits"
        }
        val body =
            buildJsonObject {
                put("address", address)
                put("nonce", nonce)
                put("signature", signatureHex)
                if (asyncClaims) put("async", true)
                chatStarterToken?.let { put("chatStarterToken", it) }
            }
        val url = claimUrl(claimPath)
        val payload = Json.encodeToString(JsonObject.serializer(), body)
        return try {
            var result = submitClaim(url, payload)
            // retryBusy (SDK claimTestnetAgentFunds): one pre-origin capacity
            // shed is retried with the SAME signed bytes after Retry-After.
            val delay = result.retryAfterSeconds
            if (FaucetClaimProtocol.isBusyShed(result, delay)) {
                Thread.sleep(delay!! * MILLIS_PER_SECOND)
                result = submitClaim(url, payload)
            }
            result
        } catch (e: java.io.IOException) {
            // No HTTP metadata: ambiguous — the request may have been applied.
            FaucetClaimV2Result(
                kind = ClaimOutcomeKind.Unknown,
                message = "network error: ${e.message ?: "request failed"}",
            )
        }
    }

    /**
     * Follows ONE already-issued claim receipt on the status lane
     * (`GET {claimPath}/status`, Bearer receipt) — used to reconcile an
     * Unknown `grant_pending` record without re-POSTing anything. Still
     * pending after [deadlineMs] → Unknown `grant_pending` (the receipt is
     * carried on the result so callers keep it); settled answers classify
     * exactly like a direct claim answer.
     */
    fun claimStatus(
        receipt: String,
        claimPath: String? = null,
        deadlineMs: Long = STATUS_DEADLINE_MS,
    ): FaucetClaimV2Result {
        if (!RECEIPT_REGEX.matches(receipt)) {
            return FaucetClaimV2Result(
                kind = ClaimOutcomeKind.Unknown,
                message = "invalid claim receipt",
            )
        }
        val url = "${claimUrl(claimPath)}/status"
        return try {
            followReceipt(url, receipt, http.getRaw(url, bearerToken = receipt), System.currentTimeMillis() + deadlineMs)
        } catch (e: java.io.IOException) {
            // The status lane failing says nothing about the reserved transfer.
            FaucetClaimV2Result(
                kind = ClaimOutcomeKind.Unknown,
                reason = FaucetClaimProtocol.REASON_GRANT_PENDING,
                receipt = receipt,
                message = "network error on the claim status lane: ${e.message ?: "request failed"}",
            )
        }
    }

    /** One claim POST + the receipt-follow loop inside a fresh deadline. */
    private fun submitClaim(
        url: String,
        payload: String,
    ): FaucetClaimV2Result = followReceipt(url, null, http.postJson(url, payload), System.currentTimeMillis() + claimDeadlineMs)

    /**
     * The SDK receipt loop, expressed as one poll per frame: a 202 answer
     * carries a pending receipt (polled on `GET {url}/status`, Bearer); a
     * 503 `queue:"busy"` on the status lane retries within the deadline;
     * every other answer settles.
     */
    private fun followReceipt(
        url: String,
        receipt: String?,
        response: HttpResponse,
        deadline: Long,
    ): FaucetClaimV2Result {
        if (response.code == 202) return followPending(url, receipt, response, deadline)
        if (receipt != null && response.code == 503 && FaucetClaimProtocol.statusQueueBusy(response.body)) {
            val delay = (retryAfterSeconds(response) ?: PENDING_POLL_SECONDS).coerceAtMost(BUSY_STATUS_MAX_SECONDS)
            if (System.currentTimeMillis() + delay * MILLIS_PER_SECOND < deadline) {
                Thread.sleep(delay * MILLIS_PER_SECOND)
                return followReceipt(url, receipt, http.getRaw("$url/status", bearerToken = receipt), deadline)
            }
        }
        return settleReceipt(receipt, response)
    }

    /** The 202 pending step: validates the receipt, then polls or reports the pending grant. */
    private fun followPending(
        url: String,
        receipt: String?,
        response: HttpResponse,
        deadline: Long,
    ): FaucetClaimV2Result {
        val pending =
            FaucetClaimProtocol.parsePendingReceipt(response.body, receipt)
                ?: return FaucetClaimV2Result(kind = ClaimOutcomeKind.Unknown, message = "invalid claim receipt", httpStatus = response.code)
        val delay = retryAfterSeconds(response) ?: PENDING_POLL_SECONDS
        if (System.currentTimeMillis() + delay * MILLIS_PER_SECOND >= deadline) {
            return FaucetClaimProtocol.grantPending(pending, response.code, delay, "Grant still pending — the app will follow the receipt in the background")
        }
        Thread.sleep(delay * MILLIS_PER_SECOND)
        return followReceipt(url, pending, http.getRaw("$url/status", bearerToken = pending), deadline)
    }

    /** A non-followable answer: a receipt-held 2xx must be the definitive 200; otherwise classify. */
    private fun settleReceipt(
        receipt: String?,
        response: HttpResponse,
    ): FaucetClaimV2Result {
        if (receipt != null && response.isSuccessful && response.code != 200) {
            return FaucetClaimV2Result(kind = ClaimOutcomeKind.Unknown, receipt = receipt, message = "unexpected claim status", httpStatus = response.code)
        }
        return classify(response, receipt)
    }

    /**
     * Classifies one raw answer (exposed for tests; the classification rules
     * live in [FaucetClaimProtocol]).
     *
     * `retryAfterSeconds` prefers the `Retry-After` HEADER (delay-seconds /
     * ISO / HTTP-date) and falls back to the body's numeric
     * `retryAfterSeconds` field when the header is absent — both are stable
     * protocol fields. The body `error` PROSE is never parsed (it drifted
     * between faucet releases: "did not reach the faucet" → "was not
     * forwarded", live-observed 2026-12-09 → 2026-12-25).
     */
    internal fun classify(
        response: HttpResponse,
        receipt: String? = null,
    ): FaucetClaimV2Result {
        val result = FaucetClaimProtocol.classify(response, receipt)
        return if (result.retryAfterSeconds == null) {
            result.copy(retryAfterSeconds = bodyRetryAfterSeconds(response.body))
        } else {
            result
        }
    }

    /** The body's numeric `retryAfterSeconds` field, or null when absent/unparsable. */
    private fun bodyRetryAfterSeconds(body: String): Long? {
        val field = runCatching { Json.parseToJsonElement(body).jsonObject.longOrNull("retryAfterSeconds") }.getOrNull()
        return field?.takeIf { it >= 0 }
    }

    /** `Retry-After` as whole seconds for the receipt loop (invalid → null). */
    private fun retryAfterSeconds(response: HttpResponse): Long? =
        response
            .header("Retry-After")
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0 }

    // ------------------------------------------------------------------
    // Read-only endpoints
    // ------------------------------------------------------------------

    /** GET /chain — identity to verify before signing anything. */
    fun chainInfo(): FaucetChainInfo {
        val v = Json.parseToJsonElement(http.getText("$faucetUrl/chain")).jsonObject
        val bot = v.obj("technocoreBot")
        return FaucetChainInfo(
            network = v.str("network") ?: "",
            chain = v.str("chain") ?: "",
            genesisHash = v.str("genesisHash") ?: "",
            caip2 = v.str("caip2"),
            ss58Format = v.longOrNull("ss58Format")?.toInt() ?: FlConstants.FLOP_SS58_FORMAT,
            decimals = v.longOrNull("decimals")?.toInt() ?: FlConstants.FLOP_DECIMALS,
            tokenSymbol = v.str("tokenSymbol") ?: FlConstants.TOKEN_SYMBOL,
            rpc = v.str("rpc") ?: "",
            faucetBotDid = bot?.str("did"),
            faucetBotRoom = bot?.str("room"),
            asyncClaims = v.boolOrNull("asyncClaims"),
        )
    }

    /**
     * GET /limits — full pools/caps/cooldown snapshot. FLOP amounts arrive as
     * string-or-number and sometimes FRACTIONAL ("53924578.75") — they floor
     * to whole units so a decimal point never parses to zero and falsely
     * reads as an exhausted budget. The `agent.queue` block (waiting/capacity/
     * accepting) describes the asynchronous claim queue; a root `signingHeld`
     * marks a faucet that holds new grants.
     */
    fun status(): FaucetStatusSnapshot {
        val v = Json.parseToJsonElement(http.getText("$faucetUrl/limits")).jsonObject
        val faucet = v.obj("faucet") ?: JsonObject(emptyMap())
        val agent = faucet.obj("agent") ?: JsonObject(emptyMap())
        val daily = faucet.obj("dailyCap") ?: JsonObject(emptyMap())
        val chat = agent.obj("chatStarter") ?: JsonObject(emptyMap())
        val pools = agent.obj("pools") ?: JsonObject(emptyMap())
        val queue = agent.obj("queue") ?: JsonObject(emptyMap())
        // The live /limits payload nests perClient under faucet; older payloads
        // exposed it at the root — prefer the nested block, keep the fallback.
        val perClient = faucet.obj("perClient") ?: v.obj("perClient") ?: JsonObject(emptyMap())
        val claimService = v.obj("claimService") ?: JsonObject(emptyMap())
        return FaucetStatusSnapshot(
            status = faucet.str("status") ?: "unknown",
            funded = faucet.boolOrNull("funded") ?: false,
            balanceFlop = faucet.flooredLongOrNull("balanceFlop") ?: 0L,
            minBalanceFlop = faucet.flooredLongOrNull("minBalanceFlop") ?: 0L,
            dailyCapLimitFlop = daily.flooredLongOrNull("limitFlop") ?: 0L,
            dailyCapUsedFlop = daily.flooredLongOrNull("usedFlop") ?: 0L,
            dailyCapRemainingFlop = daily.flooredLongOrNull("remainingFlop") ?: 0L,
            grantFlop = agent.flooredLongOrNull("grantFlop") ?: 0L,
            refillFlop = agent.flooredLongOrNull("refillFlop") ?: 0L,
            rolling24hCapFlop = agent.flooredLongOrNull("rolling24HourCapFlop") ?: 0L,
            minimumRefillSpendFlop = agent.doubleOrNull("minimumRefillSpendFlop") ?: 0.5,
            cooldownSeconds = agent.longOrNull("cooldownSeconds") ?: 0,
            pendingGrants = faucet.longOrNull("pendingGrants")?.toInt() ?: 0,
            chatStarterAvailable = chat.boolOrNull("available") ?: false,
            chatStarterSitekey = chat.str("sitekey"),
            ordinaryStarterPool = pools.parsePool("ordinaryStarter"),
            refillPool = pools.parsePool("refill"),
            chatStarterPool = pools.parsePool("chatStarter"),
            perClient = parsePerClient(perClient),
            asOfEpochMs = System.currentTimeMillis(),
            dailyCapNextFreeAtEpochMs = FaucetClaimProtocol.isoToEpochMs(daily.str("nextFreeAt")),
            rolloverRequiresSpend = agent.boolOrNull("rolloverRequiresSpend"),
            claimPath = agent.str("claimPath"),
            faucetSigner = faucet.str("signer"),
            indexerReady = claimService.boolOrNull("indexerReady"),
            queueWaiting = queue.longOrNull("waiting")?.toInt(),
            queueCapacity = queue.longOrNull("capacity")?.toInt(),
            queueAccepting = queue.boolOrNull("accepting"),
            signingHeld = v.boolOrNull("signingHeld"),
        )
    }

    /** Builds the per-client (per-IP) block, or null when the server hides it. */
    private fun parsePerClient(perClient: JsonObject): FaucetPerClientSnapshot? =
        FaucetPerClientSnapshot(
            ipGrantsPerDay = perClient.longOrNull("ipGrantsPerDay")?.toInt() ?: 0,
            ipRangeGrantsPerDay = perClient.longOrNull("ipRangeGrantsPerDay")?.toInt() ?: 0,
            ipCooldownSeconds = perClient.longOrNull("ipCooldownSeconds") ?: 0,
        ).takeIf { it.ipGrantsPerDay > 0 }

    /** One rolling faucet pool (starter / refill / chat starter). */
    private fun JsonObject?.parsePool(key: String): FaucetPoolSnapshot? {
        val p = this?.obj(key) ?: return null
        return FaucetPoolSnapshot(
            limitFlop = p.flooredLongOrNull("limitFlop") ?: 0L,
            usedFlop = p.flooredLongOrNull("usedFlop") ?: 0L,
            remainingFlop = p.flooredLongOrNull("remainingFlop") ?: 0L,
            nextFreeAtEpochMs = FaucetClaimProtocol.isoToEpochMs(p.str("nextFreeAt")),
        )
    }

    /** Absolute claim URL for [claimPath] (official constant when absent/relative). */
    private fun claimUrl(claimPath: String?): String {
        val route = claimPath?.takeIf { it.startsWith("/") } ?: AGENT_CLAIM_PATH
        return "${faucetUrl.trimEnd('/')}/${route.trimStart('/')}"
    }

    companion object {
        /** Official claim message prefix (SDK: d10AgentClaimMessage). */
        const val CLAIM_MESSAGE_PREFIX = "flop-faucet-agent/v1"

        /** The D10 Testnet faucet's agent claim route. */
        const val AGENT_CLAIM_PATH = "/v1/testnet/agent-claims"

        /** One claim POST (plus its receipt follow-up) is bounded to this budget (SDK default 30 s). */
        internal const val CLAIM_DEADLINE_MS: Long = 30_000L

        /** Receipt-only reconciliation follows the status lane for at most this long. */
        internal const val STATUS_DEADLINE_MS: Long = 15_000L

        /** Default poll delay after a 202 pending receipt when Retry-After is absent (SDK: 3 s). */
        private const val PENDING_POLL_SECONDS: Long = 3L

        /** Upper bound for one status-lane busy retry delay (SDK: min(Retry-After, 30 s)). */
        private const val BUSY_STATUS_MAX_SECONDS: Long = 30L

        /** SDK receipt shape: `0x` + 32 lowercase hex chars. */
        private val RECEIPT_REGEX = Regex("^0x[0-9a-f]{32}$")

        private const val MILLIS_PER_SECOND: Long = 1_000L
    }
}
