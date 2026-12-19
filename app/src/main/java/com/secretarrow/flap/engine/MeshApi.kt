package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.model.MinerEntry
import com.secretarrow.flap.automation.model.SessionOffer
import com.secretarrow.flap.core.ChainClients
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Narrow, engine-facing view of the flopmesh indexer (miners, offers, live
 * terms, session purchase, voucher ledger) plus the on-chain balance read.
 *
 * Engines depend on these interfaces — never on [com.secretarrow.flap.core.chain.FlopMeshClient]
 * or [com.secretarrow.flap.core.chain.SubstrateRpc] directly — so unit tests
 * substitute in-memory fakes without Android or network stacks. All functions
 * are suspending and safe to call from any dispatcher; the production
 * implementations hop to the IO dispatcher around the blocking core clients.
 */
interface MeshApi {
    /** GET /api/miners — the full miner list (ready or not). Throws on transport failure. */
    suspend fun miners(): List<MinerEntry>

    /** GET /api/session-offers — every offer, unfiltered. Throws on transport failure. */
    suspend fun offers(): List<SessionOffer>

    /** GET /live — chain head + fee multiplier + published terms. Throws on transport failure. */
    suspend fun live(): MeshLiveSnapshot

    /**
     * POST /api/session — buys one inference session. Never throws for HTTP
     * outcomes; transport failures map to `ok=false, code=-1`.
     */
    suspend fun buySession(
        address: String,
        offerId: String,
        maxFlop: Double,
        model: String,
        maxTokens: Int,
        prompt: String,
    ): MeshSessionResult

    /** GET /api/vouchers — the wallet's voucher summary (null when unparsable/offline). */
    suspend fun voucherSummary(address: String): MeshVoucherSummary?
}

/** Parsed /live snapshot published by flopmesh (terms the voucher rules watch diffs). */
data class MeshLiveSnapshot(
    val head: Long,
    val feeMultiplier: Double?,
    val minEscrowFlop: Double?,
    val recommendedDailyGrantFlop: Double?,
    val updatedAtEpochMs: Long,
)

/** Raw session purchase response (HTTP status + body or a transport error). */
data class MeshSessionResult(
    val code: Int,
    val ok: Boolean,
    val body: String,
)

/** Voucher summary of one address: total FLOP plus stream/head metadata. */
data class MeshVoucherSummary(
    val totalFlop: Double,
    val streams: Int?,
    val head: Long?,
    val raw: String,
)

/**
 * Spendable on-chain balance source for [SpendingGuard]. The spendable balance
 * of a FLOP account is `free - reserved` (reserved balance backs on-chain
 * commitments and cannot pay escrow). Implementations return the LIVE value
 * from `state_getStorage` — never a cached display balance.
 */
interface BalanceProvider {
    /** Live spendable balance (`free - reserved`) of [address], in FLOP. */
    suspend fun freeFlop(address: String): Double
}

/**
 * [MeshApi] backed by the shared [ChainClients] flopmesh client. Every call
 * hops to the IO dispatcher because [com.secretarrow.flap.core.chain.FlopMeshClient]
 * performs blocking OkHttp IO.
 */
@Singleton
class FlopMeshMeshApi
    @Inject
    constructor(
        private val chainClients: ChainClients,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : MeshApi {
        override suspend fun miners(): List<MinerEntry> = withContext(io) { chainClients.flopmesh.miners() }

        override suspend fun offers(): List<SessionOffer> = withContext(io) { chainClients.flopmesh.offers() }

        override suspend fun live(): MeshLiveSnapshot =
            withContext(io) {
                val snapshot = chainClients.flopmesh.live()
                MeshLiveSnapshot(
                    head = snapshot.head,
                    feeMultiplier = snapshot.feeMultiplier,
                    minEscrowFlop = snapshot.minEscrowFlop,
                    recommendedDailyGrantFlop = snapshot.recommendedDailyGrantFlop,
                    updatedAtEpochMs = snapshot.updatedAtEpochMs,
                )
            }

        override suspend fun buySession(
            address: String,
            offerId: String,
            maxFlop: Double,
            model: String,
            maxTokens: Int,
            prompt: String,
        ): MeshSessionResult =
            withContext(io) {
                val response = chainClients.flopmesh.buySession(address, offerId, maxFlop, model, maxTokens, prompt)
                MeshSessionResult(code = response.code, ok = response.ok, body = response.body)
            }

        override suspend fun voucherSummary(address: String): MeshVoucherSummary? =
            withContext(io) {
                chainClients.flopmesh.voucherSummary(address)?.let { summary ->
                    MeshVoucherSummary(
                        totalFlop = summary.totalFlop,
                        streams = summary.streams,
                        head = summary.head,
                        raw = summary.raw,
                    )
                }
            }
    }

/**
 * [BalanceProvider] backed by the shared [ChainClients] Substrate RPC client.
 * Decodes `System.Account` live and returns `free - reserved` as FLOP.
 */
@Singleton
class ChainBalanceProvider
    @Inject
    constructor(
        private val chainClients: ChainClients,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : BalanceProvider {
        override suspend fun freeFlop(address: String): Double =
            withContext(io) {
                val info = chainClients.substrate.getBalance(address)
                (info.freeFlop.toDoubleOrNull() ?: 0.0) - (info.reservedFlop.toDoubleOrNull() ?: 0.0)
            }
    }
