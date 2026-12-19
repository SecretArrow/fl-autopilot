package com.secretarrow.flap.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Timing policy (fastest-by-default world):
 *  - every task can run as fast as every 10 s (floor == 10 everywhere);
 *  - every network-facing opportunity task DEFAULTS to that 10 s floor — the
 *    network is busy, so the app scans for grants, miner slots, settlements
 *    and campaign changes at the fastest cadence it allows;
 *  - reminder-type watches (backup freshness, SDK updates) keep their
 *    weekly cadence — they are local reminders, not opportunity scans;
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
    fun `faucet claim attempts default to every 10 seconds`() {
        assertEquals(10L, TaskId.FAUCET_CLAIM.defaultIntervalSeconds)
    }

    @Test
    fun `every opportunity task defaults to its 10 second floor`() {
        val reminders = setOf(TaskId.BACKUP_CHECK, TaskId.SDK_WATCH)
        TaskId.entries
            .filter { it !in reminders }
            .forEach { task ->
                assertEquals(
                    "default of $task must be the 10 s floor (fastest cadence), was ${task.defaultIntervalSeconds}",
                    task.floorSeconds,
                    task.defaultIntervalSeconds,
                )
            }
    }

    @Test
    fun `reminder watches keep their weekly cadence`() {
        assertEquals(7 * 24 * 3600L, TaskId.BACKUP_CHECK.defaultIntervalSeconds)
        assertEquals(7 * 24 * 3600L, TaskId.SDK_WATCH.defaultIntervalSeconds)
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
