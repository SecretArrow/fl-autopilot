package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NOTIF_FAIL_PREFIX
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * REFILL_CHECK — evaluate the refill thresholds and trigger exactly one
 * automatic faucet claim when every gate passes. The refill IS a faucet agent
 * claim, so this task delegates to the shared [FaucetClaimExecutor] — the
 * same eligibility-first, spend-locked path as FAUCET_CLAIM. Gates, in order:
 *
 * 1. wallet exists (else Skipped("no wallet"));
 * 2. free balance below the user's refillTargetFlop (else Skipped("balance
 *    above refill target") — no pointless claims). The TARGET — not the
 *    low-balance reserve — is the trigger: the reserve (lowBalanceThreshold-
 *    Flop) is what SpendingGuard keeps AFTER a session escrow, and triggering
 *    the refill at the reserve itself left a dead zone [reserve, reserve+
 *    escrow] where sessions were refused but no refill fired. Triggering at
 *    the higher target tops the wallet up while it can still fund sessions,
 *    so the spend→voucher loop never stalls waiting for a grant;
 * 3. daily refill cap (settings.maxDailyRefills): granted faucet claims
 *    counted since the start of the current UTC day (faucet_claim rows are
 *    the honest per-grant audit trail);
 * 4. the documented refill requirement — the previous grant must have been
 *    SPENT on inference first (faucet /limits minimumRefillSpendFlop):
 *    settled compute spend (SessionDao.settledSpendSince) since the last
 *    granted claim must reach that minimum, else Skipped with the reason.
 *
 * The claim executor itself re-checks local eligibility (cooldown, pools,
 * caps) inside the spend lock right before the POST — that gate IS the
 * anti-abuse enforcement; this task never bypasses it.
 */
@Singleton
class RefillCheckTask
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val faucetRepository: FaucetRepository,
        private val settingsRepository: SettingsRepository,
        private val claimDao: FaucetClaimDao,
        private val sessionDao: SessionDao,
        private val claimExecutor: FaucetClaimExecutor,
        private val notifier: Notifier,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.REFILL_CHECK

        override suspend fun execute(context: TaskContext): TaskOutcome =
            try {
                val account =
                    walletRepository.activeAccount.first()
                        ?: return TaskOutcome.Skipped("no wallet")
                val settings = settingsRepository.settings.first()

                // Gate 1: is a refill needed at all? Trigger at the TARGET —
                // see the class doc: the reserve alone left a dead zone where
                // sessions were refused but no refill fired.
                val free = account.balance?.freeFlop?.toDoubleOrNull()
                val target = settings.refillTargetFlop
                if (free != null && free >= target) {
                    return TaskOutcome.Skipped("balance above refill target (${formatMinimum(target)} FLOP)")
                }

                // Gate 2: daily refill cap (faucet_claim Granted rows since UTC day start).
                val dayStart = TimeUnit.MILLISECONDS.toDays(context.now()).let { it * TimeUnit.DAYS.toMillis(1) }
                val grantedToday =
                    claimDao
                        .observeForAccount(account.id)
                        .first()
                        .count { it.outcomeKind == ClaimOutcomeKind.Granted.name && it.requestedAtEpochMs >= dayStart }
                if (grantedToday >= settings.maxDailyRefills) {
                    return TaskOutcome.Skipped("daily refill cap reached ($grantedToday/${settings.maxDailyRefills})")
                }

                // Gate 3: the documented spend-before-refill requirement.
                val minimumSpend = faucetRepository.status.value?.minimumRefillSpendFlop
                if (minimumSpend != null && minimumSpend > 0.0) {
                    val lastGrantAt =
                        claimDao
                            .observeForAccount(account.id)
                            .first()
                            .filter { it.outcomeKind == ClaimOutcomeKind.Granted.name }
                            .maxOfOrNull { it.requestedAtEpochMs } ?: 0L
                    val settledSpend = sessionDao.settledSpendSince(lastGrantAt)
                    if (settledSpend < minimumSpend) {
                        return TaskOutcome.Skipped(
                            "refill requires ${formatMinimum(minimumSpend)} FLOP settled compute spend first",
                        )
                    }
                }

                // All gates pass → the one shared automatic claim path.
                notifyRefillStarted()
                when (val result = claimExecutor.executeAutoClaim(account.id, context.spendLock, context.now)) {
                    is ClaimExecution.Granted -> {
                        notifyRefillResult(failure = false, text = "Refilled ${formatAmount(result.amountFlop)} FLOP")
                        TaskOutcome.Ok(
                            "refill granted ${formatAmount(result.amountFlop)} FLOP",
                            mutated = true,
                        )
                    }
                    is ClaimExecution.Pending -> {
                        notifyRefillResult(failure = false, text = "Refill claim pending — receipt held for reconciliation")
                        TaskOutcome.Ok("refill claim pending — receipt held for reconciliation")
                    }
                    is ClaimExecution.Refused -> {
                        notifyRefillResult(failure = true, text = "Refill refused: ${result.reason}")
                        TaskOutcome.Skipped(result.reason)
                    }
                    is ClaimExecution.RequiresWeb -> {
                        notifyRefillResult(failure = true, text = "Refill needs the web faucet (captcha-gated pool)")
                        TaskOutcome.Skipped("web faucet required — open the web faucet")
                    }
                    is ClaimExecution.Ineligible -> {
                        notifyRefillResult(failure = true, text = "Refill not eligible: ${result.eligibility.reason}")
                        TaskOutcome.Skipped(result.eligibility.reason)
                    }
                    is ClaimExecution.Failed ->
                        TaskOutcome.Error(result.message, terminal = result.terminal)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome.Error(e.message ?: e.javaClass.simpleName)
            }

        /** "Refill started" heads-up on the WALLET_BALANCE channel (replaces itself). */
        private fun notifyRefillStarted() {
            notifier.post(
                category = NotifCategory.WALLET_BALANCE,
                id = NotifIds.eventId(NotifCategory.WALLET_BALANCE, REFILL_SEQ),
                title = "Automatic refill started",
                text = "Balance below threshold — claiming test FLOP from the faucet",
                deeplink = DEEPLINK_WALLET,
            )
        }

        /** Final refill outcome; failures carry the "[FAIL]" title prefix. */
        private fun notifyRefillResult(
            failure: Boolean,
            text: String,
        ) {
            notifier.post(
                category = NotifCategory.WALLET_BALANCE,
                id = NotifIds.eventId(NotifCategory.WALLET_BALANCE, REFILL_SEQ),
                title = if (failure) "$NOTIF_FAIL_PREFIX Refill failed" else "Refill complete",
                text = text,
                deeplink = DEEPLINK_WALLET,
            )
        }

        /** 0.5 → "0.5", 2.0 → "2" — matches the repository's refill-spend wording. */
        private fun formatMinimum(flop: Double): String = if (flop == floor(flop) && flop.isFinite()) flop.toLong().toString() else flop.toString()

        private companion object {
            /** Stable seq → the refill notification updates in place (never stacks). */
            const val REFILL_SEQ = 1
        }
    }
