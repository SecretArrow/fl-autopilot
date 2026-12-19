package com.secretarrow.flap.automation

import kotlinx.serialization.Serializable

/**
 * Every automated operation in FLOP AutoPilot is a first-class task with its
 * own configuration, state and schedule. The registry below is the single
 * source of truth for what can be automated — the Settings Center, the
 * scheduler, the DB and the notification categories are all derived from it.
 *
 * Categories map 1:1 to the Automation Settings Center sections.
 */
enum class TaskCategory {
    GLOBAL,
    FAUCET,
    BALANCE,
    REFILL,
    COMPUTE,
    MINER,
    PAYMENT,
    RECOVERY,
    VOUCHER,
    NETWORK,
    BACKUP,
    SDK_WATCH,
}

/** Interval units a user can configure per task (seconds/minutes/hours/days). */
enum class IntervalUnit {
    SECONDS,
    MINUTES,
    HOURS,
    DAYS,
}

/**
 * The complete registry of automatable tasks. Every entry defines:
 *  - `defaultIntervalSeconds`: the recommended cadence (never hardcoded at
 *    call sites; the user can change every one of them in the Settings Center);
 *  - `floorSeconds`: the minimum effective interval Android/protocol allows
 *    (shown to the user as "effective interval" when their configured value
 *    is lower);
 *  - `spending`: whether the task can move funds (subject to SpendingGuard).
 */
enum class TaskId(
    val category: TaskCategory,
    val defaultIntervalSeconds: Long,
    val floorSeconds: Long,
    val spending: Boolean,
    val title: String,
) {
    /** Refresh the cached /limits snapshot (pools, cooldown, queue). */
    FAUCET_CHECK(TaskCategory.FAUCET, 30 * 60L, 60L, false, "Faucet availability check"),

    /** Submit one signed agent claim (only when locally eligible). */
    FAUCET_CLAIM(TaskCategory.FAUCET, 24 * 3600L, 3600L, false, "Faucet claim attempt"),

    /** Follow a pending async claim receipt on the status lane. */
    FAUCET_STATUS_VERIFY(TaskCategory.FAUCET, 15 * 60L, 60L, false, "Claim status verification"),

    /** Poll the wallet balance on-chain (free/reserved/nonce). */
    BALANCE_CHECK(TaskCategory.BALANCE, 15 * 60L, 60L, false, "Balance check"),

    /** Evaluate refill thresholds; triggers a claim when eligible and needed. */
    REFILL_CHECK(TaskCategory.REFILL, 30 * 60L, 300L, false, "Automatic refill check"),

    /** Discover miners via flopmesh /api/miners + /live. */
    MINER_DISCOVERY(TaskCategory.MINER, 30 * 60L, 60L, false, "Miner discovery"),

    /** Re-evaluate the selected miner (pricing/availability/reliability). */
    MINER_SELECTION(TaskCategory.MINER, 30 * 60L, 60L, false, "Miner selection"),

    /** Availability heartbeat for the currently selected miner. */
    MINER_MONITOR(TaskCategory.MINER, 10 * 60L, 60L, false, "Miner availability monitor"),

    /** Buy one inference session (escrow spend — SpendingGuard gated). */
    INFERENCE_RUN(TaskCategory.COMPUTE, 6 * 3600L, 300L, true, "Inference session"),

    /**
     * One playbook `offer-4turn-parallel` session: mailbox offer gates →
     * capacity wait → channel open → 4 inference turns → allowance wait →
     * cooperative close → flopscan verify. Aggressive, opt-in (OFF by default);
     * escrow 0.5 FLOP + fee ≈ 3.1 FLOP per session.
     */
    FARM_SESSION(TaskCategory.COMPUTE, 1800L, 900L, true, "Farm 4-turn strategy session"),

    /** Monitor active sessions until settled/voucher-visible. */
    SESSION_MONITOR(TaskCategory.COMPUTE, 10 * 60L, 60L, false, "Session monitor"),

    /** Verify settlement of paid sessions (voucher delta on-chain). */
    SETTLEMENT_CHECK(TaskCategory.PAYMENT, 15 * 60L, 60L, false, "Settlement verification"),

    /** Reconcile failed/unknown claims and stuck sessions. */
    TX_RECOVERY(TaskCategory.RECOVERY, 15 * 60L, 60L, false, "Transaction recovery"),

    /** Sync voucher ledger from flopmesh /api/vouchers. */
    VOUCHER_SYNC(TaskCategory.VOUCHER, 3600L, 60L, false, "Voucher synchronization"),

    /** Reward-rule / campaign doc watch (asks the docs endpoint). */
    VOUCHER_RULES_WATCH(TaskCategory.VOUCHER, 24 * 3600L, 3600L, false, "Reward rules watch"),

    /** RPC + faucet + flopmesh reachability/latency probe. */
    NETWORK_CHECK(TaskCategory.NETWORK, 5 * 60L, 60L, false, "Network health check"),

    /** Reminder cadence for wallet backup freshness. */
    BACKUP_CHECK(TaskCategory.BACKUP, 7 * 24 * 3600L, 3600L, false, "Backup freshness check"),

    /** Watch @flop-labs/sdk release notes for protocol changes. */
    SDK_WATCH(TaskCategory.SDK_WATCH, 7 * 24 * 3600L, 3600L, false, "SDK & CLI updates watch"),
}

/** Recommended defaults for a fresh install (Settings → "Reset to recommended"). */
object AutomationDefaults {
    val recommended: Map<TaskId, TaskConfig>
        get() = TaskId.entries.associateWith { it.recommendedConfig() }

    fun config(task: TaskId): TaskConfig = task.recommendedConfig()

    private fun TaskId.recommendedConfig(): TaskConfig =
        TaskConfig(
            taskId = this,
            enabled = this in DEFAULT_ENABLED,
            intervalSeconds = defaultIntervalSeconds,
            maxRetries = if (spending) 2 else 3,
            retryDelaySeconds = 60L,
            exponentialBackoff = true,
            maxDailyOperations = if (spending) 4 else 96,
            maxDailySpendFlop = if (spending) 2.0 else 0.0,
            minReserveFlop = if (spending) 1.0 else 0.0,
            priority = when (category) {
                TaskCategory.RECOVERY, TaskCategory.PAYMENT -> 8
                TaskCategory.FAUCET, TaskCategory.REFILL -> 7
                TaskCategory.COMPUTE -> 6
                else -> 5
            },
        )
}

/** Tasks enabled out of the box (read-only checks; spending tasks stay OFF until the user opts in). */
private val DEFAULT_ENABLED =
    setOf(
        TaskId.FAUCET_CHECK,
        TaskId.FAUCET_STATUS_VERIFY,
        TaskId.BALANCE_CHECK,
        TaskId.REFILL_CHECK,
        TaskId.MINER_DISCOVERY,
        TaskId.MINER_SELECTION,
        TaskId.MINER_MONITOR,
        TaskId.SESSION_MONITOR,
        TaskId.SETTLEMENT_CHECK,
        TaskId.TX_RECOVERY,
        TaskId.VOUCHER_SYNC,
        TaskId.NETWORK_CHECK,
        TaskId.BACKUP_CHECK,
    )

/** True when the task moves or could move funds. */
val TaskId.isSpending: Boolean
    get() = spending

/**
 * One task's complete user configuration. Persisted as JSON per task in
 * DataStore (key `task_config_<id>`); survives updates, crashes and reboots.
 * All fields are user-editable in the Automation Settings Center.
 */
@Serializable
data class TaskConfig(
    val taskId: TaskId,
    val enabled: Boolean = true,
    /** auto = scheduler-driven; manual = Run Now button only. */
    val mode: TaskMode = TaskMode.AUTO,
    /** User-configured interval, stored in seconds (from value+unit inputs). */
    val intervalSeconds: Long = taskId.defaultIntervalSeconds,
    /** Run immediately when automation starts, or wait for the fixed start time. */
    val startMode: StartMode = StartMode.IMMEDIATE,
    /** Fixed start time (epoch ms) used when [startMode] is [StartMode.AT_TIME]. */
    val startAtEpochMs: Long? = null,
    val maxRetries: Int = 3,
    val retryDelaySeconds: Long = 60L,
    val exponentialBackoff: Boolean = true,
    val maxDailyOperations: Int = 96,
    /** Per-task daily spend cap (FLOP); 0 = unlimited for non-spending tasks. */
    val maxDailySpendFlop: Double = 0.0,
    /** Minimum wallet reserve enforced before any spend (FLOP). */
    val minReserveFlop: Double = if (taskId.spending) 1.0 else 0.0,
    /** 0 (lowest) .. 10 (highest) — scheduler executes higher priorities first. */
    val priority: Int = 5,
    /** User pause (does not clear config); toggled from the dashboard/monitor. */
    val paused: Boolean = false,
) {
    /** The interval actually used: the user value clamped to the task floor. */
    val effectiveIntervalSeconds: Long
        get() = intervalSeconds.coerceAtLeast(taskId.floorSeconds)

    /** True when the configured value had to be clamped (UI shows a notice). */
    val clamped: Boolean
        get() = intervalSeconds < taskId.floorSeconds
}

enum class TaskMode { AUTO, MANUAL }

enum class StartMode { IMMEDIATE, AT_TIME }
