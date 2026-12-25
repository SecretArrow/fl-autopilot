package com.secretarrow.flap.engine.farm

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import com.secretarrow.flap.engine.RecoveryNetworkGate
import com.secretarrow.flap.engine.prompt.PromptForge
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * TaskId.FARM_SESSION — one pass of the playbook `offer-4turn-parallel`
 * strategy (ON by default since the 2026-12-25 voucher-yield tuning: the
 * mailbox 0.1-FLOP-escrow lane is the highest voucher-per-FLOP path, and
 * the global SpendingGuard budget still bounds total spend).
 *
 * One `execute()` = [FarmPlanner.refresh] + ONE best fitting candidate
 * through [SessionRunner.runOneSession] (mode MESH_GATEWAY — the live flopmesh
 * purchase path; DIRECT_OFFER is the honest not-implemented stub):
 *
 *  a. **Network gate** — [RecoveryNetworkGate.deferReason] non-null →
 *     `Skipped(reason)` (never farm while offline);
 *  b. **Wallet gate** — no wallet → `Skipped`;
 *  c. **Plan** — live balance + mailbox offers + on-chain capacity;
 *     `shots == 0` → `Skipped("balance affords no shots")`;
 *  d. **Run** — the best (lowest-need) FITTING candidate, unique real-work
 *     prompt from [PromptCorpus] + a session-unique id; no fitting candidate
 *     → `Skipped` listing the honest reason (no offers / no fit);
 *  e. **Record** — SessionRunner already wrote the session + escrow rows
 *     (single writer); this task adds automation-log entries and a COMPUTE
 *     notification per outcome (open/settle/fail), and maps to an honest
 *     [TaskOutcome] (SETTLED/TURNS_DONE/OPENED → Ok with the real spend;
 *     SKIPPED → Skipped; FAILED → Error).
 */
@Singleton
class FarmStrategyTask
    @Inject
    constructor(
        private val planner: FarmPlanner,
        private val runner: SessionRunner,
        private val promptForge: PromptForge,
        private val networkGate: RecoveryNetworkGate,
        private val logDao: AutomationLogDao,
        private val notifier: Notifier,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.FARM_SESSION

        /**
         * Last logged plan signature (see [planKey]); null until the first
         * plan row. At the 10 s floor a per-execute plan row was ~360 rows/hour
         * differing only in the live balance digits — the row is written only
         * when the plan MATERIALLY changes (the FaucetCheck/BalanceCheck
         * stabilization pattern).
         */
        @Volatile
        private var lastPlanKey: String? = null

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("farm session failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            // (a) Never farm while the device has no usable network.
            networkGate.deferReason()?.let { return TaskOutcome.Skipped(it) }

            // (b) A wallet must exist.
            val address = ctx.walletAddress ?: return TaskOutcome.Skipped("no wallet")

            // (c) Live plan. The activity row is written only on material
            // change, not once per execute (see planKey).
            val plan = planner.refresh(address)
            val key = planKey(plan)
            if (key != lastPlanKey) {
                lastPlanKey = key
                log(
                    level = "INFO",
                    message =
                        "plan: ${plan.shots} shot(s), balance ${plan.balanceFlop} FLOP, " +
                            "${plan.candidates.size} candidate(s), ${plan.fittingCandidates.size} fitting",
                )
            }
            if (plan.shots <= 0) {
                // STABLE skip reason — no live digits: the balance moves with
                // every settle/voucher event and alone would defeat the
                // scheduler's consecutive-repeat suppression. The live
                // balance stays on the Wallet card.
                return TaskOutcome.Skipped("balance affords no shots (need 3.2 FLOP per shot)")
            }

            // (d) Run ONE best fitting candidate.
            val best =
                plan.fittingCandidates.firstOrNull()
                    ?: return TaskOutcome.Skipped(
                        if (plan.candidates.isEmpty()) "no mailbox offers passed the gates" else "no candidate fits capacity right now",
                    )
            val prompt = forgePrompt(ctx.now())

            val result = runner.runOneSession(address, best, ChannelMode.MESH_GATEWAY, prompt)
            log(level = result.status.name, message = "shot ${best.miner}: ${result.message}")

            // (e) Notification + honest outcome mapping.
            return when (result.status) {
                FarmSessionStatus.SETTLED, FarmSessionStatus.TURNS_DONE, FarmSessionStatus.OPENED -> {
                    notify(
                        title = "Farm session ${result.status.name.lowercase()}",
                        text = result.message,
                    )
                    TaskOutcome.Ok(
                        message = result.message,
                        spentFlop = FarmMath.SESSION_COST_FLOP,
                        mutated = true,
                    )
                }
                FarmSessionStatus.SKIPPED -> {
                    notify(
                        title = "[FAIL] Farm session skipped",
                        text = result.message,
                    )
                    TaskOutcome.Skipped(result.message)
                }
                FarmSessionStatus.FAILED -> {
                    notify(
                        title = "[FAIL] Farm session failed",
                        text = result.message,
                    )
                    TaskOutcome.Error(result.message)
                }
            }
        }

        /**
         * Forges one unique real-work prompt via the shared [PromptForge] (the
         * multi-turn farm work-order brief, deterministic per session seed). The
         * voucher formula is `min(paid, G_n × 2e-8)` with G_n growing in real
         * completion tokens, so the prompt must ask for genuine work and be
         * unique per session (repeats get cache-hit and near-zero tokens).
         */
        private fun forgePrompt(sessionSeed: Long): String =
            promptForge
                .forgeFarmPrompt(turnIndex = 1, sessionSeed = sessionSeed)
                .text

        /**
         * Stable plan signature for the change detection above: the material
         * facts only — affordable shots, candidate count and the SET of
         * fitting miners (sorted; the plan's need-ordering shuffles with live
         * rates). Volatile numbers (live balance, rates, free capacity) are
         * deliberately excluded: they move every pass without changing what
         * the plan means.
         */
        private fun planKey(plan: FarmPlan): String =
            "${plan.shots}/${plan.candidates.size}/" +
                plan.fittingCandidates
                    .map { it.miner }
                    .sorted()
                    .joinToString(",")

        private suspend fun log(
            level: String,
            message: String,
        ) {
            logDao.insert(
                AutomationLogEntity(
                    taskId = taskId.name,
                    level = level,
                    message = message,
                    atEpochMs = System.currentTimeMillis(),
                ),
            )
        }

        private fun notify(
            title: String,
            text: String,
        ) {
            notifier.post(
                category = NotifCategory.COMPUTE_MINERS,
                id = NotifIds.eventId(NotifCategory.COMPUTE_MINERS, FARM_SEQ),
                title = title,
                text = text,
                deeplink = NotifDeeplinks.DASHBOARD,
            )
        }

        private companion object {
            /** Stable notification slot for farm session events (COMPUTE_MINERS 1300 + 5). */
            const val FARM_SEQ = 5
        }
    }
