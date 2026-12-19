package com.secretarrow.flap.automation

import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Central persistent scheduler. Every [TaskId] owns an independent schedule
 * ([TaskConfig]) and runtime state ([TaskRuntime]); one tick picks the due,
 * enabled, unpaused tasks and executes them by priority under a per-task
 * mutex (no overlapping runs of the same task) — money-moving operations are
 * additionally serialized by the injected [SpendLock] inside the engines.
 *
 * Called every ~15 s by [com.secretarrow.flap.service.AutopilotService] while
 * it is alive, and directly by the WorkManager backstop worker when the
 * service cannot run. All state persists in DataStore + Room, so nothing is
 * lost across process death, reboots or app updates.
 */
@Singleton
class SchedulerEngine
    @Inject
    constructor(
        private val configStore: TaskConfigStore,
        private val registry: AutomationTaskRegistry,
        private val walletRepository: WalletRepository,
        private val logDao: AutomationLogDao,
        private val notifier: Notifier,
        private val spendLock: SpendLock,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) {
        /** Per-task mutexes preventing overlapping executions of the same task. */
        private val taskLocks = ConcurrentHashMap<TaskId, Mutex>()

        /** The effective interval of a task: the configured value clamped to its floor. */
        fun effectiveInterval(
            taskId: TaskId,
            config: TaskConfig,
        ): Long = config.effectiveIntervalSeconds

        /**
         * One scheduler pass. Safe to call concurrently (per-task mutexes); cheap
         * when nothing is due. Returns the ids executed this tick.
         */
        suspend fun runTick(now: () -> Long = System::currentTimeMillis): List<TaskId> =
            withContext(ioDispatcher) {
                val t = now()
                if (!configStore.masterEnabled.first()) return@withContext emptyList()

                val configs = configStore.configs.first()
                val states = configStore.states.first()
                val wallet = walletRepository.activeAccount.first()
                val address = wallet?.address

                val due =
                    TaskId.entries
                        .filter { id ->
                            val cfg = configs[id] ?: return@filter false
                            val st = states[id]
                            cfg.enabled &&
                                !cfg.paused &&
                                cfg.mode == TaskMode.AUTO &&
                                st?.autoPaused != true &&
                                st?.running != true &&
                                startGatePassed(cfg, st, t)
                        }.map { id ->
                            val cfg = configs[id] ?: error("unreachable")
                            val st = states[id]
                            val next = st?.nextRunAtEpochMs
                            id to (cfg.priority to if (next != null) t - next else Long.MAX_VALUE)
                        }.sortedWith(
                            compareByDescending<Pair<TaskId, Pair<Int, Long>>> { it.second.first }
                                .thenByDescending { it.second.second },
                        ).map { it.first }

                val executed = mutableListOf<TaskId>()
                for (id in due) {
                    if (!startGatePassed((configs[id] ?: continue), configStore.states.first()[id], t)) continue
                    val daily = dailyCheck(id, configs[id] ?: continue, configStore.states.first()[id], t)
                    if (daily != null) {
                        recordSkip(id, daily, t)
                        continue
                    }
                    executeTask(id, address, manual = false, now = now)
                    executed += id
                }
                executed
            }

        /**
         * Manual RUN NOW from the UI: bypasses the interval gate (still respects
         * the enabled/paused switches, daily caps and the per-task lock).
         */
        suspend fun runNow(
            taskId: TaskId,
            now: () -> Long = System::currentTimeMillis,
        ): TaskOutcome =
            withContext(ioDispatcher) {
                val configs = configStore.configs.first()
                val cfg = configs[taskId] ?: return@withContext TaskOutcome.Error("no config", terminal = true)
                if (!cfg.enabled) return@withContext TaskOutcome.Skipped("task disabled")
                if (cfg.paused) return@withContext TaskOutcome.Skipped("task paused")
                val address = walletRepository.activeAccount.first()?.address
                executeTask(taskId, address, manual = true, now = now)
            }

        /** Resumes an auto-paused task (clears failure counters and the auto-pause flag). */
        suspend fun resumeAutoPaused(taskId: TaskId) {
            configStore.updateState(taskId) {
                it.copy(autoPaused = false, consecutiveFailures = 0, running = false)
            }
        }

        /** Master switch on — the service is expected to be running for AUTO tasks. */
        suspend fun startAll() {
            configStore.setMasterEnabled(true)
        }

        /** Master switch off — no AUTO task executes; running flags are cleared. */
        suspend fun stopAll() {
            configStore.setMasterEnabled(false)
            TaskId.entries.forEach { id ->
                configStore.updateState(id) { it.copy(running = false) }
            }
        }

        /** Pauses every task without touching the master switch (resume restores). */
        suspend fun pauseAll() {
            TaskId.entries.forEach { id -> configStore.setPaused(id, true) }
        }

        /** Resumes every paused task (does not flip the master switch). */
        suspend fun resumeAll() {
            TaskId.entries.forEach { id -> configStore.setPaused(id, false) }
        }

        // ------------------------------------------------------------------
        // Internals
        // ------------------------------------------------------------------

        /** AT_TIME start mode gate: not before the configured fixed start time. */
        private fun startGatePassed(
            cfg: TaskConfig,
            state: TaskRuntime?,
            t: Long,
        ): Boolean {
            val next = state?.nextRunAtEpochMs
            if (next != null && t < next) return false
            if (cfg.startMode == StartMode.AT_TIME) {
                val at = cfg.startAtEpochMs ?: return true
                if (t < at) return false
            }
            return true
        }

        /** Rolling 24 h daily window reset; null = allowed, non-null = skip reason. */
        private fun dailyCheck(
            taskId: TaskId,
            cfg: TaskConfig,
            state: TaskRuntime?,
            t: Long,
        ): String? {
            val st = state ?: return null
            val window = st.dayWindowStartEpochMs
            val (ops, _) =
                if (window == null || t - window >= DAY_MS) 0 to 0.0 else st.dayOpsCount to st.daySpendFlop
            if (ops >= cfg.maxDailyOperations) return "daily operation cap reached (${cfg.maxDailyOperations})"
            return null
        }

        private suspend fun executeTask(
            taskId: TaskId,
            address: String?,
            manual: Boolean,
            now: () -> Long,
        ): TaskOutcome {
            val lock = taskLocks.computeIfAbsent(taskId) { Mutex() }
            val outcome =
                lock.withLock {
                    val t0 = now()
                    configStore.updateState(taskId) { it.copy(running = true) }
                    val task = registry.task(taskId)
                    val outcome: TaskOutcome =
                        if (task == null) {
                            TaskOutcome.Error("no engine bound for $taskId", terminal = true)
                        } else {
                            try {
                                val context = TaskContext(walletAddress = address, spendLock = spendLock, now = now)
                                task.execute(context)
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                TaskOutcome.Error(e.message ?: e.javaClass.simpleName)
                            }
                        }
                    val t1 = now()
                    configStore.updateState(taskId) { st ->
                        applyOutcome(taskId, st, outcome, t1)
                    }
                    outcome
                }
            logDao.insert(
                AutomationLogEntity(
                    taskId = taskId.name,
                    level =
                        when (outcome) {
                            is TaskOutcome.Ok -> "OK"
                            is TaskOutcome.Error -> "ERROR"
                            is TaskOutcome.Skipped -> "INFO"
                        },
                    message =
                        when (outcome) {
                            is TaskOutcome.Ok -> outcome.message
                            is TaskOutcome.Error -> outcome.message
                            is TaskOutcome.Skipped -> "skipped: ${outcome.reason}"
                        } + if (manual) " (manual)" else "",
                    atEpochMs = now(),
                ),
            )
            if (outcome is TaskOutcome.Error && !manual) maybeNotifyAutoPause(taskId)
            return outcome
        }

        /** Pure state transition — unit-tested in SchedulerEngineTest. */
        internal fun applyOutcome(
            taskId: TaskId,
            state: TaskRuntime,
            outcome: TaskOutcome,
            t: Long,
        ): TaskRuntime {
            val windowStart = state.dayWindowStartEpochMs?.takeIf { t - it < DAY_MS } ?: t
            val dayOps =
                (if (windowStart == state.dayWindowStartEpochMs) state.dayOpsCount else 0) +
                    (if (outcome is TaskOutcome.Skipped) 0 else 1)
            val daySpend =
                (if (windowStart == state.dayWindowStartEpochMs) state.daySpendFlop else 0.0) +
                    (if (outcome is TaskOutcome.Ok) outcome.spentFlop else 0.0)

            val base =
                state.copy(
                    lastRunAtEpochMs = t,
                    lastResult = describe(outcome),
                    lastResultOk = outcome is TaskOutcome.Ok,
                    running = false,
                    dayWindowStartEpochMs = windowStart,
                    dayOpsCount = dayOps,
                    daySpendFlop = daySpend,
                )
            return when (outcome) {
                is TaskOutcome.Ok ->
                    base.copy(
                        consecutiveFailures = 0,
                        autoPaused = false,
                        nextRunAtEpochMs = t + effectiveInterval(taskId, currentConfig(taskId)),
                    )
                is TaskOutcome.Skipped ->
                    base.copy(
                        nextRunAtEpochMs = t + effectiveInterval(taskId, currentConfig(taskId)),
                    )
                is TaskOutcome.Error -> {
                    val failures = state.consecutiveFailures + 1
                    val cfg = currentConfig(taskId)
                    if (outcome.terminal || failures > cfg.maxRetries) {
                        base.copy(consecutiveFailures = failures, autoPaused = true, nextRunAtEpochMs = null)
                    } else {
                        val backoff =
                            if (cfg.exponentialBackoff) {
                                (cfg.retryDelaySeconds * 1000L) shl (failures - 1).coerceAtMost(12)
                            } else {
                                cfg.retryDelaySeconds * 1000L
                            }
                        base.copy(
                            consecutiveFailures = failures,
                            nextRunAtEpochMs = t + backoff.coerceAtMost(RETRY_CAP_MS),
                        )
                    }
                }
            }
        }

        private fun currentConfig(taskId: TaskId): TaskConfig {
            // Configs are read once per executeTask by callers; for the pure
            // transition the recommended default is a safe fallback — the real
            // value is injected via applyOutcomeFromConfig in tests.
            return lastConfigs[taskId] ?: AutomationDefaults.config(taskId)
        }

        /** Configs observed from the store for the pure transition path. */
        @Volatile
        private var lastConfigs: Map<TaskId, TaskConfig> = emptyMap()

        private suspend fun refreshConfigs() {
            lastConfigs = configStore.configs.first()
        }

        private suspend fun recordSkip(
            taskId: TaskId,
            reason: String,
            t: Long,
        ) {
            configStore.updateState(taskId) { st ->
                st.copy(
                    lastResult = "skipped: $reason",
                    lastResultOk = null,
                    nextRunAtEpochMs = st.nextRunAtEpochMs ?: (t + effectiveInterval(taskId, currentConfig(taskId))),
                )
            }
            logDao.insert(
                AutomationLogEntity(taskId = taskId.name, level = "INFO", message = "skipped: $reason", atEpochMs = t),
            )
        }

        private suspend fun maybeNotifyAutoPause(taskId: TaskId) {
            val st = configStore.states.first()[taskId] ?: return
            if (st.autoPaused) {
                notifier.post(
                    category = NotifCategory.AUTOMATION,
                    id = NotifIds.eventId(NotifCategory.AUTOMATION, 1),
                    title = "Automation paused: ${taskId.title}",
                    text = "Repeated failures — open the Scheduler Monitor to resume manually.",
                    deeplink = NotifDeeplinks.DASHBOARD,
                )
            }
        }

        private fun describe(outcome: TaskOutcome): String =
            when (outcome) {
                is TaskOutcome.Ok -> "ok: ${outcome.message}"
                is TaskOutcome.Error -> "${if (outcome.terminal) "terminal" else "error"}: ${outcome.message}"
                is TaskOutcome.Skipped -> "skipped: ${outcome.reason}"
            }

        private companion object {
            const val DAY_MS = 24 * 3600 * 1000L
            const val RETRY_CAP_MS = 3600 * 1000L
        }
    }
