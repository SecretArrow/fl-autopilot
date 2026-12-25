package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.automation.model.VoucherRecord
import com.secretarrow.flap.automation.model.VoucherStatus
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * TaskId.SETTLEMENT_CHECK — verifies settlement of paid sessions by observing
 * the on-chain voucher ledger (flopmesh `/api/vouchers`).
 *
 * A session is settled ONLY on evidence: the wallet's voucher total advanced
 * by at least [MIN_DELTA_FLOP] (1e-6 FLOP — one wei-scale voucher) versus the
 * last CONFIRMED total recorded in the voucher ledger while a RUNNING session
 * older than [MIN_SESSION_AGE_MS] exists. The check is conservative and
 * before/after based:
 *
 *  - `before` = `voucherDao.lastConfirmedTotal(wallet)` — the last total the
 *    app already banked as a CONFIRMED voucher record;
 *  - `after` = the live flopmesh summary total;
 *  - `delta = after - before`; `delta >= MIN_DELTA_FLOP` with an active
 *    session → that session is SETTLED (`verified = delta > 0`), a
 *    CONFIRMED `VoucherEntity` of the delta is inserted (linked to the
 *    session id) and the matching SESSION_ESCROW transaction row is marked
 *    `chainStatus = "Finalized"`.
 *
 * No delta → nothing is claimed: the outcome stays "N sessions still
 * unsettled" and the next pass re-checks. Sessions are candidates while
 * PENDING/RUNNING (`SessionDao.active()`); once the monitor marks a row
 * EXPIRED (300 s cap) it leaves this lane, and any late voucher delta is
 * banked by [VoucherSyncTask] from the on-chain ledger — attribution to the
 * session row is lost, the FLOP is not.
 */
@Singleton
class SettlementCheckTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val voucherDao: VoucherDao,
        private val notifier: Notifier,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.SETTLEMENT_CHECK

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("settlement check failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            val wallet = ctx.walletAddress ?: return TaskOutcome.Skipped("no wallet")
            val now = ctx.now()

            // Sessions worth re-checking: RUNNING, or EXPIRED (late settlement),
            // older than the settlement latency floor.
            val candidates =
                sessionDao
                    .active()
                    .map { it.toModel() }
                    .filter { now - it.boughtAtEpochMs >= MIN_SESSION_AGE_MS }
            if (candidates.isEmpty()) return TaskOutcome.Skipped("no sessions awaiting settlement")

            val summary =
                meshApi.voucherSummary(wallet)
                    ?: return TaskOutcome.Error("voucher summary unavailable (flopmesh)")

            val before = voucherDao.lastConfirmedTotal(wallet)
            val delta = summary.totalFlop - (before ?: 0.0)
            if (delta < MIN_DELTA_FLOP) {
                return TaskOutcome.Ok(
                    message = "${candidates.size} session(s) still unsettled (voucher total unchanged)",
                )
            }

            // Bank the delta against the oldest candidate (sessions settle in
            // purchase order) — the session row, the voucher ledger and the
            // transaction all move in one pass.
            val session = candidates.first()
            sessionDao.upsert(
                session
                    .copy(
                        status = SessionStatus.SETTLED,
                        settledAtEpochMs = now,
                        voucherDeltaFlop = delta,
                        verified = delta > 0.0,
                    ).toEntity(),
            )
            voucherDao.insert(
                VoucherRecord(
                    address = wallet,
                    status = VoucherStatus.CONFIRMED,
                    amountFlop = delta,
                    sessionId = session.id,
                    seenAtEpochMs = now,
                    confirmedAtEpochMs = now,
                    note = "settlement of offer ${session.offerId}",
                ).toEntity(),
            )
            finalizeEscrowTransaction(session.id, now)

            notifier.post(
                category = NotifCategory.VOUCHER,
                id = NotifIds.eventId(NotifCategory.VOUCHER, VOUCHER_CONFIRMED_SEQ),
                title = "Voucher confirmed",
                text = "Session settlement verified: +$delta FLOP in on-chain vouchers",
                deeplink = NotifDeeplinks.VOUCHERS,
            )

            val remaining = candidates.size - 1
            return TaskOutcome.Ok(
                message =
                    "session settled, voucher +$delta FLOP" +
                        (if (remaining > 0) " ($remaining still unsettled)" else ""),
                mutated = true,
            )
        }

        /** Marks the session's SESSION_ESCROW transaction row as Finalized (best-effort, by note link). */
        private suspend fun finalizeEscrowTransaction(
            sessionId: Long,
            now: Long,
        ) {
            val session = sessionDao.get(sessionId) ?: return
            val rows = transactionDao.observeRecent(200).first()
            rows
                .filter { it.kind == TxKind.SESSION_ESCROW.name }
                .firstOrNull { it.note?.contains("offer ${session.offerId}") == true }
                ?.let { row ->
                    transactionDao.upsert(
                        row.copy(chainStatus = "Finalized", finalizedAtEpochMs = now).toModel().toEntity(),
                    )
                }
        }

        private companion object {
            /** Wei-scale voucher movement that counts as a real ledger delta. */
            const val MIN_DELTA_FLOP = 0.000001

            /** Settlement latency floor before a session is worth re-checking. */
            const val MIN_SESSION_AGE_MS = 2 * 60 * 1000L

            /** Stable notification slot for "voucher confirmed". */
            const val VOUCHER_CONFIRMED_SEQ = 1
        }
    }
