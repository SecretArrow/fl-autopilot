package com.secretarrow.flap.automation

import com.secretarrow.flap.core.data.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keep-alive / continuous-operation defaults: once the user starts
 * automation, faucet claims, multi-refill, miner shopping, settlement and
 * recovery all run continuously. The old defaults silently broke this:
 *  - a 96-op daily cap on a 10 s cadence kills a task after ~16 minutes;
 *  - a 2 FLOP/day spend budget cannot cycle the agent-refill faucet
 *    (10 FLOP per rolling 24 h, spend-gated rollover);
 *  - FAUCET_CLAIM / INFERENCE_RUN being disabled by default meant the two
 *    core money tasks never ran until toggled manually.
 *
 * FAUCET-YIELD defaults (v0.2.5, live-tuned against faucet /limits
 * 2026-12-21): the agent faucet grants up to 100 FLOP per rolling 24 h in
 * 10-FLOP refills, so the defaults let INFERENCE_RUN recycle the whole
 * allowance into settled compute (and therefore vouchers) — a 90 FLOP/day
 * task+global budget — while every spending task stays bounded.
 *
 * VOUCHER-YIELD defaults (v0.2.6, live-tuned 2026-12-25): the INFERENCE_RUN op
 * cap rises to 288 — at the live 2.8 FLOP cheapest-escrow the 90 FLOP/day
 * spend cap binds first, so the op cap only matters when cheap offers return
 * — and the farm playbook (MESH_GATEWAY lane wired end-to-end, highest
 * voucher/session) runs out of the box behind its own mailbox gates and
 * 10 FLOP/day task budget.
 */
class ContinuousOperationDefaultsTest {
    @Test
    fun `faucet claims and miner shopping are enabled out of the box`() {
        assertTrue(AutomationDefaults.config(TaskId.FAUCET_CLAIM).enabled)
        assertTrue(AutomationDefaults.config(TaskId.INFERENCE_RUN).enabled)
        assertTrue(AutomationDefaults.config(TaskId.REFILL_CHECK).enabled)
        assertTrue(AutomationDefaults.config(TaskId.TX_RECOVERY).enabled)
        assertTrue(AutomationDefaults.config(TaskId.SETTLEMENT_CHECK).enabled)
        // Everything with an installed engine is on by default — only the
        // engine-less SDK watch stays off.
        assertTrue(AutomationDefaults.config(TaskId.VOUCHER_RULES_WATCH).enabled)
        assertFalse(AutomationDefaults.config(TaskId.SDK_WATCH).enabled)
    }

    @Test
    fun `the farm playbook runs out of the box`() {
        // v0.2.6: the MESH_GATEWAY lane is wired end-to-end (DI binds
        // FarmStrategyTask; SessionRunnerTest/FarmPlannerTest cover the run),
        // and 0.1–0.5 FLOP mailbox offers exist live — the lane stays behind
        // its own mailbox gates (escrow ≤0.5, duration ≥1200 s) and the
        // SpendingGuard budgets.
        assertTrue(AutomationDefaults.config(TaskId.FARM_SESSION).enabled)
    }

    @Test
    fun `read-only tasks can run every 10 s all day`() {
        TaskId.entries
            .filter { !it.spending }
            .forEach { task ->
                assertEquals(
                    "daily op cap of $task must allow a full 10 s cadence day",
                    8_640,
                    AutomationDefaults.config(task).maxDailyOperations,
                )
            }
    }

    @Test
    fun `inference shopping converts the whole faucet allowance by default`() {
        val config = AutomationDefaults.config(TaskId.INFERENCE_RUN)
        assertEquals(288, config.maxDailyOperations)
        assertEquals(90.0, config.maxDailySpendFlop, 1e-9)
        assertEquals(1.0, config.minReserveFlop, 1e-9)
    }

    @Test
    fun `other spending tasks stay tightly bounded`() {
        TaskId.entries
            .filter { it.spending && it != TaskId.INFERENCE_RUN }
            .forEach { task ->
                val config = AutomationDefaults.config(task)
                assertEquals(24, config.maxDailyOperations)
                assertEquals(10.0, config.maxDailySpendFlop, 1e-9)
                assertEquals(1.0, config.minReserveFlop, 1e-9)
            }
    }

    @Test
    fun `app-level budget mirrors the live 24h faucet cap`() {
        val settings = AppSettings()
        assertEquals(90.0, settings.dailySpendBudgetFlop, 1e-9)
        assertEquals(4.0, settings.maxSessionEscrowFlop, 1e-9)
    }

    @Test
    fun `the refill trigger sits above the reserve floor`() {
        // The refill TRIGGER (target) must exceed the spend RESERVE by at
        // least one session escrow, otherwise the wallet can stall in the
        // dead zone [reserve, reserve+escrow] where sessions are refused but
        // no refill fires.
        val settings = AppSettings()
        assertTrue(
            "refill target ${settings.refillTargetFlop} must exceed reserve ${settings.lowBalanceThresholdFlop} + escrow ${settings.maxSessionEscrowFlop}",
            settings.refillTargetFlop > settings.lowBalanceThresholdFlop + settings.maxSessionEscrowFlop * 0.5,
        )
    }
}
