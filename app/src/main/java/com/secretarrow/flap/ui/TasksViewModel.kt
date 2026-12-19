package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.automation.TaskCategory
import com.secretarrow.flap.automation.TaskConfig
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.TaskRuntime
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One task row in the Automation Settings Center list. */
data class TaskRow(
    val taskId: TaskId,
    val config: TaskConfig,
    val runtime: TaskRuntime?,
)

/** Grouped sections shown by the Tasks screen. */
data class TaskSection(
    val category: TaskCategory,
    val title: String,
    val rows: List<TaskRow>,
)

/** Tasks screen state. */
data class TasksUiState(
    val loading: Boolean = true,
    val masterEnabled: Boolean = true,
    val sections: List<TaskSection> = emptyList(),
    /** Honest outcome message of the last manual "Run now". */
    val lastRunMessage: String? = null,
    val runningTaskId: TaskId? = null,
)

/**
 * Automation Settings Center ViewModel: master switch, per-task enable/pause,
 * interval editing with floor clamping and manual Run Now.
 */
@HiltViewModel
class TasksViewModel
    @Inject
    constructor(
        private val configStore: TaskConfigStore,
        private val scheduler: SchedulerEngine,
    ) : ViewModel() {
        private val lastRunMessage = MutableStateFlow<String?>(null)
        private val runningTaskId = MutableStateFlow<TaskId?>(null)

        val uiState: StateFlow<TasksUiState> =
            combine(
                configStore.configs,
                configStore.states,
                configStore.masterEnabled,
                combine(lastRunMessage, runningTaskId) { msg, running -> msg to running },
            ) { configs, states, master, transient ->
                val (message, running) = transient
                val rows =
                    TaskId.entries.map { id ->
                        TaskRow(taskId = id, config = configs[id] ?: defaultConfig(id), runtime = states[id])
                    }
                TasksUiState(
                    loading = false,
                    masterEnabled = master,
                    sections = groupByCategory(rows),
                    lastRunMessage = message,
                    runningTaskId = running,
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TasksUiState())

        /** Master switch: ON -> startAll, OFF -> stopAll (both scheduler-level). */
        fun setMasterEnabled(enabled: Boolean) {
            viewModelScope.launch {
                runCatching {
                    if (enabled) scheduler.startAll() else scheduler.stopAll()
                }
            }
        }

        /** Per-task enable toggle. */
        fun setEnabled(
            taskId: TaskId,
            enabled: Boolean,
        ) {
            viewModelScope.launch { runCatching { configStore.setEnabled(taskId, enabled) } }
        }

        /** User pause/resume of one task (does not clear the config). */
        fun setPaused(
            taskId: TaskId,
            paused: Boolean,
        ) {
            viewModelScope.launch { runCatching { configStore.setPaused(taskId, paused) } }
        }

        /**
         * Sets a new interval in seconds, clamped to the task floor and the
         * 7-day ceiling. Returns nothing; the configs flow re-emits.
         */
        fun setIntervalSeconds(
            taskId: TaskId,
            seconds: Long,
        ) {
            val clamped = seconds.coerceIn(taskId.floorSeconds, MAX_INTERVAL_SECONDS)
            viewModelScope.launch {
                runCatching { configStore.updateConfig(taskId) { it.copy(intervalSeconds = clamped) } }
            }
        }

        /** Restores the recommended defaults for one task. */
        fun resetTask(taskId: TaskId) {
            viewModelScope.launch {
                runCatching {
                    configStore.updateConfig(taskId) {
                        com.secretarrow.flap.automation.AutomationDefaults
                            .config(taskId)
                    }
                }
            }
        }

        /** Clears an auto-pause after repeated failures (resumes scheduling). */
        fun resumeAutoPaused(taskId: TaskId) {
            viewModelScope.launch {
                runCatching { scheduler.resumeAutoPaused(taskId) }
            }
        }

        /** Manual RUN NOW: shows the honest outcome (Ok/Skipped/Error). */
        fun runNow(taskId: TaskId) {
            if (runningTaskId.value != null) return
            runningTaskId.value = taskId
            viewModelScope.launch {
                try {
                    val outcome = scheduler.runNow(taskId)
                    lastRunMessage.value = describe(taskId, outcome)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastRunMessage.value = "${taskId.title}: run failed — ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    runningTaskId.value = null
                }
            }
        }

        /** Dismisses the last-run banner. */
        fun consumeMessage() {
            lastRunMessage.value = null
        }

        private fun describe(
            taskId: TaskId,
            outcome: TaskOutcome,
        ): String =
            when (outcome) {
                is TaskOutcome.Ok ->
                    "${taskId.title}: ok — ${outcome.message}" +
                        (if (outcome.spentFlop > 0.0) " (spent ${UiFormatting.formatFlop(outcome.spentFlop)})" else "")
                is TaskOutcome.Error ->
                    "${taskId.title}: error — ${outcome.message}" + (if (outcome.terminal) " (terminal)" else "")
                is TaskOutcome.Skipped -> "${taskId.title}: skipped — ${outcome.reason}"
            }

        private fun groupByCategory(rows: List<TaskRow>): List<TaskSection> =
            TaskCategory.entries
                .mapNotNull { category ->
                    val sectionRows = rows.filter { it.taskId.category == category }
                    if (sectionRows.isEmpty()) return@mapNotNull null
                    TaskSection(category = category, title = categoryTitle(category), rows = sectionRows)
                }

        private fun defaultConfig(taskId: TaskId): TaskConfig =
            com.secretarrow.flap.automation.AutomationDefaults
                .config(taskId)

        private companion object {
            const val MAX_INTERVAL_SECONDS = 7 * 24 * 3_600L

            fun categoryTitle(category: TaskCategory): String =
                when (category) {
                    TaskCategory.GLOBAL -> "Global"
                    TaskCategory.FAUCET -> "Faucet"
                    TaskCategory.BALANCE -> "Balance"
                    TaskCategory.REFILL -> "Refill"
                    TaskCategory.COMPUTE -> "Compute"
                    TaskCategory.MINER -> "Miners"
                    TaskCategory.PAYMENT -> "Payments"
                    TaskCategory.RECOVERY -> "Recovery"
                    TaskCategory.VOUCHER -> "Vouchers"
                    TaskCategory.NETWORK -> "Network"
                    TaskCategory.BACKUP -> "Backup"
                    TaskCategory.SDK_WATCH -> "SDK watch"
                }
        }
    }
