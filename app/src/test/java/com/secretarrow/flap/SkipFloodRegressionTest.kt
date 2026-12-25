package com.secretarrow.flap

import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.engine.FakeAutomationLogDao
import com.secretarrow.flap.engine.FakeBalanceProvider
import com.secretarrow.flap.engine.FakeFaucetRepository
import com.secretarrow.flap.engine.FakeMeshApi
import com.secretarrow.flap.engine.FakeNotifier
import com.secretarrow.flap.engine.FakeSessionDao
import com.secretarrow.flap.engine.FakeSpendLock
import com.secretarrow.flap.engine.FakeTransactionDao
import com.secretarrow.flap.engine.FakeVoucherDao
import com.secretarrow.flap.engine.SpendingGuard
import com.secretarrow.flap.engine.VoucherRulesWatchTask
import com.secretarrow.flap.engine.computeSettings
import com.secretarrow.flap.engine.farm.FarmPlanner
import com.secretarrow.flap.engine.farm.FarmStrategyTask
import com.secretarrow.flap.engine.farm.SessionRunner
import com.secretarrow.flap.engine.prompt.PromptForge
import com.secretarrow.flap.farm.FakeCapacityOracle
import com.secretarrow.flap.farm.FakeMailboxClient
import com.secretarrow.flap.farm.FakeNetworkGate
import com.secretarrow.flap.prompt.FakeAiTextVerifier
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.TEST_ADDRESS
import com.secretarrow.flap.testing.newTestDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * REGRESSION TESTS for the log-flood audit (I1): two of the flood sources a
 * fresh audit found despite the scheduler's consecutive-repeat suppression —
 *
 *  - VOUCHER_RULES_WATCH keyed its change-detection snapshot on the live
 *    chain `head`, which advances every block, so "Reward rules changed"
 *    fired on EVERY run (~every 10 s);
 *  - FARM_SESSION wrote a "plan: …" row per execute with only the live
 *    balance digits differing.
 *
 * (The other two — the daily-cap skip re-firing every tick and the missing
 * automation-log prune — are covered in SchedulerEngineTest.) Every port is
 * an existing in-memory fake; nothing here signs or spends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SkipFloodRegressionTest {
    private val mesh = FakeMeshApi()
    private val faucetRepository = FakeFaucetRepository()
    private val logDao = FakeAutomationLogDao()
    private val notifier = FakeNotifier()

    // Farm wiring (only the planner seam is exercised — no session runs).
    private val balance = FakeBalanceProvider()
    private val sessionDao = FakeSessionDao()
    private val transactionDao = FakeTransactionDao()
    private val voucherDao = FakeVoucherDao()
    private val settings = FakeSettingsRepository(computeSettings { copy(dailySpendBudgetFlop = 10.0) })

    private fun ctx(now: Long = 1_000L) = TaskContext(walletAddress = TEST_ADDRESS, spendLock = FakeSpendLock(), now = { now })

    // ------------------------------------------------------------------
    // VOUCHER_RULES_WATCH: head is not a rule — it must not key the diff.
    // ------------------------------------------------------------------

    @Test
    fun `rules watch stays quiet when only the chain head moved`() =
        runTest {
            val task =
                VoucherRulesWatchTask(
                    meshApi = mesh,
                    faucetRepository = faucetRepository,
                    dataStore = newTestDataStore("ruleswatch"),
                    logDao = logDao,
                    notifier = notifier,
                    io = Dispatchers.Unconfined,
                )

            // First observation stores the baseline: no row, no notification.
            val first = task.execute(ctx())
            assertTrue(first is TaskOutcome.Ok)
            assertTrue(logDao.rows.isEmpty())
            assertTrue(notifier.posted.isEmpty())

            // ONLY the head advanced (a block was mined): the rule snapshot is
            // identical, so the watch must stay quiet — no new row and no
            // "Reward rules changed" notification.
            mesh.liveResult = mesh.liveResult.copy(head = 987_654L)
            val second = task.execute(ctx(now = 2_000L))
            assertEquals("reward rules unchanged", (second as TaskOutcome.Ok).message)
            assertTrue(logDao.rows.isEmpty())
            assertTrue(notifier.posted.isEmpty())

            // A REAL rule change (fee multiplier) still logs and notifies once.
            mesh.liveResult = mesh.liveResult.copy(feeMultiplier = 2.5)
            val third = task.execute(ctx(now = 3_000L))
            assertEquals("reward rules changed", (third as TaskOutcome.Ok).message)
            assertEquals(1, logDao.rows.size)
            assertEquals("Reward rules changed", notifier.posted.single().title)
        }

    // ------------------------------------------------------------------
    // FARM_SESSION: the plan row is written only on material change.
    // ------------------------------------------------------------------

    @Test
    fun `farm plan row is logged only on material change`() =
        runTest {
            val guard = SpendingGuard(balance, sessionDao, transactionDao, settings, Dispatchers.Unconfined)
            val runner = SessionRunner(mesh, guard, FakeSpendLock(), sessionDao, transactionDao, voucherDao, Dispatchers.Unconfined)
            val planner = FarmPlanner(FakeMailboxClient(), FakeCapacityOracle(), balance, Dispatchers.Unconfined)
            val task = FarmStrategyTask(planner, runner, PromptForge(FakeAiTextVerifier()), FakeNetworkGate(), logDao, notifier, Dispatchers.Unconfined)

            balance.balance = 10.0 // floor(10 / 3.2) = 3 affordable shots

            task.execute(ctx())
            assertEquals(1, logDao.rows.count { it.message.startsWith("plan: ") })
            assertEquals(
                "plan: 3 shot(s), balance 10.0 FLOP, 0 candidate(s), 0 fitting",
                logDao.rows.single().message,
            )

            // Identical plan on the next execute → no second row.
            task.execute(ctx())
            assertEquals(1, logDao.rows.count { it.message.startsWith("plan: ") })

            // Balance-only movement (10.0 → 9.9 FLOP, shots still 3): the live
            // digits are excluded from the change key → still one row.
            balance.balance = 9.9
            task.execute(ctx())
            assertEquals(1, logDao.rows.count { it.message.startsWith("plan: ") })

            // Material change (shots 3 → 0) → exactly one new plan row.
            balance.balance = 3.0
            task.execute(ctx())
            assertEquals(2, logDao.rows.count { it.message.startsWith("plan: ") })
            val lastPlanRow = logDao.rows.last()
            assertTrue(lastPlanRow.message.startsWith("plan: 0 shot"))
        }
}
