package com.secretarrow.flap.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.ai.assistant.AppSettingsWriteTool
import com.secretarrow.flap.ai.assistant.AssistantSessionContext
import com.secretarrow.flap.ai.assistant.NavigateTool
import com.secretarrow.flap.ai.assistant.TaskConfigTool
import com.secretarrow.flap.ai.assistant.TaskRunNowTool
import com.secretarrow.flap.ai.assistant.TaskToggleTool
import com.secretarrow.flap.ai.assistant.ToolResult
import com.secretarrow.flap.ai.assistant.WalletStatusTool
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.MainDispatcherRule
import com.secretarrow.flap.testing.testBalance
import com.secretarrow.flap.testing.testWalletAccount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Executor tests against the shared fakes: every assertion checks REAL
 * effects (store flips, settings transforms, honest outcome mapping) —
 * never simulated success.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class AssistantToolsTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(kotlinx.coroutines.test.UnconfinedTestDispatcher())

    private lateinit var context: AssistantSessionContext

    @Before
    fun setUp() {
        context =
            AssistantSessionContext(
                walletAddress = null,
                serviceState = "STOPPED",
                currentRoute = NotifDeeplinks.DASHBOARD,
                atEpochMs = 1_000_000L,
            )
    }

    // ------------------------------------------------------------------
    // NavigateTool
    // ------------------------------------------------------------------

    @Test
    fun `navigate rejects an unknown route`() =
        runTest {
            val tool = NavigateTool()
            val result = tool.execute(mapOf("route" to "flap://evil"), context)
            assertTrue(result is ToolResult.Failure)
            assertTrue((result as ToolResult.Failure).reason.contains("unknown route"))
        }

    @Test
    fun `navigate accepts a whitelisted route and returns it as data`() =
        runTest {
            val tool = NavigateTool()
            val result = tool.execute(mapOf("route" to NotifDeeplinks.VOUCHERS), context)
            assertTrue(result is ToolResult.Success)
            val success = result as ToolResult.Success
            assertTrue(success.dataJson!!.contains(NotifDeeplinks.VOUCHERS))
        }

    @Test
    fun `navigate fails on missing route`() =
        runTest {
            val tool = NavigateTool()
            val result = tool.execute(emptyMap(), context)
            assertTrue(result is ToolResult.Failure)
        }

    // ------------------------------------------------------------------
    // TaskToggleTool
    // ------------------------------------------------------------------

    @Test
    fun `task toggle flips the store and verifies`() =
        runTest {
            val store = FakeTaskConfigStore()
            val tool = TaskToggleTool(store)
            val result = tool.execute(mapOf("taskId" to "FAUCET_CLAIM", "enabled" to "true"), context)
            assertTrue(result is ToolResult.Success)
            assertTrue(store.configsFlow.value[TaskId.FAUCET_CLAIM]!!.enabled)
        }

    @Test
    fun `task toggle rejects an unknown task and a bad flag`() =
        runTest {
            val tool = TaskToggleTool(FakeTaskConfigStore())
            assertTrue(tool.execute(mapOf("taskId" to "NOT_A_TASK", "enabled" to "true"), context) is ToolResult.Failure)
            assertTrue(tool.execute(mapOf("taskId" to "FAUCET_CLAIM", "enabled" to "maybe"), context) is ToolResult.Failure)
        }

    // ------------------------------------------------------------------
    // TaskConfigTool
    // ------------------------------------------------------------------

    @Test
    fun `task config refuses an interval below the floor`() =
        runTest {
            val store = FakeTaskConfigStore()
            val tool = TaskConfigTool(store)
            val result = tool.execute(mapOf("taskId" to "FAUCET_CHECK", "intervalSeconds" to "1"), context)
            assertTrue(result is ToolResult.Failure)
            assertTrue((result as ToolResult.Failure).reason.contains("floor"))
            // Nothing changed in the store (defaults filled in by the flow).
            val config = store.configs.first()[TaskId.FAUCET_CHECK]!!
            assertEquals(TaskId.FAUCET_CHECK.defaultIntervalSeconds, config.intervalSeconds)
        }

    @Test
    fun `task config accepts a valid interval and persists it`() =
        runTest {
            val store = FakeTaskConfigStore()
            val tool = TaskConfigTool(store)
            val result = tool.execute(mapOf("taskId" to "FAUCET_CHECK", "intervalSeconds" to "7200"), context)
            assertTrue(result is ToolResult.Success)
            assertEquals(7200L, store.configs.first()[TaskId.FAUCET_CHECK]!!.intervalSeconds)
        }

    // ------------------------------------------------------------------
    // TaskRunNowTool
    // ------------------------------------------------------------------

    @Test
    fun `task run now maps Ok Error and Skipped honestly`() =
        runTest {
            val scheduler = FakeAssistantScheduler()
            scheduler.outcomes[TaskId.BALANCE_CHECK] = TaskOutcome.Ok("balance refreshed", spentFlop = 0.5)
            scheduler.outcomes[TaskId.FAUCET_CLAIM] = TaskOutcome.Error("faucet refused", terminal = true)
            scheduler.outcomes[TaskId.VOUCHER_SYNC] = TaskOutcome.Skipped("task paused")
            val tool = TaskRunNowTool(scheduler)

            val ok = tool.execute(mapOf("taskId" to "BALANCE_CHECK"), context)
            assertTrue(ok is ToolResult.Success)
            assertTrue((ok as ToolResult.Success).summary.contains("balance refreshed"))
            assertTrue(ok.summary.contains("0.5"))

            val err = tool.execute(mapOf("taskId" to "FAUCET_CLAIM"), context)
            assertTrue(err is ToolResult.Failure)
            assertTrue((err as ToolResult.Failure).reason.contains("faucet refused"))
            assertTrue(err.reason.contains("terminal"))

            val skipped = tool.execute(mapOf("taskId" to "VOUCHER_SYNC"), context)
            assertTrue(skipped is ToolResult.Success)
            assertTrue((skipped as ToolResult.Success).summary.contains("task paused"))
        }

    @Test
    fun `task run now rejects unknown task ids`() =
        runTest {
            val tool = TaskRunNowTool(FakeAssistantScheduler())
            assertTrue(tool.execute(mapOf("taskId" to "NOPE"), context) is ToolResult.Failure)
        }

    // ------------------------------------------------------------------
    // AppSettingsWriteTool
    // ------------------------------------------------------------------

    @Test
    fun `settings write accepts a whitelisted field with a valid value`() =
        runTest {
            val settings = FakeSettingsRepository(AppSettings())
            val tool = AppSettingsWriteTool(settings)
            val result = tool.execute(mapOf("field" to "lowBalanceThresholdFlop", "value" to "2.5"), context)
            assertTrue(result is ToolResult.Success)
            assertEquals(2.5, settings.flow.value.lowBalanceThresholdFlop, 0.0)
        }

    @Test
    fun `settings write rejects an unknown field`() =
        runTest {
            val settings = FakeSettingsRepository(AppSettings())
            val tool = AppSettingsWriteTool(settings)
            val result = tool.execute(mapOf("field" to "firstRunDone", "value" to "true"), context)
            assertTrue(result is ToolResult.Failure)
            assertTrue((result as ToolResult.Failure).reason.contains("unknown field"))
            assertFalse(settings.flow.value.firstRunDone)
        }

    @Test
    fun `settings write rejects out-of-range inferenceMaxTokens`() =
        runTest {
            val settings = FakeSettingsRepository(AppSettings())
            val tool = AppSettingsWriteTool(settings)
            assertTrue(tool.execute(mapOf("field" to "inferenceMaxTokens", "value" to "100"), context) is ToolResult.Failure)
            assertTrue(tool.execute(mapOf("field" to "inferenceMaxTokens", "value" to "99999"), context) is ToolResult.Failure)
            // The boundary values are valid.
            assertTrue(tool.execute(mapOf("field" to "inferenceMaxTokens", "value" to "256"), context) is ToolResult.Success)
            assertTrue(tool.execute(mapOf("field" to "inferenceMaxTokens", "value" to "8192"), context) is ToolResult.Success)
            assertEquals(8192, settings.flow.value.inferenceMaxTokens)
        }

    // ------------------------------------------------------------------
    // WalletStatusTool
    // ------------------------------------------------------------------

    @Test
    fun `wallet status reports honestly without a wallet`() =
        runTest {
            val wallet = FakeWalletRepository()
            val monitor = newTestNetworkMonitor(healthyNetwork())
            val tool = WalletStatusTool(wallet, monitor)
            val result = tool.execute(emptyMap(), context)
            assertTrue(result is ToolResult.Success)
            val success = result as ToolResult.Success
            assertTrue(success.summary.contains("No wallet"))
            assertTrue(success.dataJson!!.contains("\"hasWallet\":false"))
        }

    @Test
    fun `wallet status reports balance and network with a wallet`() =
        runTest {
            val wallet = FakeWalletRepository()
            wallet.accountsFlow.value = listOf(testWalletAccount())
            wallet.activeIdFlow.value = "wallet-1"
            wallet.nextBalance = testBalance(free = "12.5", reserved = "0.25")
            wallet.refreshBalance("wallet-1")
            val monitor = newTestNetworkMonitor(healthyNetwork())
            val tool = WalletStatusTool(wallet, monitor)
            val result = tool.execute(emptyMap(), context)
            assertTrue(result is ToolResult.Success)
            val success = result as ToolResult.Success
            assertTrue(success.summary.contains("12.5"))
            assertTrue(success.summary.contains("rpc=online"))
        }

    @Test
    fun `wallet status marks offline endpoints honestly`() =
        runTest {
            val wallet = FakeWalletRepository()
            val monitor = newTestNetworkMonitor(offlineNetwork())
            val tool = WalletStatusTool(wallet, monitor)
            val result = tool.execute(emptyMap(), context)
            assertTrue(result is ToolResult.Success)
            assertTrue((result as ToolResult.Success).summary.contains("rpc=offline"))
        }
}
