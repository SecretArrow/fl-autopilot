package com.secretarrow.flap.automation

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * Live runtime state of one task, persisted in Room (`automation_state`
 * table) so the scheduler resumes exactly where it left off after process
 * death, reboot or app update. Written only by the scheduler engine.
 */
@Serializable
data class TaskRuntime(
    val taskId: TaskId,
    val lastRunAtEpochMs: Long? = null,
    /** Ok / Error(message) / Skipped(reason) of the last execution. */
    val lastResult: String? = null,
    val lastResultOk: Boolean? = null,
    /** Scheduled next run (epoch ms) — recomputed after every execution. */
    val nextRunAtEpochMs: Long? = null,
    val running: Boolean = false,
    val consecutiveFailures: Int = 0,
    /** Receipts/nonces of in-flight operations awaiting reconciliation. */
    val pendingOpId: String? = null,
    /** Daily counters (rolling window start). */
    val dayWindowStartEpochMs: Long? = null,
    val dayOpsCount: Int = 0,
    val daySpendFlop: Double = 0.0,
    /** True when the task auto-paused after exceeding [TaskConfig.maxRetries]. */
    val autoPaused: Boolean = false,
)

/** Outcome of one task execution, recorded into [TaskRuntime]. */
sealed interface TaskOutcome {
    data class Ok(
        val message: String,
        /** FLOP spent by this execution (SpendingGuard-approved only). */
        val spentFlop: Double = 0.0,
        /** On-chain data changed (balance/nonce/vouchers) and was persisted. */
        val mutated: Boolean = false,
    ) : TaskOutcome

    data class Error(
        val message: String,
        /** True when retrying immediately cannot help (config problem). */
        val terminal: Boolean = false,
    ) : TaskOutcome

    data class Skipped(
        val reason: String,
    ) : TaskOutcome
}

/**
 * One automatable operation. Implementations live in `engine/` and are
 * looked up by [TaskId] in [AutomationTaskRegistry]. The scheduler calls
 * [execute] on a worker dispatcher; engines must be idempotent and never
 * throw (map failures to [TaskOutcome.Error]).
 */
interface AutomationTask {
    val taskId: TaskId

    /**
     * Executes one pass. [context] carries the wallet, DAOs, clients and
     * settings the engine may use — engines never do their own DI lookup.
     */
    suspend fun execute(context: TaskContext): TaskOutcome
}

/**
 * Shared execution context handed to every [AutomationTask]. Constructed
 * per run by the scheduler (cheap — just references).
 */
class TaskContext(
    val walletAddress: String?,
    val spendLock: SpendLock,
    val now: () -> Long = System::currentTimeMillis,
)

/** Serialization helpers for config/state storage (DataStore JSON values). */
object AutomationJson {
    val json =
        kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
}

/**
 * Persisted task configs and runtime states, plus derived flows the UI
 * observes. Implementation: `automation/TaskConfigStore.kt` (DataStore) and
 * Room `automation_state` via [AutomationStateDao].
 */
interface TaskConfigStore {
    /** Current config of every task (defaults filled in for missing entries). */
    val configs: Flow<Map<TaskId, TaskConfig>>

    /** Live runtime states (Room) of every task. */
    val states: Flow<Map<TaskId, TaskRuntime>>

    suspend fun updateConfig(
        taskId: TaskId,
        transform: (TaskConfig) -> TaskConfig,
    )

    suspend fun setEnabled(
        taskId: TaskId,
        enabled: Boolean,
    )

    suspend fun setPaused(
        taskId: TaskId,
        paused: Boolean,
    )

    suspend fun updateState(
        taskId: TaskId,
        transform: (TaskRuntime) -> TaskRuntime,
    )

    /** Replaces every config with the recommended defaults. */
    suspend fun resetToRecommended()

    /** Master automation switch (Global section). */
    val masterEnabled: Flow<Boolean>

    suspend fun setMasterEnabled(enabled: Boolean)

    /** Exports all configs as a shareable JSON string. */
    suspend fun exportConfigJson(): String

    /** Replaces all configs from an export (validate + defaults for unknown). */
    suspend fun importConfigJson(raw: String): Result<Int>
}

/**
 * Global serialization of money-moving operations. A session purchase and a
 * faucet claim must never run concurrently — a shared mutex keyed on the
 * wallet. Recovery resubmission MUST acquire this lock and reconcile network
 * state first, making duplicate payments impossible.
 */
interface SpendLock {
    suspend fun <T> withLock(operation: suspend () -> T): T
}
