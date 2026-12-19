package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * TaskId.SESSION_MONITOR — follows bought sessions until they show evidence
 * of completion.
 *
 * flopmesh documents no per-session GET endpoint, so this task is honest
 * about what it can observe:
 *
 *  - **PENDING → RUNNING**: the buy was confirmed (HTTP 200), so the session
 *    exists; after one monitor pass it is considered running.
 *  - **Settlement evidence**: the voucher summary is polled once per pass and
 *    compared against the last CONFIRMED voucher total recorded in the
 *    voucher ledger (`VoucherDao.lastConfirmedTotal` — the same baseline
 *    [SettlementCheckTask] uses). When the wallet's total voucher moved by at
 *    least 50 % of the session escrow since that baseline, the session is
 *    marked SETTLED with the observed delta — otherwise it stays RUNNING and
 *    the message says exactly that. Definitive settlement bookkeeping
 *    (voucher record + transaction finalization) belongs to
 *    [SettlementCheckTask].
 *  - **EXPIRED**: when the offer's advertised `maxDurationSec` (default
 *    [DEFAULT_MAX_DURATION_SEC] when unknown) has fully elapsed since the
 *    buy, the monitor gives up waiting — the session row moves to EXPIRED so
 *    the concurrency gate in [InferenceRunTask] re-opens. The escrow is NOT
 *    lost: flopmesh settles completed sessions on-chain, so the recovery
 *    lane (TX_RECOVERY) and [SettlementCheckTask] keep re-checking expired
 *    sessions for a late voucher delta before any FAILED bookkeeping.
 */
@Singleton
class SessionMonitorTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val sessionDao: SessionDao,
        private val voucherDao: VoucherDao,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.SESSION_MONITOR

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("session monitor failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            val wallet = ctx.walletAddress ?: return TaskOutcome.Skipped("no wallet")
            val active = sessionDao.active().map { it.toModel() }
            if (active.isEmpty()) return TaskOutcome.Skipped("no active sessions")

            val now = ctx.now()
            var expired = 0
            var settled = 0
            var running = 0

            // One voucher poll per pass covers all active sessions (same wallet).
            val summary = meshApi.voucherSummary(wallet)
            val baseline = summary?.let { voucherDao.lastConfirmedTotal(wallet) }
            val movedFlop = summary?.let { it.totalFlop - (baseline ?: 0.0) }?.takeIf { it > 0 }

            for (session in active) {
                val maxDurationMs = (offerDurationOrNull(session.offerId) ?: DEFAULT_MAX_DURATION_SEC) * 1000L
                val expiredByDuration = now - session.boughtAtEpochMs >= maxDurationMs

                when {
                    // Duration fully elapsed — monitor gives up; recovery re-checks.
                    expiredByDuration -> {
                        sessionDao.upsert(session.copy(status = SessionStatus.EXPIRED).toEntity())
                        expired++
                    }

                    // Voucher movement visible vs. the ledger baseline — settle
                    // honestly with the observed delta (evidence-based only).
                    movedFlop != null && movedFlop >= session.escrowFlop * VOUCHER_EVIDENCE_RATIO -> {
                        sessionDao.upsert(
                            session
                                .copy(
                                    status = SessionStatus.SETTLED,
                                    settledAtEpochMs = now,
                                    voucherDeltaFlop = movedFlop,
                                ).toEntity(),
                        )
                        settled++
                    }

                    // Buy confirmed earlier — PENDING moves to RUNNING.
                    else -> {
                        if (session.status == SessionStatus.PENDING) {
                            sessionDao.upsert(session.copy(status = SessionStatus.RUNNING).toEntity())
                        }
                        running++
                    }
                }
            }

            return when {
                expired > 0 ->
                    TaskOutcome.Ok(
                        message = "$expired session(s) expired after max duration (recovery lane re-checks settlement)",
                        mutated = true,
                    )

                settled > 0 ->
                    TaskOutcome.Ok(
                        message = "$settled session(s) settled by voucher evidence (+$movedFlop FLOP)",
                        mutated = true,
                    )

                else ->
                    TaskOutcome.Ok(
                        message = if (running == 1) "1 session still running" else "$running sessions still running",
                        mutated = running > 0,
                    )
            }
        }

        /**
         * Best-effort offer duration lookup: the offer cache is the miner
         * selection's live state, not a persisted table — when the offer is
         * no longer fetchable the monitor falls back to the protocol default.
         */
        private suspend fun offerDurationOrNull(offerId: String): Int? =
            try {
                meshApi.offers().firstOrNull { it.id == offerId }?.maxDurationSec
            } catch (e: Exception) {
                null
            }

        private companion object {
            /** Protocol-typical session duration when the offer is no longer listed. */
            const val DEFAULT_MAX_DURATION_SEC = 900

            /** Voucher movement (relative to escrow) that counts as completion evidence. */
            const val VOUCHER_EVIDENCE_RATIO = 0.5
        }
    }
