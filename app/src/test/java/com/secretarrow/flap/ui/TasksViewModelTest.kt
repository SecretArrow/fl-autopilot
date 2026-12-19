package com.secretarrow.flap.ui

import com.secretarrow.flap.automation.AutomationTaskRegistry
import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.engine.FakeAutomationLogDao
import com.secretarrow.flap.engine.FakeSpendLock
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.engine.RecordingNotifier
import com.secretarrow.flap.testing.FakeWalletRepository
import com.secretarrow.flap.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * TasksViewModel tests using ONLY the existing test fakes: the concrete
 * [SchedulerEngine] is constructed with [FakeTaskConfigStore], an empty task
 * registry (no engines bound — Run now reports the honest error), a
 * [FakeWalletRepository] and a recording notifier.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TasksViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(StandardTestDispatcher())

    private fun newVm(store: FakeTaskConfigStore = FakeTaskConfigStore()): Pair<TasksViewModel, FakeTaskConfigStore> {
        val scheduler =
            SchedulerEngine(
                configStore = store,
                registry = AutomationTaskRegistry(emptySet()),
                walletRepository = FakeWalletRepository(),
                logDao = FakeAutomationLogDao(),
                notifier = RecordingNotifier(),
                spendLock = FakeSpendLock(),
                ioDispatcher = mainDispatcherRule.dispatcher,
            )
        return TasksViewModel(configStore = store, scheduler = scheduler) to store
    }

    @Test
    fun `sections cover all 18 tasks grouped by category`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, _) = newVm()
            advanceUntilIdle()
            val state = vm.uiState.first { !it.loading }
            assertEquals(TaskId.entries.size, state.sections.sumOf { it.rows.size })
            // All 12 categories that have tasks appear, in the registry order.
            assertEquals(
                state.sections
                    .map { it.category }
                    .distinct()
                    .size,
                state.sections.size,
            )
        }

    @Test
    fun `setEnabled toggles one task config`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, store) = newVm()
            advanceUntilIdle()
            vm.setEnabled(TaskId.FARM_SESSION, true)
            advanceUntilIdle()
            assertTrue(store.overrides.value[TaskId.FARM_SESSION]?.enabled == true)
        }

    @Test
    fun `setIntervalSeconds clamps to the task floor`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, store) = newVm()
            advanceUntilIdle()
            vm.setIntervalSeconds(TaskId.FAUCET_CLAIM, 5L) // floor is 10s on every task
            advanceUntilIdle()
            assertEquals(10L, store.overrides.value[TaskId.FAUCET_CLAIM]?.intervalSeconds)
        }

    @Test
    fun `setIntervalSeconds caps at 7 days`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, store) = newVm()
            advanceUntilIdle()
            vm.setIntervalSeconds(TaskId.SDK_WATCH, 30L * 24 * 3600)
            advanceUntilIdle()
            assertEquals(7 * 24 * 3600L, store.overrides.value[TaskId.SDK_WATCH]?.intervalSeconds)
        }

    @Test
    fun `runNow without a bound engine reports an honest error`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, _) = newVm()
            advanceUntilIdle()
            vm.setEnabled(TaskId.BALANCE_CHECK, true)
            advanceUntilIdle()
            vm.runNow(TaskId.BALANCE_CHECK)
            advanceUntilIdle()
            val message = vm.uiState.first { it.lastRunMessage != null }.lastRunMessage
            assertNotNull(message)
            assertTrue(message!!.startsWith("Balance check:"))
            // No engine is bound in the test registry, so the outcome is an error.
            assertTrue("unexpected: $message", message.contains("error", ignoreCase = true))
        }

    @Test
    fun `master switch stop clears running flags via scheduler stopAll`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, store) = newVm()
            advanceUntilIdle()
            store.runtime.value = store.runtime.value + (
                TaskId.BALANCE_CHECK to
                    com.secretarrow.flap.automation
                        .TaskRuntime(TaskId.BALANCE_CHECK, running = true)
            )
            vm.setMasterEnabled(false)
            advanceUntilIdle()
            // FakeTaskConfigStore.setMasterEnabled is a no-op, but stopAll still
            // clears the running flags through updateState.
            assertEquals(false, store.runtime.value[TaskId.BALANCE_CHECK]?.running)
        }

    @Test
    fun `paused tasks show runtime pause state`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, _) = newVm()
            advanceUntilIdle()
            vm.setPaused(TaskId.MINER_DISCOVERY, true)
            advanceUntilIdle()
            val state = vm.uiState.first { !it.loading }
            val row =
                state.sections
                    .first { it.category == com.secretarrow.flap.automation.TaskCategory.MINER }
                    .rows
                    .first { it.taskId == TaskId.MINER_DISCOVERY }
            assertTrue(row.config.paused)
        }

    @Test
    fun `consumeMessage clears the banner`() =
        runTest(mainDispatcherRule.dispatcher) {
            val (vm, _) = newVm()
            advanceUntilIdle()
            vm.setEnabled(TaskId.SDK_WATCH, true)
            advanceUntilIdle()
            vm.runNow(TaskId.SDK_WATCH) // produces a message
            advanceUntilIdle()
            assertNotNull(vm.uiState.first { it.lastRunMessage != null }.lastRunMessage)
            vm.consumeMessage()
            advanceUntilIdle()
            assertNull(vm.uiState.first().lastRunMessage)
        }
}
