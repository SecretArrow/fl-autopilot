package com.secretarrow.flap.engine

import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.di.IoDispatcher
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Verdict of one [SpendingGuard.checkApproval] pass. [reason] is always a
 * user-readable English sentence; it doubles as the Skipped/Error message for
 * the calling engine.
 */
data class SpendDecision(
    val approved: Boolean,
    val reason: String,
    /** The largest spend that WOULD have been approved in this state (FLOP). */
    val maxSpendFlop: Double,
)

/**
 * Caps and reserves one engine wants enforced for a specific spend. Engines
 * pass their own task-level limits (from [com.secretarrow.flap.automation.TaskConfig])
 * alongside the app-level session cap; the guard applies the STRICTEST of
 * every pair.
 *
 * @param minReserveFlop wallet floor after the spend (task reserve; the guard
 *   also enforces the app-wide `lowBalanceThresholdFlop` and takes the max).
 * @param taskDailyBudgetFlop per-task rolling-day spend cap (0 = no task cap).
 * @param maxSingleFlop hard cap for this single operation (e.g. the session
 *   escrow cap `maxSessionEscrowFlop`; 0 = no per-operation cap).
 */
data class SpendCaps(
    val minReserveFlop: Double = 0.0,
    val taskDailyBudgetFlop: Double = 0.0,
    val maxSingleFlop: Double = 0.0,
)

/**
 * The single approval gate for EVERY spend in the app (session escrow, faucet
 * claim side-effects, transfers, recovery resubmissions). A money-moving
 * engine must call [checkApproval] immediately before acquiring the
 * [com.secretarrow.flap.automation.SpendLock] and abort on refusal — the
 * returned [SpendDecision.reason] goes straight into a `TaskOutcome.Skipped`.
 *
 * Rules, evaluated in order; the FIRST failure is returned:
 *  1. **Wallet exists** — the caller passes the wallet address; a null/blank
 *     address is refused (nothing to spend from).
 *  2. **Live balance truth** — the balance is fetched live via
 *     [BalanceProvider] (`free - reserved`), never trusted from a cached
 *     display value. An unreachable RPC refuses the spend conservatively
 *     ("could not verify balance") rather than spending blind.
 *  3. **Reserve floor** — `balance - planned >= max(taskMinReserve, appLowBalanceThreshold)`.
 *  4. **Global daily budget** — `transactionDao.spentSince(dayStart) + planned
 *     <= settings.dailySpendBudgetFlop` (the rolling 24 h window of ALL
 *     outbound spend across every engine).
 *  5. **Task daily budget** — `sessionDao.spendSince(dayStart) + planned <=
 *     taskDailyBudgetFlop` when a non-zero cap is given.
 *  6. **Max single operation** — `planned <= maxSingleFlop` when non-zero.
 *
 * A network-health precheck is deliberately NOT part of the gate: the RPC
 * balance read in rule 2 is the only network dependency and its failure
 * already refuses the spend. Stats endpoints (latency, head block) are
 * informational and must never block or enable a spend.
 *
 * Idempotency: engines mint one operation id via [newOpId] BEFORE the spend
 * and record it with the resulting transaction row (`TransactionEntity.note`
 * or `TaskRuntime.pendingOpId`); on retry, an already-recorded id means the
 * spend landed and must never be repeated.
 */
@Singleton
class SpendingGuard
    @Inject
    constructor(
        private val balanceProvider: BalanceProvider,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val settingsRepository: SettingsRepository,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        /**
         * Approves or refuses one planned spend.
         *
         * @param walletAddress SS58 address of the single permanent wallet (null = no wallet).
         * @param plannedFlop exact amount the engine intends to spend (FLOP, > 0).
         * @param caps task-level caps; the guard combines them with app settings.
         */
        suspend fun checkApproval(
            walletAddress: String?,
            plannedFlop: Double,
            caps: SpendCaps,
        ): SpendDecision =
            withContext(io) {
                // Rule 1 — a wallet must exist.
                val address = walletAddress
                val decision: SpendDecision =
                    when {
                        address.isNullOrBlank() -> refuse("no wallet", 0.0)
                        plannedFlop <= 0.0 || !plannedFlop.isFinite() -> refuse("invalid planned spend $plannedFlop FLOP", 0.0)
                        else -> {
                            val settings = settingsRepository.settings.first()

                            // Rule 2 — live balance is the truth (free - reserved).
                            val balance =
                                try {
                                    balanceProvider.freeFlop(address)
                                } catch (e: Exception) {
                                    return@withContext refuse(
                                        "could not verify balance: ${e.message ?: "RPC unreachable"}",
                                        0.0,
                                    )
                                }

                            // Rule 3 — reserve floor after the spend.
                            val reserve = maxOf(caps.minReserveFlop, settings.lowBalanceThresholdFlop)
                            val afterSpend = balance - plannedFlop
                            if (afterSpend < reserve) {
                                refuse(
                                    "insufficient balance: $balance FLOP available, planned $plannedFlop, reserve $reserve FLOP",
                                    (balance - reserve).coerceAtLeast(0.0),
                                )
                            } else {
                                val dayStart = System.currentTimeMillis() - DAY_MS

                                // Rule 4 — global daily budget across ALL engines.
                                val spentToday = transactionDao.spentSince(dayStart)
                                if (spentToday + plannedFlop > settings.dailySpendBudgetFlop) {
                                    refuse(
                                        "daily budget exceeded: ${formatFlop(spentToday + plannedFlop)} FLOP planned of " +
                                            "${formatFlop(settings.dailySpendBudgetFlop)} FLOP daily cap",
                                        (settings.dailySpendBudgetFlop - spentToday).coerceAtLeast(0.0),
                                    )
                                } else {
                                    // Rule 5 — per-task daily budget (0 = no task cap).
                                    val taskCap = caps.taskDailyBudgetFlop
                                    val taskSpent = if (taskCap > 0.0) sessionDao.spendSince(dayStart) else 0.0
                                    if (taskCap > 0.0 && taskSpent + plannedFlop > taskCap) {
                                        refuse(
                                            "task daily budget exceeded: ${formatFlop(taskSpent + plannedFlop)} FLOP planned " +
                                                "of ${formatFlop(taskCap)} FLOP task cap",
                                            (taskCap - taskSpent).coerceAtLeast(0.0),
                                        )
                                    } else {
                                        // Rule 6 — per-operation cap.
                                        val singleCap = caps.maxSingleFlop
                                        if (singleCap > 0.0 && plannedFlop > singleCap) {
                                            refuse(
                                                "spend ${formatFlop(plannedFlop)} FLOP exceeds the " +
                                                    "${formatFlop(singleCap)} FLOP single-operation cap",
                                                singleCap,
                                            )
                                        } else {
                                            SpendDecision(
                                                approved = true,
                                                reason = "approved: ${formatFlop(plannedFlop)} FLOP from $address",
                                                maxSpendFlop = plannedFlop,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                decision
            }

        /**
         * Mints a fresh operation id for one money-moving operation. Engines mint
         * it before the spend, record it with the transaction row and in
         * `TaskRuntime.pendingOpId`; a recorded id seen again on retry means the
         * operation already landed and must not be repeated.
         */
        fun newOpId(prefix: String): String = "$prefix-${UUID.randomUUID()}"

        private fun refuse(
            reason: String,
            maxSpendFlop: Double,
        ): SpendDecision = SpendDecision(approved = false, reason = reason, maxSpendFlop = maxSpendFlop.coerceAtLeast(0.0))

        private fun formatFlop(value: Double): String = String.format(Locale.ROOT, "%.4f", value)

        private companion object {
            const val DAY_MS = 24 * 3600 * 1000L
        }
    }
