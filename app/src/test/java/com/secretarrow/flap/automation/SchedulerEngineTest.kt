package com.secretarrow.flap.automation

import com.secretarrow.flap.core.data.db.AutomationLogEntity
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

    @Test
    fun `logRowChanged suppresses only identical consecutive rows`() {
        val engine = engine()
        assertTrue(engine.logRowChanged(TaskId.BALANCE_CHECK, "skipped: no wallet"))
        assertFalse(engine.logRowChanged(TaskId.BALANCE_CHECK, "skipped: no wallet"))
        assertTrue(engine.logRowChanged(TaskId.BALANCE_CHECK, "skipped: other reason"))
        // Manual runs always log — the user asked for them.
        assertTrue(engine.logRowChanged(TaskId.BALANCE_CHECK, "skipped: no wallet", manual = true))
        assertTrue(engine.logRowChanged(TaskId.BALANCE_CHECK, "skipped: no wallet", manual = true))
    }

    @Test
    fun `steady-state outcome rows log once until the outcome changes`() =
        runTest {
            var outcome: TaskOutcome = TaskOutcome.Skipped("no active sessions")
            val task = FixedOutcomeTask(TaskId.SESSION_MONITOR) { outcome }
            val engine = engine(task)
            configStore.updateState(TaskId.SESSION_MONITOR) { it.copy(nextRunAtEpochMs = 0L) }

            // Three consecutive 10 s runs with the SAME skip reason — the
            // activity feed keeps one row, not three (at the 10 s floor this
            // was the "why so many skips" flood).
            engine.runTick(now = { 1_000L })
            engine.runTick(now = { 11_000L })
            engine.runTick(now = { 21_000L })
            assertEquals(
                "identical consecutive rows collapse to one",
                1,
                logDao.rows.count { it.taskId == TaskId.SESSION_MONITOR.name },
            )

            // The outcome changes → a new row.
            outcome = TaskOutcome.Ok("1 session settled")
            engine.runTick(now = { 31_000L })
            assertEquals(2, logDao.rows.count { it.taskId == TaskId.SESSION_MONITOR.name })

            // Same Ok again → suppressed.
            engine.runTick(now = { 41_000L })
            assertEquals(2, logDao.rows.count { it.taskId == TaskId.SESSION_MONITOR.name })

            // Returning to the previous state is a NEW row (state change).
            outcome = TaskOutcome.Skipped("no active sessions")
            engine.runTick(now = { 51_000L })
            assertEquals(3, logDao.rows.count { it.taskId == TaskId.SESSION_MONITOR.name })
        }

    @Test
    fun `daily-cap skip logs one row and schedules the window roll-over instead of re-firing every tick`() =
        runTest {
            val task = FixedOutcomeTask(TaskId.FAUCET_CHECK) { TaskOutcome.Ok("ok") }
            val engine = engine(task)
            configStore.updateConfig(TaskId.FAUCET_CHECK) { it.copy(maxDailyOperations = 3) }
            // The window started ~2.8 h ago with the cap already spent: every
            // run must be refused until the window rolls over (+24 h).
            configStore.updateState(TaskId.FAUCET_CHECK) {
                it.copy(dayWindowStartEpochMs = 90_000_000L, dayOpsCount = 3)
            }

            engine.runTick(now = { 100_000_000L })

            // Exactly one skip row — recordSkip goes through the same
            // consecutive-repeat suppression as executed outcomes.
            assertEquals("skipped: daily operation cap reached (3)", logDao.rows.single().message)
            // nextRun moved to the daily window's roll-over moment; the OLD
            // behaviour kept a stale past nextRun so the skip re-fired (and
            // re-logged) on every ~5 s service tick for up to 24 h.
            val rollover = 90_000_000L + 24 * 3600 * 1000L
            assertEquals(rollover, configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!.nextRunAtEpochMs)

            // Repeated ticks stay quiet — the task is no longer due.
            engine.runTick(now = { 100_005_000L })
            engine.runTick(now = { 100_010_000L })
            assertEquals(0, task.runs)
            assertEquals(1, logDao.rows.size)

            // Even a stale past nextRun (state restored from an older
            // snapshot) cannot flood the feed: the identical skip row is
            // suppressed and the schedule is pushed back to the roll-over.
            configStore.updateState(TaskId.FAUCET_CHECK) { it.copy(nextRunAtEpochMs = 100_000_000L) }
            engine.runTick(now = { 100_015_000L })
            assertEquals(1, logDao.rows.size)
            assertEquals(rollover, configStore.statesFlow.value[TaskId.FAUCET_CHECK]!!.nextRunAtEpochMs)
        }

    @Test
    fun `automation log prune fires only after the hourly guard elapses`() =
        runTest {
            val engine = engine() // registry empty — only the prune can touch the log
            val day = 24 * 3600 * 1000L
            val t0 = 100 * day
            logDao.rows += AutomationLogEntity(taskId = null, level = "INFO", message = "ancient", atEpochMs = t0 - 8 * day)
            logDao.rows += AutomationLogEntity(taskId = null, level = "INFO", message = "fresh", atEpochMs = t0)

            engine.runTick(now = { t0 }) // first tick: ARMS the guard only
            engine.runTick(now = { t0 + 30 * 60 * 1000L }) // 30 min later: still guarded
            assertEquals(
                "no prune before the hour is up",
                listOf("ancient", "fresh"),
                logDao.rows.map { it.message },
            )

            engine.runTick(now = { t0 + 61 * 60 * 1000L }) // 61 min after arming
            assertEquals(
                "retention prune drops rows older than 7 days",
                listOf("fresh"),
                logDao.rows.map { it.message },
            )

            // The guard re-arms: an immediate next tick must not prune again.
            logDao.rows += AutomationLogEntity(taskId = null, level = "INFO", message = "ancient", atEpochMs = t0 - 8 * day)
            engine.runTick(now = { t0 + 61 * 60 * 1000L + 1_000L })
            assertEquals(listOf("fresh", "ancient"), logDao.rows.map { it.message })
        }
}
