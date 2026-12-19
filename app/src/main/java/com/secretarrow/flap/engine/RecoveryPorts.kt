package com.secretarrow.flap.engine

import com.secretarrow.flap.core.ChainClients
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/*
 * Narrow, read-only chain ports consumed by the recovery engine
 * ([TxRecoveryTask]). They exist so the safety-critical recovery logic depends
 * on the smallest possible surface (and can be unit-tested with fakes) instead
 * of the concrete [ChainClients] holder.
 *
 * DUPLICATE-PAYMENT PREVENTION: every port here is strictly READ-ONLY. Recovery
 * must reconcile REAL on-chain state through these ports before it touches any
 * local record, and nothing in this file can submit, post or sign anything —
 * re-submission of a payment that may already have landed is structurally
 * impossible through these interfaces.
 */

/**
 * On-chain account view of one address (free balance + next transaction
 * index). Used to verify whether an ambiguous faucet claim or an unfinalized
 * grant actually landed — never to sign or submit anything.
 */
interface BalanceReader {
    /** Current free balance of [address] in FLOP (decimal-string → Double). */
    suspend fun balanceFlop(address: String): Double

    /**
     * The account's next transaction index (system_accountNextIndex). An index
     * above a locally recorded nonce proves the chain state moved past the
     * recorded snapshot — recovery uses this as finalization evidence only.
     */
    suspend fun nextNonce(address: String): Long
}

/**
 * The wallet's current total on-chain voucher balance from the flopmesh ledger
 * (null when the indexer is unreachable or the payload unparsable). Recovery
 * compares this against the last confirmed total to detect a settlement delta;
 * a null answer never counts as evidence of anything.
 */
fun interface VoucherSummaryReader {
    suspend fun voucherTotal(address: String): Double?
}

/**
 * Network deferral gate consulted by engines at the top of [execute]
 * (returning `Skipped(reason)`) so no recovery decision is ever made while the
 * device has no usable network. Production binds [NetworkMonitor]; tests bind
 * a fake. Engines are responsible for consulting it themselves — the scheduler
 * does not gate on it (other waves' tasks may adopt this later).
 */
fun interface RecoveryNetworkGate {
    /** Null when the engine may proceed; a human-readable reason when it must defer. */
    fun deferReason(): String?
}

/** [BalanceReader] backed by the real Substrate RPC ([ChainClients.substrate]). */
@Singleton
class ChainBalanceReader
    @Inject
    constructor(
        private val clients: ChainClients,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : BalanceReader {
        override suspend fun balanceFlop(address: String): Double =
            withContext(ioDispatcher) {
                clients.substrate
                    .getBalance(address)
                    .freeFlop
                    .toDouble()
            }

        override suspend fun nextNonce(address: String): Long = withContext(ioDispatcher) { clients.substrate.nextIndex(address) }
    }

/** [VoucherSummaryReader] backed by the real flopmesh indexer ([ChainClients.flopmesh]). */
@Singleton
class ChainVoucherSummaryReader
    @Inject
    constructor(
        private val clients: ChainClients,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : VoucherSummaryReader {
        override suspend fun voucherTotal(address: String): Double? = withContext(ioDispatcher) { clients.flopmesh.voucherSummary(address)?.totalFlop }
    }
