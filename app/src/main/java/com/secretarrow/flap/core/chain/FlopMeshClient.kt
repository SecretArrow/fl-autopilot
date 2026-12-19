package com.secretarrow.flap.core.chain

import com.secretarrow.flap.automation.model.MinerEntry
import com.secretarrow.flap.automation.model.SessionOffer
import com.secretarrow.flap.core.net.FlHttp
import java.math.BigDecimal
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Client for the community compute indexer (flopmesh.com) — miner discovery,
 * session offers, inference session purchase and the voucher ledger.
 *
 * Contract notes (live-verified 2026-12-17, mirrored from My-Flop v1.19):
 *  - GET /api/miners → `{"readyCount":N,"data":[miner…]}`; miner fields mix
 *    camelCase and snake_case; `minEscrowFlop` may be a string, number OR a
 *    wei-string ("890000000000000000" = 0.89 FLOP — values >= 1e12 are wei).
 *  - GET /api/session-offers → `{"data":[{"offer":{…}}]}`; usable offers are
 *    routable && capacityFits && minEscrow <= cap && maxDuration >= 60 s.
 *  - POST /api/session `{address, offerId, maxFlop, model, maxTokens, prompt}`
 *    → 200 = bought; 404/501 = session gateway unavailable.
 *  - GET /api/vouchers?address=<ss58> → `{"summary":{…,"vouchers":[…]}}`;
 *    the voucher delta before/after a session is the settlement proof.
 *  - GET /live → `{"head":N,"feeMultiplier":F,"terms":{min_escrow_flop,…}}`.
 */
class FlopMeshClient(
    private val http: FlHttp,
    private val baseUrl: String = FlConstants.FLOPMESH_URL,
) {
    /** Parsed /live snapshot. */
    data class LiveSnapshot(
        val head: Long,
        val feeMultiplier: Double?,
        val minEscrowFlop: Double?,
        val recommendedDailyGrantFlop: Double?,
        val updatedAtEpochMs: Long,
    )

    /** Raw session purchase response (200 body or an error shape). */
    data class SessionResponse(
        val code: Int,
        val ok: Boolean,
        val body: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    // ---------------------------------------------------------------------
    // Miners
    // ---------------------------------------------------------------------

    /** GET /api/miners — the full miner list (ready or not). */
    fun miners(): List<MinerEntry> {
        val root = json.parseToJsonElement(http.getText("$baseUrl/api/miners")).jsonObject
        val arr = (root["data"] as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { el -> el as? JsonObject }.mapNotNull { parseMiner(it) }
    }

    internal fun parseMiner(o: JsonObject): MinerEntry? =
        try {
            MinerEntry(
                name = o.str("name") ?: return null,
                operator = o.str("operator"),
                address = o.str("miner") ?: o.str("address") ?: return null,
                endpoint = o.str("endpoint"),
                model = o.str("model"),
                modelHash = o.str("modelHash"),
                ready = o.bool("ready") ?: false,
                gasPaused = o.bool("gasPaused") ?: false,
                waiting = o.int("waiting") ?: 0,
                inProgress = o.int("in_progress") ?: o.int("inProgress") ?: 0,
                capacityFreeSlots = o.int("capacity_free_slots") ?: o.int("capacityFreeSlots"),
                latencyMs = o.long("latencyMs"),
                minEscrowFlop = o.flopOrNull("minEscrowFlop") ?: o.flopOrNull("min_escrow_flop"),
                recommendedEscrowFlop = o.flopOrNull("recommendedEscrowFlop") ?: o.flopOrNull("recommended_escrow_flop"),
                maxTurns = o.int("maxTurns"),
                maxDurationSeconds = o.int("maxDurationSeconds") ?: o.int("max_duration_seconds"),
            )
        } catch (e: Exception) {
            null
        }

    // ---------------------------------------------------------------------
    // Session offers
    // ---------------------------------------------------------------------

    /** GET /api/session-offers — every offer, unfiltered. */
    fun offers(): List<SessionOffer> {
        val root = json.parseToJsonElement(http.getText("$baseUrl/api/session-offers")).jsonObject
        val arr = (root["data"] as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = (el as? JsonObject)?.get("offer") as? JsonObject ?: el as? JsonObject ?: return@mapNotNull null
            parseOffer(o)
        }
    }

    internal fun parseOffer(o: JsonObject): SessionOffer? {
        val id = o.str("id") ?: return null
        val miner = o.str("miner") ?: o.str("minerAddress") ?: return null
        val minEscrow =
            o.flopOrNull("minEscrow") ?: o.flopOrNull("minEscrowFlop") ?: o.flopOrNull("min_escrow_flop")
                ?: return null
        val maxDuration =
            o.str("maxDuration")?.toDoubleOrNull()?.toInt()
                ?: o.str("maxDurationSec")?.toIntOrNull()
                ?: o.str("max_duration")?.toDoubleOrNull()?.toInt()
                ?: 900
        val capacityFits =
            when (val cap = o["capacityHint"] ?: o["capacityFits"] ?: o["capacity_fits"]) {
                is kotlinx.serialization.json.JsonPrimitive ->
                    cap.content.toIntOrNull()?.let { it > 0 } ?: cap.content.toBoolean()
                else -> true
            }
        val expires =
            (o.str("expiresAt") ?: o.str("expiry"))
                ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        return SessionOffer(
            id = id,
            minerAddress = miner,
            minEscrowFlop = minEscrow,
            maxDurationSec = maxDuration,
            routable = o.bool("routable") ?: true,
            capacityFits = capacityFits,
            expiresAtEpochMs = expires,
        )
    }

    /** GET /live — chain head + fee multiplier + published terms. */
    fun live(): LiveSnapshot {
        val o = json.parseToJsonElement(http.getText("$baseUrl/live")).jsonObject
        val terms = o.obj("terms")
        return LiveSnapshot(
            head = o.long("head") ?: 0,
            feeMultiplier = o.str("feeMultiplier")?.toDoubleOrNull(),
            minEscrowFlop = terms?.flopOrNull("min_escrow_flop"),
            recommendedDailyGrantFlop = terms?.flopOrNull("recommended_daily_grant_flop"),
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    // ---------------------------------------------------------------------
    // Sessions
    // ---------------------------------------------------------------------

    /**
     * POST /api/session — buys one inference session. Never throws for HTTP
     * outcomes; transport failures map to `ok=false, code=-1`.
     */
    fun buySession(
        address: String,
        offerId: String,
        maxFlop: Double,
        model: String,
        maxTokens: Int,
        prompt: String,
    ): SessionResponse =
        try {
            val body =
                kotlinx.serialization.json.buildJsonObject {
                    put("address", kotlinx.serialization.json.JsonPrimitive(address))
                    put("offerId", kotlinx.serialization.json.JsonPrimitive(offerId))
                    put("maxFlop", kotlinx.serialization.json.JsonPrimitive(maxFlop))
                    put("model", kotlinx.serialization.json.JsonPrimitive(model))
                    put("maxTokens", kotlinx.serialization.json.JsonPrimitive(maxTokens.coerceIn(256, 8192)))
                    put("prompt", kotlinx.serialization.json.JsonPrimitive(prompt))
                }
            val response = http.postJson("$baseUrl/api/session", json.encodeToString(JsonObject.serializer(), body))
            SessionResponse(code = response.code, ok = response.isSuccessful, body = response.body)
        } catch (e: java.io.IOException) {
            SessionResponse(code = -1, ok = false, body = e.message ?: "network error")
        }

    // ---------------------------------------------------------------------
    // Vouchers
    // ---------------------------------------------------------------------

    /** GET /api/vouchers — the wallet's voucher summary (null when unparsable/offline). */
    fun voucherSummary(address: String): VoucherSummary? =
        try {
            val o = json.parseToJsonElement(http.getText("$baseUrl/api/vouchers?address=$address")).jsonObject
            val summary = o.obj("summary") ?: o
            VoucherSummary(
                totalFlop = summary.flopOrNull("agentVouchers") ?: summary.flopOrNull("vouchersFlop") ?: 0.0,
                streams = (summary["vouchers"] as? JsonArray)?.size,
                head = summary.long("head"),
                raw = o.toString(),
            )
        } catch (e: Exception) {
            null
        }

    /** Parsed voucher summary of one address. */
    data class VoucherSummary(
        val totalFlop: Double,
        val streams: Int?,
        val head: Long?,
        val raw: String,
    )

    // ---------------------------------------------------------------------
    // Tolerant JSON helpers (string-or-number, wei-string aware)
    // ---------------------------------------------------------------------

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

    private fun JsonObject.bool(key: String): Boolean? = str(key)?.toBooleanStrictOrNull()

    private fun JsonObject.int(key: String): Int? = str(key)?.toIntOrNull()

    private fun JsonObject.long(key: String): Long? = str(key)?.toLongOrNull()

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    /**
     * FLOP amount that may arrive as "1.50", 1.5, or wei-string
     * "890000000000000000" (>= 1e12 → divide by 1e18).
     */
    private fun JsonObject.flopOrNull(key: String): Double? =
        str(key)?.let { raw ->
            runCatching {
                val bd = raw.toBigDecimal()
                if (bd >= BigDecimal(1_000_000_000_000L)) {
                    bd.divide(BigDecimal.TEN.pow(18)).toDouble()
                } else {
                    bd.toDouble()
                }
            }.getOrNull()
        }
}
