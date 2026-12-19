package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.repo.WalletRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * FAUCET_CLAIM — submit ONE signed agent claim, but only when the wallet is
 * locally eligible.
 *
 * ANTI-ABUSE RULE (hard contract): the shared [FaucetClaimExecutor] gate IS
 * the enforcement — an automatic claim is only ever POSTed after the local
 * eligibility check (cooldown, stored next-eligible window, pools, caps)
 * passes INSIDE the spend lock immediately before the pipeline. This task
 * never re-POSTs while a cooldown is active or while the wallet is not
 * eligible: a gated run signs nothing and POSTs nothing. The server re-checks
 * every rule anyway and has the final word.
 *
 * Outcome mapping:
 *  - not eligible → Skipped(reason) AND the next run is pinned to the
 *    blocker's own retry window (nextEligibleAtEpochMs) via [TaskConfigStore],
 *    so the scheduler does not burn attempts against a known cooldown;
 *  - Granted → Ok("granted N FLOP", mutated=true) + FAUCET notification +
 *    FAUCET_GRANT transaction row (the executor does all three);
 *  - Refused → Skipped(reason) — the server said no, retrying now is pointless;
 *  - RequiresWeb (captcha-gated pool) → Skipped("web faucet required…");
 *  - Unknown → Ok("claim pending…") — NOT an error: the receipt is held and
 *    the FAUCET_STATUS_VERIFY / TX_RECOVERY lane owns reconciliation.
 */
@Singleton
class FaucetClaimTask
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val claimExecutor: FaucetClaimExecutor,
        private val configStore: TaskConfigStore,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.FAUCET_CLAIM

        override suspend fun execute(context: TaskContext): TaskOutcome {
            // Single permanent wallet: the active account IS the claim account.
            val account =
                walletRepository.activeAccount.first()
                    ?: return TaskOutcome.Skipped("no wallet")
            return when (val result = claimExecutor.executeAutoClaim(account.id, context.spendLock, context.now)) {
                is ClaimExecution.Ineligible -> {
                    // Pin the next run to the blocker's own window so the schedule
                    // wakes exactly when claiming can work again.
                    result.eligibility.nextEligibleAtEpochMs?.let { next ->
                        configStore.updateState(taskId) { it.copy(nextRunAtEpochMs = next) }
                    }
                    TaskOutcome.Skipped(result.eligibility.reason)
                }
                is ClaimExecution.Granted ->
                    TaskOutcome.Ok("granted ${formatAmount(result.amountFlop)} FLOP", spentFlop = 0.0, mutated = true)
                is ClaimExecution.Refused -> TaskOutcome.Skipped(result.reason)
                is ClaimExecution.RequiresWeb -> TaskOutcome.Skipped("web faucet required — open the web faucet")
                is ClaimExecution.Pending ->
                    TaskOutcome.Ok("claim pending — receipt held for reconciliation", spentFlop = 0.0, mutated = false)
                is ClaimExecution.Failed -> TaskOutcome.Error(result.message, terminal = result.terminal)
            }
        }
    }
