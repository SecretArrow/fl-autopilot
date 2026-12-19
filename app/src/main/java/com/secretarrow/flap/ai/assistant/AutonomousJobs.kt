package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.core.data.repo.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Autonomous jobs over the SAME [ToolExecutor] set and the SAME confirmation
 * rules as the chat engine: read-only tools run directly; anything mutating
 * is only ever PROPOSED as an [AssistantEngine.PendingToolCall] — the user
 * confirms in the UI before anything changes.
 *
 * MULTI-TASKING: every job fans its read-only tools out CONCURRENTLY
 * (coroutineScope + async), and [runAll] executes the three jobs
 * themselves in parallel — the whole autonomous pass finishes in the time
 * of its slowest tool, not the sum of all of them.
 *
 * Every report is assembled from real tool results; when a read fails the
 * report says so instead of inventing data.
 */
@Singleton
class AutonomousJobs
    @Inject
    constructor(
        private val tools: Set<@JvmSuppressWildcards ToolExecutor>,
        private val configStore: TaskConfigStore,
        private val settingsRepository: SettingsRepository,
    ) {
        /** Result of one job: human-readable text + proposed pendings. */
        data class JobReport(
            val text: String,
            val pendings: List<AssistantEngine.PendingToolCall>,
        )

        private fun tool(name: String): ToolExecutor? = tools.firstOrNull { it.spec.name == name }

        private suspend fun runReadOnly(
            name: String,
            context: AssistantSessionContext,
        ): ToolResult {
            val executor = tool(name) ?: return ToolResult.Failure("tool '$name' not bound")
            if (!executor.spec.readOnly) return ToolResult.Failure("tool '$name' is not read-only; refusing to auto-run")
            return runCatching { executor.execute(emptyMap(), context) }
                .getOrElse { e -> ToolResult.Failure("'$name' crashed: ${e.message ?: e.javaClass.simpleName}") }
        }

        private fun summaryOf(result: ToolResult): String =
            when (result) {
                is ToolResult.Success -> result.summary
                is ToolResult.Failure -> "FAILED: ${result.reason}"
            }

        /**
         * MULTI-TASKING entry point: runs the health sweep, the settings
         * review and the error-recovery pass CONCURRENTLY and merges their
         * reports + pendings into one combined result.
         */
        suspend fun runAll(context: AssistantSessionContext): JobReport =
            kotlinx.coroutines.coroutineScope {
                val health = kotlinx.coroutines.async { checkEverything(context) }
                val settings = kotlinx.coroutines.async { optimizeSettings(context) }
                val fixes = kotlinx.coroutines.async { fixErrors(context) }
                val reports = listOf(health.await(), settings.await(), fixes.await())
                JobReport(
                    text = reports.joinToString("\n\n") { it.text },
                    pendings = reports.flatMap { it.pendings },
                )
            }

        /**
         * Full health sweep: diagnosis + network + wallet + task list,
         * aggregated into one structured report — all four reads dispatched
         * CONCURRENTLY. Read-only, always safe.
         */
        suspend fun checkEverything(context: AssistantSessionContext): JobReport =
            kotlinx.coroutines.coroutineScope {
                val diagnosis = kotlinx.coroutines.async { runReadOnly("diagnosis", context) }
                val network = kotlinx.coroutines.async { runReadOnly("network_health", context) }
                val wallet = kotlinx.coroutines.async { runReadOnly("wallet_status", context) }
                val tasks = kotlinx.coroutines.async { runReadOnly("task_list", context) }
                val text =
                    buildString {
                        appendLine("AUTONOMOUS CHECK — ${context.atEpochMs}")
                        appendLine("Diagnosis: ${summaryOf(diagnosis.await())}")
                        appendLine("Network: ${summaryOf(network.await())}")
                        appendLine("Wallet: ${summaryOf(wallet.await())}")
                        appendLine("Tasks: ${summaryOf(tasks.await())}")
                        append("Limits: this job is read-only; any fix needs your confirmation.")
                    }
                JobReport(text = text, pendings = emptyList())
            }

        /**
         * Settings review: reads the current task configs and app settings and
         * proposes CONCRETE diffs as pendings. Nothing is applied here — every
         * change requires an explicit user Confirm in the UI.
         *
         * Only conservative, unambiguous misconfigurations are proposed
         * (e.g. a per-session escrow cap ABOVE the daily spend budget).
         * Spending tasks that are OFF stay OFF: that is the deliberate
         * opt-in default, not a problem to fix.
         */
        suspend fun optimizeSettings(context: AssistantSessionContext): JobReport {
            val configs = configStore.configs.first()
            val settings = settingsRepository.settings.first()
            val pendings = mutableListOf<AssistantEngine.PendingToolCall>()

            if (settings.maxSessionEscrowFlop > settings.dailySpendBudgetFlop) {
                pendings +=
                    pending(
                        id = "opt-escrow-${settings.maxSessionEscrowFlop}",
                        name = "app_settings_write",
                        argsJson = """{"field":"maxSessionEscrowFlop","value":"${settings.dailySpendBudgetFlop}"}""",
                        preview = "cap per-session escrow at ${settings.dailySpendBudgetFlop} FLOP (daily budget)",
                    )
            }

            val text =
                buildString {
                    appendLine("SETTINGS REVIEW — ${context.atEpochMs}")
                    appendLine(
                        "Current: budget ${settings.dailySpendBudgetFlop} FLOP/day, low-balance threshold " +
                            "${settings.lowBalanceThresholdFlop} FLOP, escrow cap ${settings.maxSessionEscrowFlop} FLOP, " +
                            "${settings.maxDailyRefills} refills/day; " +
                            "${configs.count { it.value.enabled }} of ${configs.size} tasks enabled.",
                    )
                    if (pendings.isEmpty()) {
                        append("No obvious misconfigurations found; nothing proposed.")
                    } else {
                        appendLine("Proposed changes (NOT applied — confirm to execute):")
                        pendings.forEach { appendLine("- ${it.preview}") }
                        append("These are suggestions from the current configuration only; review each before confirming.")
                    }
                }
            return JobReport(text = text, pendings = pendings)
        }

        /**
         * Error recovery pass: finds auto-paused tasks and proposes resuming
         * them. Resume itself is a state mutation, so every proposal is a
         * pending confirmation — the job never resumes anything on its own.
         */
        suspend fun fixErrors(context: AssistantSessionContext): JobReport {
            val diagnosis = runReadOnly("diagnosis", context)
            val states = configStore.states.first()
            val autoPaused = states.filterValues { it.autoPaused }.keys.sortedBy { it.name }
            val pendings =
                autoPaused.map { id ->
                    pending(
                        id = "fix-resume-$id",
                        name = "task_run_now",
                        argsJson = """{"taskId":"$id"}""",
                        preview = "resume + re-run auto-paused task $id",
                    )
                }
            val text =
                buildString {
                    appendLine("ERROR RECOVERY PASS — ${context.atEpochMs}")
                    appendLine("Diagnosis: ${summaryOf(diagnosis)}")
                    if (autoPaused.isEmpty()) {
                        append("No auto-paused tasks; nothing to fix.")
                    } else {
                        appendLine("Auto-paused tasks: ${autoPaused.joinToString(", ")}.")
                        appendLine("Proposed (NOT applied — confirm to execute):")
                        pendings.forEach { appendLine("- ${it.preview}") }
                        append("A resume clears the failure counters; if the root cause persists the task will auto-pause again.")
                    }
                }
            return JobReport(text = text, pendings = pendings)
        }

        private fun pending(
            id: String,
            name: String,
            argsJson: String,
            preview: String,
        ) = AssistantEngine.PendingToolCall(id = id, name = name, argsJson = argsJson, preview = preview)
    }
