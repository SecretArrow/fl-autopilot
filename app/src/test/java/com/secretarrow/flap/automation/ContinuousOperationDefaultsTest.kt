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
 */
class ContinuousOperationDefaultsTest {
    @Test
    fun `faucet claims and miner shopping are enabled out of the box`() {
        assertTrue(AutomationDefaults.config(TaskId.FAUCET_CLAIM).enabled)
        assertTrue(AutomationDefaults.config(TaskId.INFERENCE_RUN).enabled)
        assertTrue(AutomationDefaults.config(TaskId.REFILL_CHECK).enabled)
        assertTrue(AutomationDefaults.config(TaskId.TX_RECOVERY).enabled)
        assertTrue(AutomationDefaults.config(TaskId.SETTLEMENT_CHECK).enabled)
    }

    @Test
    fun `the aggressive farm playbook stays opt-in`() {
        assertFalse(AutomationDefaults.config(TaskId.FARM_SESSION).enabled)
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
    fun `spending tasks run continuously but bounded`() {
        TaskId.entries
            .filter { it.spending }
            .forEach { task ->
                val config = AutomationDefaults.config(task)
                assertEquals(24, config.maxDailyOperations)
                assertEquals(10.0, config.maxDailySpendFlop, 1e-9)
                assertEquals(1.0, config.minReserveFlop, 1e-9)
            }
    }

    @Test
    fun `app-level budget matches the faucet refill cycle`() {
        val settings = AppSettings()
        assertEquals(10.0, settings.dailySpendBudgetFlop, 1e-9)
        assertEquals(4.0, settings.maxSessionEscrowFlop, 1e-9)
    }
}
