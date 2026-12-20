package com.secretarrow.flap.automation

import com.secretarrow.flap.engine.FakeAutomationLogDao
import com.secretarrow.flap.engine.FakeNotifier
import com.secretarrow.flap.engine.FakeSpendLock
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.testing.FakeWalletRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One-script task returning a fixed outcome (counting executions). */
private class FixedOutcomeTask(
    override val taskId: TaskId,
    private val outcome: () -> TaskOutcome,
) : AutomationTask {
    var runs = 0
        private set

    override suspend fun execute(context: TaskContext): TaskOutcome {
        runs++
        return outcome()
    }
}

/**
 * Scheduler behaviour that keeps the app alive: auto-pause is SELF-HEALING
 * (a probe is scheduled and a success un-pauses the task — a flaky night can
 * no longer pause NETWORK_CHECK forever with the RPC dot stuck red) and the
 * cadence follows the USER's persisted interval, not the built-in default.
 */
class SchedulerEngineTest {
    private val logDao = FakeAutomationLogDao()
    private val notifier = FakeNotifier()
    private val configStore = FakeTaskConfigStore()
    private val walletRepository = FakeWalletRepository()

    private fun engine(vararg tasks: AutomationTask) =
        SchedulerEngine(
            configStore = configStore,
            registry = AutomationTaskRegistry(tasks.toSet()),
            walletRepository = walletRepository,
            logDao = logDao,
            notifier = notifier,
            spendLock = FakeSpendLock(),
            ioDispatcher = Dispatchers.Unconfined,
        )

    @Test
    fun `auto-pause keeps a scheduled self-retry probe instead of dying forever`() {
        val engine = engine()
        val cfg = AutomationDefaults.config(TaskId.FAUCET_CHECK)
        val state = TaskRuntime(TaskId.FAUCET_CHECK).copy(consecutiveFailures = cfg.maxRetries)

        val paused =
            engine.applyOutcome(
                TaskId.FAUCET_CHECK,
                state,
                TaskOutcome.Error("connection reset"),
                t = 100_000L,
                cfg = cfg,
            )

        assertTrue(paused.autoPaused)
        // failures=4, maxRetries=3 → first probe 60 s later, NOT null.
        assertNotNull(paused.nextRunAtEpochMs)
        assertEquals(160_000L, paused.nextRunAtEpochMs)
    }

    @Test
    fun `auto-pause probe backoff doubles and caps at 15 minutes`() {
        val engine = engine()
        // failedProbes=1 → 60 s; 2 → 120 s; beyond → capped at 900 s.
        assertEquals(60_000L, engine.autoPauseProbeBackoff(failures = 4, maxRetries = 3))
        assertEquals(120_000L, engine.autoPauseProbeBackoff(failures = 5, maxRetries = 3))
        assertEquals(900_000L, engine.autoPauseProbeBackoff(failures = 12, maxRetries = 3))
        assertEquals(900_000L, engine.autoPauseProbeBackoff(failures = 100, maxRetries = 0))
    }

    @Test
    fun `an auto-paused task resumes itself when its probe run succeeds`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Ok("rpc reachable") }
            val engine = engine(task)
            configStore.updateState(TaskId.FAUCET_CHECK) {
                it.copy(autoPaused = true, consecutiveFailures = 4, nextRunAtEpochMs = 100_000L)
            }

            val executed = engine.runTick(now = { 101_000L })

            assertTrue(executed.contains(TaskId.FAUCET_CHECK))
            val state = configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!
            assertFalse(state.autoPaused)
            assertEquals(0, state.consecutiveFailures)
            assertEquals(1, task.runs)
        }

    @Test
    fun `an auto-paused task is NOT touched before its probe time`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Ok("rpc reachable") }
            val engine = engine(task)
            configStore.updateState(TaskId.FAUCET_CHECK) {
                it.copy(autoPaused = true, consecutiveFailures = 4, nextRunAtEpochMs = 200_000L)
            }

            val executed = engine.runTick(now = { 101_000L })

            assertFalse(executed.contains(TaskId.FAUCET_CHECK))
            assertEquals(0, task.runs)
            assertTrue(configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!.autoPaused)
        }

    @Test
    fun `a failed probe keeps the task paused and doubles the probe interval`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Error("still down") }
            val engine = engine(task)
            configStore.updateState(TaskId.FAUCET_CHECK) {
                it.copy(autoPaused = true, consecutiveFailures = 4, nextRunAtEpochMs = 100_000L)
            }

            engine.runTick(now = { 101_000L })

            val state = configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!
            assertTrue(state.autoPaused)
            assertEquals(5, state.consecutiveFailures)
            assertEquals(101_000L + 120_000L, state.nextRunAtEpochMs)
        }

    @Test
    fun `the next-run cadence follows the USER's persisted interval, not the default`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Ok("ok") }
            val engine = engine(task)
            // The default FAUCET_CHECK interval is 10 s; the user chose 5 minutes.
            configStore.updateConfig(TaskId.FAUCET_CHECK) { it.copy(intervalSeconds = 300L) }

            engine.runTick(now = { 100_000L })

            val state = configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!
            assertEquals(100_000L + 300_000L, state.nextRunAtEpochMs)
        }

    @Test
    fun `a terminal error also self-heals on the slower probe clock`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Error("no engine bound", terminal = true) }
            val engine = engine(task)

            engine.runTick(now = { 100_000L })

            val state = configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!
            assertTrue(state.autoPaused)
            assertNotNull(state.nextRunAtEpochMs)
            assertEquals(160_000L, state.nextRunAtEpochMs)
        }

    @Test
    fun `auto-pause notification tells the user it recovers by itself`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Error("down") }
            val engine = engine(task)
            configStore.updateState(TaskId.FAUCET_CHECK) {
                it.copy(consecutiveFailures = 3, nextRunAtEpochMs = 100_000L)
            }

            engine.runTick(now = { 101_000L })

            // 4th failure > maxRetries → auto-paused with the self-healing copy.
            val state = configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!
            assertTrue(state.autoPaused)
            assertTrue(
                notifier.posted
                    .single()
                    .text
                    .contains("automatically"),
            )
        }
}
