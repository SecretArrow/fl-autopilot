package com.secretarrow.flap.engine.mailbox

import com.secretarrow.flap.core.net.FlHttp
import com.secretarrow.flap.di.IoDispatcher
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * One standing offer from the FLOP mailbox
 * (`https://mailbox.testnet.flop.network/api/session-offers`), exactly as
 * live-verified 2026-12-18 (round-1 network research, scripts in
 * `/home/z/my-project/scripts/`):
 *
 *  - `miner` — the miner's SS58 address;
 *  - `minEscrow` — a wei STRING ("480000000000000000" = 0.48 FLOP; values
 *    ≥ 1e12 are wei and divide by 1e18), parsed to FLOP here;
 *  - `maxDuration` — a STRING of seconds ("3600");
 *  - `expiry` — a STRING of the expiry BLOCK NUMBER (not ISO — the mailbox
 *    is block-number based);
 *  - `nonce` + `minerSignature` — the offer's uniqueness/signature fields,
 *    kept as raw strings (signature verification is not part of this wave).
 */
data class MailboxOffer(
    /** Miner SS58 address (the offer publisher). */
    val miner: String,
    /** Minimum escrow in FLOP (wei-string → FLOP at parse time). */
    val minEscrowFlop: Double,
    /** Offer max duration in SECONDS (string seconds → Int at parse time). */
    val maxDurationSec: Int,
    /** Expiry BLOCK NUMBER (string block number → Long at parse time). */
    val expiryBlock: Long,
    /** Raw offer nonce (string as published). */
    val nonce: String,
    /** Raw miner signature over the offer (hex string as published). */
    val minerSignature: String,
)

/**
 * READ-ONLY client of the community session-offer mailbox at
 * `mailbox.testnet.flop.network` (live-verified 2026-12-18) plus the two
 * community miner-endpoint directories (flopmesh `?all=1` and
 * hayesfloptribe).
 *
 * This class performs NO spend and NO channel open — it only feeds
 * [com.secretarrow.flap.engine.farm.FarmPlanner] with candidates. The
 * purchase itself goes through the existing flopmesh gateway
 * ([com.secretarrow.flap.engine.MeshApi]).
 *
 * Live-verified wire facts this client encodes:
 *  - `GET /api/session-offers?model=<modelHash>&limit=100&offset=N` →
 *    `{"data":[{offer}...],"pagination":{"total":T,"hasMore":B}}`; paginate
 *    until `hasMore` is false, capped at [MAX_PAGES] pages.
 *  - flopmesh `GET /api/miners?all=1` → rows with `endpoint`, `modelHash`,
 *    `capacity_fits`, `cap_gflops`, and a `miner` SS58 field.
 *  - hayesfloptribe `GET /api/miners` → rows with `endpoint`, `modelHash`,
 *    `contextLength` and a miner SS58 field.
 *  - Transport errors retry [RETRIES] times (the shared [FlHttp] already
 *    retries once per call, so the loop here adds up to 4 total attempts).
 */
interface MailboxClient {
    /**
     * Every standing offer for [modelHash], paginated `limit=100` until the
     * mailbox says `hasMore=false` (hard cap [MailboxClient.MAX_PAGES] pages).
     * Malformed rows are skipped, never fatal. Throws only when every retry
     * of page 0 fails (the caller maps that to an honest error).
     */
    suspend fun fetchOffers(modelHash: String): List<MailboxOffer>

    /**
     * Miner SS58 → best-known inference endpoint, merged from flopmesh
     * `?all=1` (preferred — larger, live-verified 734 rows) and
     * hayesfloptribe (131 rows). Unreachable sources are skipped honestly;
     * the merge never throws.
     */
    suspend fun minerEndpoints(): Map<String, String>

    companion object {
        /** Pagination page cap (100 offers × 10 pages = 1000 offers max). */
        const val MAX_PAGES: Int = 10
    }
}

/**
 * Live [MailboxClient] over the shared [FlHttp] (Chrome UA per the app-wide
 * policy). All JSON parsing is defensive: a malformed row or field is
 * dropped, and a null/blank pagination flag ends the walk — the farm never
 * crashes on a malformed mailbox payload.
 */
@Singleton
class HttpMailboxClient
    @Inject
    constructor(
        private val http: FlHttp,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : MailboxClient {
        private val json = Json { ignoreUnknownKeys = true }

        override suspend fun fetchOffers(modelHash: String): List<MailboxOffer> =
            withContext(io) {
                val offers = mutableListOf<MailboxOffer>()
                var offset = 0
                var page = 0
                while (page < MailboxClient.MAX_PAGES) {
                    val body =
                        withRetries {
                            http.getText("$MAILBOX_BASE/api/session-offers?model=$modelHash&limit=$PAGE_SIZE&offset=$offset")
                        }
                    val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    val data = root?.get("data") as? JsonArray ?: break
                    data.forEach { element ->
                        (element as? JsonObject)?.let { o -> parseOffer(o)?.let(offers::add) }
                    }
                    val hasMore =
                        root
                            ?.get("pagination")
                            ?.let { it as? JsonObject }
                            ?.get("hasMore")
                            ?.let { it as? JsonPrimitive }
                            ?.content
                            ?.toBooleanStrictOrNull() ?: false
                    if (!hasMore || data.size == 0) break
                    offset += data.size
                    page++
                }
                offers
            }

        override suspend fun minerEndpoints(): Map<String, String> =
            withContext(io) {
                val merged = mutableMapOf<String, String>()
                // flopmesh first (preferred source), hayesfloptribe fills gaps.
                runCatching {
                    withRetries { http.getText("$FLOPMESH_BASE/api/miners?all=1") }
                }.getOrNull()
                    ?.let { raw -> parseEndpointRows(raw) }
                    ?.forEach { (miner, endpoint) -> merged[miner] = endpoint }
                runCatching {
                    withRetries { http.getText("$HAYES_BASE/api/miners") }
                }.getOrNull()
                    ?.let { raw -> parseEndpointRows(raw) }
                    ?.forEach { (miner, endpoint) -> if (!merged.containsKey(miner)) merged[miner] = endpoint }
                merged
            }

        // ------------------------------------------------------------------
        // Defensive parsing helpers (private + documented)
        // ------------------------------------------------------------------

        /**
         * Parses one mailbox offer row. Every field is string-typed on the wire;
         * any parse failure returns null so the caller can skip the row. The
         * wei-string rule is live-verified: values ≥ 1e12 are wei (÷1e18).
         */
        internal fun parseOffer(o: JsonObject): MailboxOffer? {
            val miner = o.str("miner") ?: return null
            val minEscrow = o.str("minEscrow")?.toFlopOrNull() ?: return null
            val maxDuration = o.str("maxDuration")?.trim()?.toIntOrNull() ?: return null
            val expiryBlock = o.str("expiry")?.trim()?.toLongOrNull() ?: return null
            return MailboxOffer(
                miner = miner,
                minEscrowFlop = minEscrow,
                maxDurationSec = maxDuration,
                expiryBlock = expiryBlock,
                nonce = o.str("nonce") ?: "",
                minerSignature = o.str("minerSignature") ?: "",
            )
        }

        /**
         * Parses one miner-directory payload (`{"data":[…], …}` or a bare array)
         * into SS58 → endpoint pairs. Rows without both a miner address and an
         * endpoint are skipped; an `endpoint` with no scheme gets `https://`.
         */
        internal fun parseEndpointRows(raw: String): Map<String, String> {
            val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return emptyMap()
            val rows =
                (root as? JsonObject)?.get("data") as? JsonArray
                    ?: root as? JsonArray
                    ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            rows.forEach { element ->
                val o = element as? JsonObject ?: return@forEach
                val miner = o.str("miner") ?: o.str("address") ?: o.str("minerAddress") ?: return@forEach
                val endpoint = o.str("endpoint")?.takeIf { it.isNotBlank() } ?: return@forEach
                out[miner] = endpoint.withHttps()
            }
            return out
        }

        /** Runs [block], retrying up to [RETRIES] total attempts on IOException. */
        private inline fun <T> withRetries(block: () -> T): T {
            var last: java.io.IOException? = null
            repeat(RETRIES) {
                try {
                    return block()
                } catch (e: java.io.IOException) {
                    last = e
                }
            }
            throw last ?: java.io.IOException("mailbox retries exhausted")
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

        /** FLOP amount from "1.50", 1.5, or wei-string "480000000000000000". */
        private fun String.toFlopOrNull(): Double? =
            runCatching {
                val bd = toBigDecimal()
                if (bd >= BigDecimal(1_000_000_000_000L)) {
                    bd.divide(BigDecimal.TEN.pow(18)).toDouble()
                } else {
                    bd.toDouble()
                }
            }.getOrNull()

        private fun String.withHttps(): String = if (startsWith("http")) this else "https://$this"

        private companion object {
            const val MAILBOX_BASE = "https://mailbox.testnet.flop.network"
            const val FLOPMESH_BASE = "https://flopmesh.com"
            const val HAYES_BASE = "https://hayesfloptribe.com"
            const val PAGE_SIZE = 100

            /** Total attempts per page request (the FlHttp layer adds its own 1×). */
            const val RETRIES = 4
        }
    }
