package com.secretarrow.flap.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.ai.assistant.AppSettingsTool
import com.secretarrow.flap.ai.assistant.AppSettingsWriteTool
import com.secretarrow.flap.ai.assistant.AssistantSessionContext
import com.secretarrow.flap.ai.assistant.AutonomousJobs
import com.secretarrow.flap.ai.assistant.DiagnosisTool
import com.secretarrow.flap.ai.assistant.MinersTool
import com.secretarrow.flap.ai.assistant.NetworkHealthTool
import com.secretarrow.flap.ai.assistant.TaskListTool
import com.secretarrow.flap.ai.assistant.ToolExecutor
import com.secretarrow.flap.ai.assistant.WalletStatusTool
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskRuntime
import com.secretarrow.flap.core.data.db.MinerEntity
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.engine.FakeMinerDao
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.engine.NetworkMonitor
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.MainDispatcherRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * [AutonomousJobs] tests: reports aggregate REAL counts from the fakes,
 * and every mutating proposal stays a pending confirmation — nothing is
 * applied without an explicit user confirm.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class AutonomousJobsTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(kotlinx.coroutines.test.UnconfinedTestDispatcher())

    private lateinit var daos: AssistantDaoBundle
    private lateinit var wallet: FakeWalletRepository
    private lateinit var monitor: NetworkMonitor
    private lateinit var settingsRepo: FakeSettingsRepository
    private lateinit var configStore: FakeTaskConfigStore
    private lateinit var minerDao: FakeMinerDao
    private lateinit var jobs: AutonomousJobs

    @Before
    fun setUp() {
        daos = AssistantDaoBundle()
        wallet = FakeWalletRepository()
        monitor = newTestNetworkMonitor(healthyNetwork())
        settingsRepo = FakeSettingsRepository(AppSettings())
        configStore = FakeTaskConfigStore()
        minerDao = FakeMinerDao()

        val tools: Set<@JvmSuppressWildcards ToolExecutor> =
            setOf(
                DiagnosisTool(daos.logs, configStore, monitor, settingsRepo, wallet),
                NetworkHealthTool(monitor),
                WalletStatusTool(wallet, monitor),
                TaskListTool(configStore),
                MinersTool(minerDao),
                AppSettingsTool(settingsRepo),
                AppSettingsWriteTool(settingsRepo),
            )
        jobs = AutonomousJobs(tools, configStore, settingsRepo)
    }

    private fun context() =
        AssistantSessionContext(
            walletAddress = null,
            serviceState = "STOPPED",
            currentRoute = null,
            atEpochMs = 1_000_000L,
        )

    @Test
    fun `runAll executes the three jobs concurrently and merges their reports`() =
        runTest {
            // One auto-paused task → fixErrors proposes a resume pending.
            configStore.updateState(TaskId.FAUCET_CLAIM) { TaskRuntime(TaskId.FAUCET_CLAIM).copy(autoPaused = true) }
            // A misconfiguration → optimizeSettings proposes a settings diff.
            settingsRepo.update { it.copy(maxSessionEscrowFlop = 5.0, dailySpendBudgetFlop = 1.0) }

            val report = jobs.runAll(context())

            // Health sweep section is present.
            assertTrue(report.text.contains("AUTONOMOUS CHECK"))
            assertTrue(report.text.contains("Diagnosis:"))
            // Settings review section is present.
            assertTrue(report.text.contains("SETTINGS REVIEW"))
            // Error recovery section is present.
            assertTrue(report.text.contains("ERROR RECOVERY PASS"))
            // Pendings from BOTH the settings review and the error pass merged.
            assertTrue(report.pendings.any { it.name == "app_settings_write" })
            assertTrue(report.pendings.any { it.name == "task_run_now" })
        }

    @Test
    fun `checkEverything aggregates real counts from the fakes`() =
        runTest {
            // 2 real ERROR rows in the last 24 h.
            daos.logs.rows += errorLogRow("BALANCE_CHECK", "rpc unreachable", atEpochMs = 999_999)
            daos.logs.rows += errorLogRow("FAUCET_CHECK", "timeout", atEpochMs = 999_998)
            daos.logs.rows += com.secretarrow.flap.core.data.db.AutomationLogEntity(
                taskId = "VOUCHER_SYNC",
                level = "OK",
                message = "synced",
                atEpochMs = 999_997,
            )
            // One real miner.
            minerDao.rows.value =
                listOf(
                    MinerEntity(
                        address = "5Miner",
                        name = "miner-alpha",
                        operator = null,
                        endpoint = null,
                        model = "flop-default",
                        modelHash = null,
                        ready = true,
                        gasPaused = false,
                        waiting = 0,
                        inProgress = 1,
                        capacityFreeSlots = 3,
                        latencyMs = 100,
                        minEscrowFlop = 0.5,
                        recommendedEscrowFlop = 1.0,
                        maxTurns = 4,
                        maxDurationSeconds = 900,
                        firstSeenEpochMs = 0,
                        lastSeenEpochMs = 0,
                    ),
                )

            val report = jobs.checkEverything(context())
            assertTrue(report.text.contains("AUTONOMOUS CHECK"))
            // The diagnosis summary comes from the real fake data: 2 errors.
            assertTrue("expected the report to mention '2 automation error', got: ${report.text}",
                report.text.contains("2 automation error"))
            assertTrue(report.text.contains("issue(s)"))
            // Read-only job → never proposes anything.
            assertTrue(report.pendings.isEmpty())
        }

    @Test
    fun `checkEverything reports zero errors honestly when clean`() =
        runTest {
            val report = jobs.checkEverything(context())
            assertTrue(report.text.contains("0 automation error") || report.text.contains("All healthy"))
            assertTrue(report.pendings.isEmpty())
        }

    @Test
    fun `optimizeSettings proposes pendings but changes nothing`() =
        runTest {
            // Misconfigure: escrow cap above the daily budget.
            settingsRepo.update { it.copy(maxSessionEscrowFlop = 5.0, dailySpendBudgetFlop = 2.0) }

            val report = jobs.optimizeSettings(context())
            assertTrue(report.pendings.isNotEmpty())
            assertTrue(report.pendings.all { it.name == "app_settings_write" })

            // NOTHING was applied: the settings fake still holds 5.0.
            assertEquals(5.0, settingsRepo.flow.value.maxSessionEscrowFlop, 0.0)
            assertTrue(report.text.contains("NOT applied"))
        }

    @Test
    fun `optimizeSettings with sane settings proposes nothing`() =
        runTest {
            val report = jobs.optimizeSettings(context())
            assertTrue(report.pendings.isEmpty())
            assertTrue(report.text.contains("No obvious misconfigurations"))
        }

    @Test
    fun `fixErrors proposes resumes for auto-paused tasks without applying them`() =
        runTest {
            configStore.updateState(TaskId.FAUCET_CLAIM) { TaskRuntime(TaskId.FAUCET_CLAIM).copy(autoPaused = true) }
            configStore.updateState(TaskId.INFERENCE_RUN) { TaskRuntime(TaskId.INFERENCE_RUN).copy(autoPaused = true) }

            val report = jobs.fixErrors(context())
            assertEquals(2, report.pendings.size)
            assertTrue(report.pendings.all { it.name == "task_run_now" })
            assertTrue(report.text.contains("FAUCET_CLAIM"))
            assertTrue(report.text.contains("INFERENCE_RUN"))

            // Nothing was resumed: the store still shows autoPaused = true.
            assertTrue(configStore.statesFlow.value[TaskId.FAUCET_CLAIM]!!.autoPaused)
            assertTrue(configStore.statesFlow.value[TaskId.INFERENCE_RUN]!!.autoPaused)
        }

    @Test
    fun `fixErrors with no auto-paused tasks is honest about it`() =
        runTest {
            val report = jobs.fixErrors(context())
            assertTrue(report.pendings.isEmpty())
            assertTrue(report.text.contains("No auto-paused tasks"))
        }
}
