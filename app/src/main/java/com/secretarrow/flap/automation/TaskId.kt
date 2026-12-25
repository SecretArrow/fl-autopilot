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
 *  - `defaultIntervalSeconds`: the recommended cadence — the FASTEST cadence
 *    the app allows for every opportunity task (== the 10 s floor), because the
 *    network is busy and every extra second of delay is a lost chance at a
 *    grant, a free miner slot or a campaign reward;
 *  - `floorSeconds`: the minimum effective interval Android/protocol allows
 *    (shown to the user as "effective interval" when their configured value
 *    is lower). Every task can run as fast as every 10 seconds — the 10 s
 *    floor matches the faucet's own per-IP cooldown;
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
    FAUCET_CHECK(TaskCategory.FAUCET, 10L, 10L, false, "Faucet availability check"),

    /** Submit one signed agent claim (only when locally eligible; grabs the grant the instant cooldown lapses). */
    FAUCET_CLAIM(TaskCategory.FAUCET, 10L, 10L, false, "Faucet claim attempt"),

    /** Follow a pending async claim receipt on the status lane. */
    FAUCET_STATUS_VERIFY(TaskCategory.FAUCET, 10L, 10L, false, "Claim status verification"),

    /** Poll the wallet balance on-chain (free/reserved/nonce). */
    BALANCE_CHECK(TaskCategory.BALANCE, 10L, 10L, false, "Balance check"),

    /** Evaluate refill thresholds; triggers a claim when eligible and needed (multi-refill cadence). */
    REFILL_CHECK(TaskCategory.REFILL, 10L, 10L, false, "Automatic refill check"),

    /** Discover miners via flopmesh /api/miners + /live (busy network = slots vanish fast, scan fast). */
    MINER_DISCOVERY(TaskCategory.MINER, 10L, 10L, false, "Miner discovery"),

    /** Re-evaluate the selected miner (pricing/availability/reliability). */
    MINER_SELECTION(TaskCategory.MINER, 10L, 10L, false, "Miner selection"),

    /** Availability heartbeat for the currently selected miner. */
    MINER_MONITOR(TaskCategory.MINER, 10L, 10L, false, "Miner availability monitor"),

    /** Buy one inference session (escrow spend — SpendingGuard gated; skips while a session is active). */
    INFERENCE_RUN(TaskCategory.COMPUTE, 10L, 10L, true, "Inference session"),

    /**
     * One playbook `offer-4turn-parallel` session: mailbox offer gates →
     * capacity wait → channel open → 4 inference turns → allowance wait →
     * cooperative close → flopscan verify. ON by default (v0.2.6): the lane
     * is wired end-to-end through the live MESH_GATEWAY purchase path, its
     * mailbox gates (escrow ≤0.5 FLOP, duration ≥1200 s) and SpendingGuard
     * bounds stay in force, and it carries the highest voucher/session
     * (≈0.15 FLOP) of the two compute lanes; escrow 0.5 FLOP + fee ≈ 3.1
     * FLOP per session.
     */
    FARM_SESSION(TaskCategory.COMPUTE, 10L, 10L, true, "Farm 4-turn strategy session"),

    /** Monitor active sessions until settled/voucher-visible. */
    SESSION_MONITOR(TaskCategory.COMPUTE, 10L, 10L, false, "Session monitor"),

    /** Verify settlement of paid sessions (voucher delta on-chain). */
    SETTLEMENT_CHECK(TaskCategory.PAYMENT, 10L, 10L, false, "Settlement verification"),

    /** Reconcile failed/unknown claims and stuck sessions. */
    TX_RECOVERY(TaskCategory.RECOVERY, 10L, 10L, false, "Transaction recovery"),

    /** Sync voucher ledger from flopmesh /api/vouchers. */
    VOUCHER_SYNC(TaskCategory.VOUCHER, 10L, 10L, false, "Voucher synchronization"),

    /** Reward-rule / campaign doc watch (asks the docs endpoint). */
    VOUCHER_RULES_WATCH(TaskCategory.VOUCHER, 10L, 10L, false, "Reward rules watch"),

    /** RPC + faucet + flopmesh reachability/latency probe (re-selects the best RPC node). */
    NETWORK_CHECK(TaskCategory.NETWORK, 10L, 10L, false, "Network health check"),

    /** Reminder cadence for wallet backup freshness. */
    BACKUP_CHECK(TaskCategory.BACKUP, 7 * 24 * 3600L, 10L, false, "Backup freshness check"),

    /** Watch @flop-labs/sdk release notes for protocol changes. */
    SDK_WATCH(TaskCategory.SDK_WATCH, 7 * 24 * 3600L, 10L, false, "SDK & CLI updates watch"),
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
            retryDelaySeconds = 10L,
            exponentialBackoff = true,
            // Continuous operation: a read-only task at the 10 s floor runs up
            // to 8 640 times per rolling day — capping it at 96 would kill the
            // task after 16 minutes. Spending tasks stay bounded (see below).
            maxDailyOperations =
                when (this) {
                    // LIVE-TUNED (faucet /limits 2026-12-25): with the cheapest
                    // ready miner escrow at 2.8 FLOP the 90 FLOP/day spend cap
                    // buys ~28 sessions — the op cap stays above it (288) so it
                    // only binds when cheap mailbox offers return (0.1–0.5
                    // FLOP outliers live-observed), never throttling the loop.
                    TaskId.INFERENCE_RUN -> 288
                    else -> if (spending) 24 else 8_640
                },
            // The daily spend budget mirrors the live refill cycle: the faucet
            // replaces up to 100 FLOP/24 h, so INFERENCE_RUN may recycle up to
            // 90 FLOP of it per day (margin for fees), keeping the wallet in
            // the grant→spend→voucher loop the whole day. The FARM_SESSION
            // playbook keeps its own tight 10 FLOP/day task budget on top of
            // the global SpendingGuard cap.
            maxDailySpendFlop =
                when (this) {
                    TaskId.INFERENCE_RUN -> 90.0
                    else -> if (spending) 10.0 else 0.0
                },
            minReserveFlop = if (spending) 1.0 else 0.0,
            priority =
                when (category) {
                    TaskCategory.RECOVERY, TaskCategory.PAYMENT -> 8
                    TaskCategory.FAUCET, TaskCategory.REFILL -> 7
                    TaskCategory.COMPUTE -> 6
                    else -> 5
                },
        )
}

/**
 * Tasks enabled out of the box — everything the user asked for runs
 * continuously from the first Start: faucet grants (FAUCET_CLAIM),
 * multi-refill, miner discovery/selection/monitor, miner shopping
 * (INFERENCE_RUN — bounded by SpendingGuard, the daily budget and the
 * reserve floor), the farm playbook (FARM_SESSION — live MESH_GATEWAY lane
 * with its own mailbox gates and 10 FLOP/day task budget),
 * settlement/recovery watching, voucher syncing AND the reward-rules watch,
 * and the read-only checks. Only SDK_WATCH stays off (no engine is installed
 * for it — the tick only runs bound engines).
 */
private val DEFAULT_ENABLED =
    setOf(
        TaskId.FAUCET_CHECK,
        TaskId.FAUCET_CLAIM,
        TaskId.FAUCET_STATUS_VERIFY,
        TaskId.BALANCE_CHECK,
        TaskId.REFILL_CHECK,
        TaskId.MINER_DISCOVERY,
        TaskId.MINER_SELECTION,
        TaskId.MINER_MONITOR,
        TaskId.INFERENCE_RUN,
        TaskId.FARM_SESSION,
        TaskId.SESSION_MONITOR,
        TaskId.SETTLEMENT_CHECK,
        TaskId.TX_RECOVERY,
        TaskId.VOUCHER_SYNC,
        TaskId.VOUCHER_RULES_WATCH,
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
    val retryDelaySeconds: Long = 10L,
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
