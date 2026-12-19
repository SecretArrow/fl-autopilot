package com.secretarrow.flap.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Timing policy (10-second world):
 *  - every task can run as fast as every 10 s (floor == 10 everywhere);
 *  - faucet claim attempts default to a sub-minute cadence (30 s);
 *  - the multi-refill check defaults to 10 s;
 *  - retry delays default to 10 s.
 */
class TenSecondTimingPolicyTest {
    @Test
    fun `every task floor is 10 seconds`() {
        TaskId.entries.forEach { task ->
            assertEquals("floor of $task must be 10 s", 10L, task.floorSeconds)
        }
    }

    @Test
    fun `faucet claim attempts default to a sub-minute cadence`() {
        assertTrue(
            "FAUCET_CLAIM default must be under one minute, was ${TaskId.FAUCET_CLAIM.defaultIntervalSeconds}",
            TaskId.FAUCET_CLAIM.defaultIntervalSeconds < 60L,
        )
        assertEquals(30L, TaskId.FAUCET_CLAIM.defaultIntervalSeconds)
    }

    @Test
    fun `multi-refill check defaults to 10 seconds`() {
        assertEquals(10L, TaskId.REFILL_CHECK.defaultIntervalSeconds)
        assertEquals(10L, TaskId.FAUCET_CHECK.defaultIntervalSeconds)
        assertEquals(10L, TaskId.FAUCET_STATUS_VERIFY.defaultIntervalSeconds)
        assertEquals(10L, TaskId.BALANCE_CHECK.defaultIntervalSeconds)
    }

    @Test
    fun `recommended configs retry after 10 seconds`() {
        TaskId.entries.forEach { task ->
            val config = AutomationDefaults.config(task)
            assertEquals("retry delay of $task must default to 10 s", 10L, config.retryDelaySeconds)
        }
    }

    @Test
    fun `a configured interval below the floor is clamped to 10 s`() {
        val config =
            AutomationDefaults
                .config(TaskId.REFILL_CHECK)
                .copy(intervalSeconds = 1)
        assertEquals(10L, config.effectiveIntervalSeconds)
        assertTrue(config.clamped)
    }
}
