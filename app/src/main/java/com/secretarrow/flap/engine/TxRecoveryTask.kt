package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.automation.model.VoucherStatus
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.VoucherEntity
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * TaskId.TX_RECOVERY — the last-resort reconciliation lane for money that is
 * already in flight. It NEVER signs or submits anything (the recovery ports in
 * [RecoveryPorts] are strictly read-only), so a payment that may already have
 * landed can never be re-submitted from here. Three independent lanes, each
 * isolated in its own try/catch so one failing lane never blocks the others:
 *
 *  1. **Ambiguous faucet claims** ([FaucetClaimDao.allUnreconciled]): a claim
 *     holding an async receipt is settled through the read-only status lane
 *     ([FaucetRepository.reconcileClaim] — same nonce+signature, never a fresh
 *     one). A receipt-less claim is NEVER re-POSTed: once it is older than
 *     [STALE_CLAIM_MS] (24h) the local grant ledger decides — a matching
 *     FAUCET_GRANT row means it landed (reconciled), otherwise the claim is
 *     closed as expired-lost with a manual-intervention notification. Fresh
 *     Unknowns are left to FAUCET_STATUS_VERIFY.
 *  2. **Stuck sessions** ([SessionDao.active] older than [STUCK_SESSION_MS] =
 *     3× the protocol-typical 900s max duration): the live on-chain voucher
 *     total ([VoucherSummaryReader]) is compared with the last banked
 *     CONFIRMED total ([VoucherDao.lastConfirmedTotal]). A delta ≥
 *     [MIN_DELTA_FLOP] settles the session honestly with the observed delta
 *     (SETTLED + verified + CONFIRMED voucher row); no delta marks it FAILED —
 *     never a fake SETTLED. An unreachable indexer (null total) defers the
 *     whole decision to the next pass.
 *  3. **Unfinalized faucet grants** ([TransactionDao.unfinalizedGrants]):
 *     [TransactionEntity] has no nonce column, so the recorded nonce is the
 *     wallet's cached [com.secretarrow.flap.core.data.model.AccountBalance.nonce];
 *     when [BalanceReader.nextNonce] has moved past that snapshot the chain
 *     state proves the grant landed → `chainStatus = "Finalized"`. A null
 *     cached nonce skips the grant (no evidence).
 */
@Singleton
class TxRecoveryTask
    @Inject
    constructor(
        private val claimDao: FaucetClaimDao,
        private val faucetRepository: FaucetRepository,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val voucherDao: VoucherDao,
        private val walletRepository: WalletRepository,
        private val balanceReader: BalanceReader,
        private val voucherSummaryReader: VoucherSummaryReader,
        private val networkGate: RecoveryNetworkGate,
        private val notifier: Notifier,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.TX_RECOVERY

        override suspend fun execute(context: TaskContext): TaskOutcome {
            // No recovery decision is ever made while the device has no usable
            // network — a wrong "no delta" verdict would fake a FAILED session.
            networkGate.deferReason()?.let { return TaskOutcome.Skipped(it) }
            return try {
                withContext(ioDispatcher) { run(context) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome.Error("tx recovery failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        private suspend fun run(context: TaskContext): TaskOutcome {
            val wallet = context.walletAddress ?: return TaskOutcome.Skipped("no wallet")
            val now = context.now()
            val errors = mutableListOf<String>()

            // Lane isolation: each lane runs in its own try/catch; a failing
            // lane is reported, never allowed to abort the others.
            var claims = LaneStats()
            var sessions = LaneStats()
            var grants = LaneStats()
            try {
                claims = recoverClaims(now)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                errors += "claims lane: ${e.message ?: e.javaClass.simpleName}"
            }
            try {
                sessions = recoverStuckSessions(wallet, now)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                errors += "sessions lane: ${e.message ?: e.javaClass.simpleName}"
            }
            try {
                grants = finalizeUnfinalizedGrants(now)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                errors += "grants lane: ${e.message ?: e.javaClass.simpleName}"
            }

            val parts = mutableListOf<String>()
            if (claims.reconciled > 0) parts += "${claims.reconciled} claim(s) reconciled"
            if (claims.expired > 0) parts += "${claims.expired} claim(s) expired unresolved"
            if (sessions.settled > 0) {
                parts += "${sessions.settled} session(s) settled (+${formatAmount(sessions.voucherFlop)} FLOP)"
            }
            if (sessions.failed > 0) parts += "${sessions.failed} session(s) failed (no settlement delta)"
            if (grants.finalized > 0) parts += "${grants.finalized} grant(s) finalized"
            val mutated =
                claims.reconciled + claims.expired + sessions.settled + sessions.failed + grants.finalized > 0
            val errorText =
                if (errors.isEmpty()) "" else " — lane errors: ${errors.joinToString("; ")}"

            return when {
                parts.isEmpty() && errors.isEmpty() -> TaskOutcome.Skipped("nothing to recover")
                parts.isEmpty() -> TaskOutcome.Error("tx recovery failed$errorText")
                else -> TaskOutcome.Ok(parts.joinToString(", ") + errorText, mutated = mutated)
            }
        }

        // ------------------------------------------------------------------
        // Lane 1: ambiguous faucet claims
        // ------------------------------------------------------------------

        private suspend fun recoverClaims(now: Long): LaneStats {
            val stats = LaneStats()
            for (claim in claimDao.allUnreconciled()) {
                when {
                    // Async receipt: settle on the read-only status lane (same
                    // nonce+signature — the repository never signs a fresh one).
                    claim.receipt != null -> {
                        val updated = faucetRepository.reconcileClaim(claim.toDomainRecord())
                        // Persist the reconciled verdict — otherwise the row
                        // stays unreconciled and is reprocessed every pass.
                        if (updated.kind != ClaimOutcomeKind.Unknown) {
                            claimDao.update(
                                claim.copy(
                                    reconciled = true,
                                    outcomeKind = updated.kind.name,
                                    amountFlop = updated.amountFlop ?: claim.amountFlop,
                                    txHash = updated.txHash ?: claim.txHash,
                                    transferStatus = updated.transferStatus ?: claim.transferStatus,
                                ),
                            )
                        }
                        when (updated.kind) {
                            ClaimOutcomeKind.Granted -> {
                                // The original Unknown attempt wrote no
                                // transaction row; record the grant now.
                                recordFaucetGrant(transactionDao, updated, now)
                                notifier.post(
                                    category = NotifCategory.TRANSACTIONS,
                                    id = NotifIds.eventId(NotifCategory.TRANSACTIONS, claim.id.toInt()),
                                    title = "Recovered: faucet claim granted",
                                    text = "${updated.amountFlop ?: 0L} FLOP received",
                                    deeplink = NotifDeeplinks.RECOVERY,
                                )
                                stats.reconciled++
                            }

                            ClaimOutcomeKind.Refused, ClaimOutcomeKind.RequiresWeb -> stats.reconciled++

                            // Still Unknown: the receipt stays open for the next pass.
                            ClaimOutcomeKind.Unknown -> Unit
                        }
                    }

                    // No receipt and stale: NEVER re-POST — the local grant
                    // ledger decides whether the signed request ever landed.
                    now - claim.requestedAtEpochMs > STALE_CLAIM_MS -> {
                        val landed =
                            transactionDao.observeRecent(200).first().any { row ->
                                row.kind == TxKind.FAUCET_GRANT.name &&
                                    (
                                        (claim.txHash != null && row.txHash == claim.txHash) ||
                                            row.address == claim.address
                                    )
                            }
                        claimDao.markReconciled(claim.id)
                        if (landed) {
                            notifier.post(
                                category = NotifCategory.TRANSACTIONS,
                                id = NotifIds.eventId(NotifCategory.TRANSACTIONS, claim.id.toInt()),
                                title = "Recovered: faucet grant confirmed",
                                text = "the stale claim's grant is present in the transaction ledger",
                                deeplink = NotifDeeplinks.RECOVERY,
                            )
                            stats.reconciled++
                        } else {
                            notifier.post(
                                category = NotifCategory.TRANSACTIONS,
                                id = NotifIds.eventId(NotifCategory.TRANSACTIONS, claim.id.toInt()),
                                title = "$NOTIF_FAIL_PREFIX Faucet claim expired unresolved",
                                text = "claim older than 24h with no grant on record — manual check needed",
                                deeplink = NotifDeeplinks.RECOVERY,
                            )
                            stats.expired++
                        }
                    }

                    // Fresh Unknown without receipt: leave to FAUCET_STATUS_VERIFY.
                    else -> Unit
                }
            }
            return stats
        }

        // ------------------------------------------------------------------
        // Lane 2: stuck sessions (honest settle-or-fail)
        // ------------------------------------------------------------------

        private suspend fun recoverStuckSessions(
            wallet: String,
            now: Long,
        ): LaneStats {
            val stats = LaneStats()
            val stuck =
                sessionDao
                    .active()
                    .filter { now - it.boughtAtEpochMs >= STUCK_SESSION_MS }
                    .sortedBy { it.boughtAtEpochMs } // sessions settle in purchase order
            if (stuck.isEmpty()) return stats

            // Null = indexer unreachable: NO decision this pass (missing
            // evidence is never evidence of failure).
            val onChainTotal = voucherSummaryReader.voucherTotal(wallet) ?: return stats

            for (session in stuck) {
                // Re-read per session: a delta banked against an earlier
                // session raises the baseline for the next one.
                val baseline = voucherDao.lastConfirmedTotal(wallet)
                val delta = onChainTotal - (baseline ?: 0.0)
                if (delta >= MIN_DELTA_FLOP) {
                    sessionDao.upsert(
                        session.copy(
                            status = SessionStatus.SETTLED.name,
                            settledAtEpochMs = now,
                            voucherDeltaFlop = delta,
                            verified = true,
                        ),
                    )
                    voucherDao.insert(
                        VoucherEntity(
                            address = wallet,
                            status = VoucherStatus.CONFIRMED.name,
                            amountFlop = delta,
                            sessionId = session.id,
                            seenAtEpochMs = now,
                            confirmedAtEpochMs = now,
                            note = "recovery settlement of offer ${session.offerId}",
                        ),
                    )
                    notifier.post(
                        category = NotifCategory.TRANSACTIONS,
                        id = NotifIds.eventId(NotifCategory.TRANSACTIONS, session.id.toInt()),
                        title = "Recovered: session settled",
                        text = "+${formatAmount(delta)} FLOP in on-chain vouchers after stuck session",
                        deeplink = NotifDeeplinks.RECOVERY,
                    )
                    stats.settled++
                    stats.voucherFlop += delta
                } else {
                    // Honest failure: no voucher movement after 3× max
                    // duration — never fake a SETTLED verdict.
                    sessionDao.upsert(
                        session.copy(
                            status = SessionStatus.FAILED.name,
                            settledAtEpochMs = now,
                            verified = false,
                        ),
                    )
                    notifier.post(
                        category = NotifCategory.TRANSACTIONS,
                        id = NotifIds.eventId(NotifCategory.TRANSACTIONS, session.id.toInt()),
                        title = "$NOTIF_FAIL_PREFIX Session failed without settlement",
                        text = "no voucher delta after 3x session duration — manual check needed",
                        deeplink = NotifDeeplinks.RECOVERY,
                    )
                    stats.failed++
                }
            }
            return stats
        }

        // ------------------------------------------------------------------
        // Lane 3: unfinalized faucet grants (nonce evidence)
        // ------------------------------------------------------------------

        private suspend fun finalizeUnfinalizedGrants(now: Long): LaneStats {
            val stats = LaneStats()
            val accounts = walletRepository.accounts.first()
            for (grant in transactionDao.unfinalizedGrants()) {
                // No nonce column on TransactionEntity: the recorded nonce is
                // the wallet's cached balance snapshot. Null cache → no
                // evidence → skip.
                val cachedNonce =
                    accounts.firstOrNull { it.address == grant.address }?.balance?.nonce ?: continue
                if (balanceReader.nextNonce(grant.address) > cachedNonce) {
                    transactionDao.upsert(grant.copy(chainStatus = "Finalized", finalizedAtEpochMs = now))
                    notifier.post(
                        category = NotifCategory.TRANSACTIONS,
                        id = NotifIds.eventId(NotifCategory.TRANSACTIONS, grant.id.toInt()),
                        title = "Recovered: faucet grant finalized",
                        text = "chain nonce moved past the recorded snapshot (${formatAmount(grant.amountFlop)} FLOP grant)",
                        deeplink = NotifDeeplinks.RECOVERY,
                    )
                    stats.finalized++
                }
            }
            return stats
        }

        /** Minimal entity → domain mapping for the reconcile call (same field order as the entity). */
        private fun FaucetClaimEntity.toDomainRecord(): ClaimRecord =
            ClaimRecord(
                id = id,
                accountId = accountId,
                address = address,
                nonce = nonce,
                signatureHex = signatureHex,
                requestedAtEpochMs = requestedAtEpochMs,
                kind = runCatching { ClaimOutcomeKind.valueOf(outcomeKind) }.getOrDefault(ClaimOutcomeKind.Unknown),
                amountFlop = amountFlop,
                txHash = txHash,
                transferStatus = transferStatus,
                reason = reason,
                action = action,
                message = message,
                retryAfterSeconds = retryAfterSeconds,
                nextEligibleAtEpochMs = nextEligibleAtEpochMs,
                nextFreeAtEpochMs = nextFreeAtEpochMs,
                rewardGuidance = rewardGuidance,
                inferenceSpendUrl = inferenceSpendUrl,
                reconciled = reconciled,
                receipt = receipt,
            )

        /** Per-lane mutation counters for the outcome message. */
        private data class LaneStats(
            var reconciled: Int = 0,
            var expired: Int = 0,
            var settled: Int = 0,
            var failed: Int = 0,
            var finalized: Int = 0,
            var voucherFlop: Double = 0.0,
        )

        companion object {
            /** Receipt-less Unknown claims older than this are decided from the local grant ledger. */
            const val STALE_CLAIM_MS: Long = 24 * 3600 * 1000L

            /** Protocol-typical session duration (matches SessionMonitorTask's default). */
            const val RECOVERY_SESSION_DURATION_SEC: Long = 900

            /** A session active longer than 3x the max duration is stuck. */
            const val STUCK_SESSION_MS: Long = 3 * RECOVERY_SESSION_DURATION_SEC * 1000L

            /** Wei-scale voucher movement that counts as a real ledger delta. */
            const val MIN_DELTA_FLOP: Double = 0.000001
        }
    }
