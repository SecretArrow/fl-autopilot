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

        /**
         * Last log-row message per task — CONSECUTIVE-REPEAT SUPPRESSION. With
         * every task at the 10 s floor, steady-state rows ("skipped: balance
         * above threshold", "ok: reward rules unchanged", …) would flood the
         * activity feed with ~5 400 identical rows per hour and bury the events
         * that matter. An identical consecutive row carries no new information,
         * so it is dropped; the task card still shows the live skip state via
         * its "Last result" line. Manual runs always log (the user asked for
         * them) and any CHANGED outcome re-arms logging for that task.
         */
        private val lastLoggedRow = ConcurrentHashMap<TaskId, String>()

        /** True when this outcome's row should reach the activity feed. */
        internal fun logRowChanged(
            taskId: TaskId,
            message: String,
            manual: Boolean = false,
        ): Boolean {
            if (manual) {
                lastLoggedRow[taskId] = message
                return true
            }
            if (lastLoggedRow[taskId] == message) return false
            lastLoggedRow[taskId] = message
            return true
        }

        /** The effective interval of a task: the configured value clamped to its floor. */
        fun effectiveInterval(config: TaskConfig): Long = config.effectiveIntervalSeconds

        /** The effective interval in MILLISECONDS (epoch-ms arithmetic everywhere below). */
        private fun intervalMs(config: TaskConfig): Long = effectiveInterval(config) * 1000L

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
                    // Only INSTALLED engines run: a TaskId with no bound
                    // implementation is a build configuration gap, not a user
                    // task — executing it would emit a terminal "no engine
                    // bound" error (and a spurious auto-pause notification)
                    // for every missing binding on every tick.
                    registry.all
                        .map { it.taskId }
                        .filter { id ->
                            val cfg = configs[id] ?: return@filter false
                            val st = states[id]
                            // An AUTO-PAUSED task is not dead: it keeps a
                            // scheduled SELF-RETRY PROBE (applyOutcome sets
                            // nextRun when pausing), so a task that failed
                            // repeatedly resumes itself on the next success
                            // instead of waiting for a manual Resume forever.
                            cfg.enabled &&
                                !cfg.paused &&
                                cfg.mode == TaskMode.AUTO &&
                                st?.running != true &&
                                (st?.autoPaused != true || st.nextRunAtEpochMs?.let { t >= it } == true) &&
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
                    val daily = dailyCheck(configs[id] ?: continue, configStore.states.first()[id], t)
                    if (daily != null) {
                        recordSkip(id, daily, t)
                        continue
                    }
                    executeTask(id, configs.getValue(id), address, manual = false, now = now)
                    executed += id
                }
                pruneLogsIfDue(t)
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
                val cfg =
                    configStore.configs.first()[taskId]
                        ?: return@withContext TaskOutcome.Error("no config", terminal = true)
                if (!cfg.enabled) return@withContext TaskOutcome.Skipped("task disabled")
                if (cfg.paused) return@withContext TaskOutcome.Skipped("task paused")
                val address = walletRepository.activeAccount.first()?.address
                executeTask(taskId, cfg, address, manual = true, now = now)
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

        /**
         * A daily-cap refusal: why the run was refused and when the daily
         * window rolls over (ops reset to 0) so the task becomes due again.
         */
        internal data class DailyCapSkip(
            val reason: String,
            val retryAtEpochMs: Long,
        )

        /**
         * Rolling 24 h daily window reset; null = allowed, non-null = the
         * cap-skip decision (reason + when to re-check). The retry lands on
         * the window's roll-over moment — computed from the SAME window
         * logic [applyOutcome] uses, so the task wakes exactly when the
         * counter resets instead of being re-refused.
         */
        private fun dailyCheck(
            cfg: TaskConfig,
            state: TaskRuntime?,
            t: Long,
        ): DailyCapSkip? {
            val st = state ?: return null
            val window = st.dayWindowStartEpochMs
            val (ops, _) =
                if (window == null || t - window >= DAY_MS) 0 to 0.0 else st.dayOpsCount to st.daySpendFlop
            if (ops < cfg.maxDailyOperations) return null
            // A window is always recorded once ops exist (applyOutcome writes
            // both together); the fixed fallback only covers defensively
            // weird states so a skip can never leave nextRun in the past.
            val retryAt = window?.plus(DAY_MS)?.takeIf { it > t } ?: (t + DAILY_CAP_RETRY_MS)
            return DailyCapSkip(
                reason = "daily operation cap reached (${cfg.maxDailyOperations})",
                retryAtEpochMs = retryAt,
            )
        }

        private suspend fun executeTask(
            taskId: TaskId,
            cfg: TaskConfig,
            address: String?,
            manual: Boolean,
            now: () -> Long,
        ): TaskOutcome {
            val lock = taskLocks.computeIfAbsent(taskId) { Mutex() }
            val outcome =
                lock.withLock {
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
                        applyOutcome(taskId, st, outcome, t1, cfg)
                    }
                    outcome
                }
            val messageText =
                when (outcome) {
                    is TaskOutcome.Ok -> outcome.message
                    is TaskOutcome.Error -> outcome.message
                    is TaskOutcome.Skipped -> "skipped: ${outcome.reason}"
                } + if (manual) " (manual)" else ""
            if (logRowChanged(taskId, messageText, manual)) {
                logDao.insert(
                    AutomationLogEntity(
                        taskId = taskId.name,
                        level =
                            when (outcome) {
                                is TaskOutcome.Ok -> "OK"
                                is TaskOutcome.Error -> "ERROR"
                                is TaskOutcome.Skipped -> "INFO"
                            },
                        message = messageText,
                        atEpochMs = now(),
                    ),
                )
            }
            if (outcome is TaskOutcome.Error && !manual) maybeNotifyAutoPause(taskId)
            return outcome
        }

        /** Pure state transition — unit-tested in SchedulerEngineTest. */
        internal fun applyOutcome(
            taskId: TaskId,
            state: TaskRuntime,
            outcome: TaskOutcome,
            t: Long,
            cfg: TaskConfig = AutomationDefaults.config(taskId),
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
                        nextRunAtEpochMs = t + intervalMs(cfg),
                    )
                is TaskOutcome.Skipped ->
                    base.copy(
                        nextRunAtEpochMs = t + intervalMs(cfg),
                    )
                is TaskOutcome.Error -> {
                    val failures = state.consecutiveFailures + 1
                    if (outcome.terminal || failures > cfg.maxRetries) {
                        // AUTO-PAUSE IS SELF-HEALING: the task keeps a
                        // scheduled probe (60 s, doubling, 15 min cap) so it
                        // retries by itself and resumes on the next success —
                        // a flaky night of connectivity can no longer leave
                        // e.g. NETWORK_CHECK paused forever with the RPC dot
                        // stuck red. Terminal errors probe on a slower clock
                        // (they are config bugs that a future build may fix).
                        base.copy(
                            consecutiveFailures = failures,
                            autoPaused = true,
                            nextRunAtEpochMs = t + autoPauseProbeBackoff(failures, cfg.maxRetries),
                        )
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

        /** Probe cadence while auto-paused: 60 s after pausing, doubling per failed probe, 15 min cap. */
        internal fun autoPauseProbeBackoff(
            failures: Int,
            maxRetries: Int,
        ): Long {
            val failedProbes = (failures - maxRetries).coerceAtLeast(1)
            return (AUTO_PAUSE_PROBE_BASE_MS shl (failedProbes - 1).coerceAtMost(8)).coerceAtMost(AUTO_PAUSE_PROBE_CAP_MS)
        }

        private suspend fun recordSkip(
            taskId: TaskId,
            skip: DailyCapSkip,
            t: Long,
        ) {
            configStore.updateState(taskId) { st ->
                st.copy(
                    lastResult = "skipped: ${skip.reason}",
                    lastResultOk = null,
                    // A REAL future retry (the window's roll-over moment)
                    // instead of keeping a stale past nextRun: the task stays
                    // due otherwise and re-fires this skip on EVERY ~5 s
                    // service tick for up to 24 h. A concurrent future nextRun
                    // (manual run finishing) is never pulled earlier.
                    nextRunAtEpochMs = maxOf(skip.retryAtEpochMs, st.nextRunAtEpochMs ?: Long.MIN_VALUE),
                )
            }
            // Same consecutive-repeat suppression as executed outcomes: one
            // row when the cap is hit, not one per tick until the window rolls.
            // (Manual runs never reach this path — they go through executeTask
            // with manual=true, which always logs.)
            val message = "skipped: ${skip.reason}"
            if (logRowChanged(taskId, message)) {
                logDao.insert(
                    AutomationLogEntity(taskId = taskId.name, level = "INFO", message = message, atEpochMs = t),
                )
            }
        }

        /** Last automation-log prune (epoch ms); null until the first tick arms the guard. */
        @Volatile
        private var lastLogPruneAt: Long? = null

        /**
         * PERIODIC LOG PRUNE — [AutomationLogDao.prune] had zero callers, so
         * the automation_log table grew without bound. At most once per hour
         * delete rows older than [LOG_RETENTION_MS]; the first tick only ARMS
         * the guard (a process-restart storm must not turn every first tick
         * into a DELETE), and every other tick costs one long comparison.
         */
        private suspend fun pruneLogsIfDue(t: Long) {
            val last = lastLogPruneAt
            if (last == null) {
                lastLogPruneAt = t
                return
            }
            if (t - last < LOG_PRUNE_INTERVAL_MS) return
            lastLogPruneAt = t
            logDao.prune(cutoff = t - LOG_RETENTION_MS)
        }

        private suspend fun maybeNotifyAutoPause(taskId: TaskId) {
            val st = configStore.states.first()[taskId] ?: return
            if (st.autoPaused) {
                notifier.post(
                    category = NotifCategory.AUTOMATION,
                    id = NotifIds.eventId(NotifCategory.AUTOMATION, 1),
                    title = "Automation paused: ${taskId.title}",
                    text = "Retrying automatically (60 s, then slower). It resumes itself on the next success.",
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

            /** Self-retry probe cadence while auto-paused. */
            const val AUTO_PAUSE_PROBE_BASE_MS = 60_000L
            const val AUTO_PAUSE_PROBE_CAP_MS = 900_000L

            /** Daily-cap skip fallback retry when no window is recorded. */
            const val DAILY_CAP_RETRY_MS = 60_000L

            /** Automation-log retention: prune hourly, drop rows older than 7 days. */
            const val LOG_PRUNE_INTERVAL_MS = 3600 * 1000L
            const val LOG_RETENTION_MS = 7 * DAY_MS
        }
    }
