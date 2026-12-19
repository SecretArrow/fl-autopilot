package com.secretarrow.flap.automation.model

import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------
// Miners
// ---------------------------------------------------------------------------

/** One miner discovered from flopmesh /api/miners. */
@Serializable
data class MinerEntry(
    val name: String,
    val operator: String? = null,
    val address: String,
    val endpoint: String? = null,
    val model: String? = null,
    val modelHash: String? = null,
    val ready: Boolean = false,
    val gasPaused: Boolean = false,
    val waiting: Int = 0,
    val inProgress: Int = 0,
    val capacityFreeSlots: Int? = null,
    val latencyMs: Long? = null,
    /** minEscrow may arrive as FLOP ("1.50") or wei-string ("890000000000000000"). */
    val minEscrowFlop: Double? = null,
    val recommendedEscrowFlop: Double? = null,
    val maxTurns: Int? = null,
    val maxDurationSeconds: Int? = null,
    val firstSeenEpochMs: Long? = null,
    val lastSeenEpochMs: Long? = null,
)

/** One session offer from flopmesh /api/session-offers. */
@Serializable
data class SessionOffer(
    val id: String,
    val minerAddress: String,
    val minEscrowFlop: Double,
    val maxDurationSec: Int = 900,
    val routable: Boolean = true,
    val capacityFits: Boolean = true,
    val expiresAtEpochMs: Long? = null,
)

/** Selection score components (explainable to the user in the Miner Manager). */
@Serializable
data class MinerScore(
    val minerAddress: String,
    val priceScore: Double,
    val availabilityScore: Double,
    val reliabilityScore: Double,
    val latencyScore: Double,
    val total: Double,
    val reasons: List<String>,
)

// ---------------------------------------------------------------------------
// Sessions & payments
// ---------------------------------------------------------------------------

enum class SessionStatus { PENDING, RUNNING, SETTLED, FAILED, EXPIRED }

/** One bought inference session (escrow payment flow). */
@Serializable
data class InferenceSession(
    val id: Long = 0,
    val offerId: String,
    val minerAddress: String,
    val model: String,
    val promptChars: Int,
    val maxTokens: Int,
    val escrowFlop: Double,
    val status: SessionStatus,
    val boughtAtEpochMs: Long,
    val settledAtEpochMs: Long? = null,
    val voucherDeltaFlop: Double? = null,
    val verified: Boolean = false,
    val responsePreview: String? = null,
)

/** One on-chain transfer (balances.transfer_keep_alive) or session payment. */
@Serializable
data class TransactionRecord(
    val id: Long = 0,
    val kind: TxKind,
    val direction: Direction,
    val address: String,
    val counterparty: String? = null,
    val amountFlop: Double,
    val feeFlop: Double? = null,
    val txHash: String? = null,
    /** Submitted / Included / Finalized — null until known. */
    val chainStatus: String? = null,
    val submittedAtEpochMs: Long,
    val finalizedAtEpochMs: Long? = null,
    val note: String? = null,
)

enum class TxKind { FAUCET_GRANT, SESSION_ESCROW, TRANSFER, RECOVERY_RESUBMIT }

enum class Direction { INBOUND, OUTBOUND }

// ---------------------------------------------------------------------------
// Vouchers
// ---------------------------------------------------------------------------

/**
 * Voucher classification is strict:
 *  - PENDING  — synced but not yet visible on-chain;
 *  - ESTIMATED — math from the voucher formula (min(paid, G_n × 2e-8)); never confirmed;
 *  - ELIGIBLE — recorded against this wallet in the flopmesh ledger;
 *  - CONFIRMED — visible in the verified on-chain voucher ledger delta.
 */
enum class VoucherStatus { PENDING, ESTIMATED, ELIGIBLE, CONFIRMED }

@Serializable
data class VoucherRecord(
    val id: Long = 0,
    val address: String,
    val status: VoucherStatus,
    val amountFlop: Double,
    val sessionId: Long? = null,
    val seenAtEpochMs: Long,
    val confirmedAtEpochMs: Long? = null,
    val note: String? = null,
)

// ---------------------------------------------------------------------------
// Network
// ---------------------------------------------------------------------------

/** Health snapshot of one endpoint (RPC/faucet/flopmesh). */
@Serializable
data class EndpointHealth(
    val endpoint: String,
    val online: Boolean,
    val latencyMs: Long? = null,
    val lastCheckedEpochMs: Long,
    val detail: String? = null,
)

/** Rolling network health of the whole FLOP ecosystem for the app. */
@Serializable
data class NetworkHealth(
    val rpcOnline: Boolean = false,
    val faucetOnline: Boolean = false,
    val flopmeshOnline: Boolean = false,
    val headBlock: Long? = null,
    val chainName: String? = null,
    val genesisHash: String? = null,
    val checkedAtEpochMs: Long = 0,
    val endpoints: List<EndpointHealth> = emptyList(),
) {
    val allOnline: Boolean get() = rpcOnline && faucetOnline && flopmeshOnline
}
