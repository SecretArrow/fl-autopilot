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
 *    least [MIN_DELTA_FLOP] (1e-6 — one wei-scale ledger movement, the SAME
 *    delta rule [SettlementCheckTask] and [VoucherSyncTask] bank) since that
 *    baseline, the session is marked SETTLED with the observed delta —
 *    otherwise it stays RUNNING and the message says exactly that. The old
 *    `0.5 × escrow` ratio rule was mathematically unreachable for the live
 *    protocol: a voucher is `min(paid, G_n × 2e-8)` and the G_n side caps a
 *    session at ≈0.04–0.15 FLOP while live escrows sit at 2.8+ FLOP — no
 *    delta could ever clear half of them, so every session idled to expiry.
 *    Definitive settlement bookkeeping (voucher record + transaction
 *    finalization) belongs to [SettlementCheckTask].
 *  - **EXPIRED**: when the session is older than [SESSION_EXPIRE_CAP_SEC]
 *    (300 s; the offer's own `maxDurationSec` only when it is SHORTER — a
 *    listed mailbox offer advertising 1200–5000 s must not pin the
 *    single-session buy gate shut for that long), the monitor gives up
 *    waiting — the session row moves to EXPIRED so the concurrency gate in
 *    [InferenceRunTask] re-opens and the throughput loop continues. The
 *    escrow is NOT lost: flopmesh settles completed sessions on-chain, so
 *    the recovery lane (TX_RECOVERY), [SettlementCheckTask] and
 *    [VoucherSyncTask] keep banking any late voucher delta after expiry.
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
                // The give-up timer: never longer than the 300 s cap — a
                // listed offer advertising e.g. 1200–5000 s (live mailbox
                // durations) must not hold the single-session gate shut; a
                // SHORTER offer duration still expires earlier, honestly.
                val maxDurationSec = minOf(offerDurationOrNull(session.offerId) ?: DEFAULT_MAX_DURATION_SEC, SESSION_EXPIRE_CAP_SEC)
                val expiredByDuration = now - session.boughtAtEpochMs >= maxDurationSec * 1000L

                when {
                    // Duration fully elapsed — monitor gives up; recovery re-checks.
                    expiredByDuration -> {
                        sessionDao.upsert(session.copy(status = SessionStatus.EXPIRED).toEntity())
                        expired++
                    }

                    // Voucher movement visible vs. the ledger baseline — settle
                    // honestly with the observed delta (evidence-based only).
                    movedFlop != null && movedFlop >= MIN_DELTA_FLOP -> {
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
            const val DEFAULT_MAX_DURATION_SEC = 300

            /**
             * Hard cap on the EXPIRE give-up timer: the single-session buy gate
             * reopens at ≤300 s so the spend→settle loop keeps cycling (the
             * old 900 s default idled every session to expiry because the
             * settlement evidence rule was unreachable — see class KDoc).
             */
            const val SESSION_EXPIRE_CAP_SEC = 300

            /**
             * Wei-scale voucher movement that proves settlement — the SAME
             * rule SettlementCheckTask/VoucherSyncTask bank (1e-6 FLOP).
             */
            const val MIN_DELTA_FLOP = 0.000001
        }
    }
