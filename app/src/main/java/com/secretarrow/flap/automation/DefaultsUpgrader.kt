package com.secretarrow.flap.automation

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.secretarrow.flap.core.data.repo.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * One-time v0.2.2 "keep-alive defaults" migration. Stored task configs and
 * app settings are persisted across updates, so a long-time user would keep
 * running with the OLD defaults (96-op daily caps that kill a 10-second task
 * after 16 minutes, a 2 FLOP/day spend budget that cannot cycle the faucet's
 * 10 FLOP/24 h refill, FAUCET_CLAIM / INFERENCE_RUN disabled) forever.
 *
 * On the first launch after updating, every task config that is still EXACTLY
 * a previously-shipped recommended shape (v0.2.0 or v0.2.1) is rewritten to
 * the current recommended config — anything the user customized does not
 * match any legacy shape and is preserved untouched. App-level spend values
 * still sitting on their old defaults are bumped the same way. A persisted
 * flag makes the pass run exactly once per install.
 */
@Singleton
class DefaultsUpgrader
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
        private val configStore: TaskConfigStore,
        private val settingsRepository: SettingsRepository,
    ) {
        /** Runs once per install; safe to call on every app start. */
        suspend fun migrateIfNeeded() {
            if (dataStore.data.first()[KEY_MIGRATED] != true) {
                val current = configStore.configs.first()
                TaskId.entries.forEach { task ->
                    val stored = current[task] ?: return@forEach
                    val matchesLegacy =
                        LEGACY_INTERVALS_V0_2_0[task]?.let { stored == legacyRecommended(task, it) } == true ||
                            LEGACY_INTERVALS_V0_2_1[task]?.let { stored == legacyRecommended(task, it) } == true
                    if (matchesLegacy) {
                        configStore.updateConfig(task) { AutomationDefaults.config(task) }
                    }
                }
                settingsRepository.update { s ->
                    s.copy(
                        dailySpendBudgetFlop = if (s.dailySpendBudgetFlop == 2.0) 10.0 else s.dailySpendBudgetFlop,
                        maxSessionEscrowFlop = if (s.maxSessionEscrowFlop == 2.0) 4.0 else s.maxSessionEscrowFlop,
                    )
                }
                dataStore.edit { it[KEY_MIGRATED] = true }
            }
            // Always attempted, guarded by its own one-time flag, AFTER the
            // v0.2.2 pass: a device that already migrated (v0.2.2–v0.2.4
            // users) skips the block above but still lands on the faucet-yield
            // defaults, and a pre-v0.2.2 device is walked 2.0 → 10.0 → 90.0
            // in the right order.
            migrateV025FaucetYieldDefaults()
            // After the v0.2.5 pass: existing installs walk onto the v0.2.6
            // voucher-yield defaults (288-op INFERENCE_RUN cap, FARM_SESSION
            // on). Same one-time-flag pattern as the passes above.
            migrateV026VoucherYieldDefaults()
        }

        /**
         * One-time v0.2.5 "faucet-yield defaults" lift. Devices that already
         * ran the v0.2.2 migration (or shipped with v0.2.2–v0.2.4) sit on the
         * old 10 FLOP/day budget and the dormant refill target — enough for
         * ONE refill cycle per day, far below the live faucet's 100 FLOP/24 h
         * allowance. Task configs still EXACTLY on a previously-shipped
         * recommended shape are lifted onto the current recommended config;
         * anything the user actually customized matches no legacy shape and
         * is preserved. App-level values still sitting on an old DEFAULT
         * (indistinguishable from a deliberate choice of that same number —
         * the accepted trade-off of this design) are bumped the same way.
         */
        private suspend fun migrateV025FaucetYieldDefaults() {
            if (dataStore.data.first()[KEY_MIGRATED_V025] == true) return
            val current = configStore.configs.first()
            TaskId.entries.forEach { task ->
                val stored = current[task] ?: return@forEach
                val matchesLegacy =
                    stored == legacyRecommended(task, LEGACY_INTERVALS_V0_2_1.getValue(task)) ||
                        stored == legacyV022Recommended(task)
                if (matchesLegacy) {
                    configStore.updateConfig(task) { AutomationDefaults.config(task) }
                }
            }
            settingsRepository.update { s ->
                s.copy(
                    dailySpendBudgetFlop = if (s.dailySpendBudgetFlop == 10.0) 90.0 else s.dailySpendBudgetFlop,
                    lowBalanceThresholdFlop = if (s.lowBalanceThresholdFlop == 1.0) 2.0 else s.lowBalanceThresholdFlop,
                )
            }
            dataStore.edit { it[KEY_MIGRATED_V025] = true }
        }

        /**
         * One-time v0.2.6 "voucher-yield defaults" lift (live-tuned against
         * faucet /limits + flopmesh /miners + the gateway model catalog,
         * 2026-12-25): the INFERENCE_RUN op cap rises 192 → 288 (at the live
         * 2.8 FLOP cheapest-escrow the 90 FLOP/day spend cap binds first; the
         * op cap must only bind when cheap offers return) and the FARM_SESSION
         * playbook goes ON by default (its MESH_GATEWAY lane is wired
         * end-to-end and carries the highest voucher/session). Task configs
         * still EXACTLY on the v0.2.5 recommended shape are lifted onto the
         * current recommended config; anything the user customized matches no
         * legacy shape and is preserved. No app-level setting changes in this
         * pass — the inference prompt size is forged in code, never stored.
         */
        private suspend fun migrateV026VoucherYieldDefaults() {
            if (dataStore.data.first()[KEY_MIGRATED_V026] == true) return
            val current = configStore.configs.first()
            TaskId.entries.forEach { task ->
                val stored = current[task] ?: return@forEach
                if (stored == legacyV025Recommended(task)) {
                    configStore.updateConfig(task) { AutomationDefaults.config(task) }
                }
            }
            dataStore.edit { it[KEY_MIGRATED_V026] = true }
        }

        /**
         * The recommended [TaskConfig] shape v0.2.5 shipped for [task] — the
         * current recommended config minus exactly this release's two default
         * changes (INFERENCE_RUN 192 ops, FARM_SESSION disabled).
         */
        private fun legacyV025Recommended(task: TaskId): TaskConfig =
            when (task) {
                TaskId.INFERENCE_RUN -> AutomationDefaults.config(task).copy(maxDailyOperations = 192)
                TaskId.FARM_SESSION -> AutomationDefaults.config(task).copy(enabled = false)
                else -> AutomationDefaults.config(task)
            }

        /**
         * The recommended [TaskConfig] shape v0.2.2–v0.2.4 shipped for [task]
         * (the "keep-alive" defaults: 10 s cadence, 24-op/10 FLOP spending
         * caps).
         */
        private fun legacyV022Recommended(task: TaskId): TaskConfig =
            TaskConfig(
                taskId = task,
                enabled = task in DEFAULT_ENABLED_V0_2_2,
                intervalSeconds = if (task == TaskId.BACKUP_CHECK || task == TaskId.SDK_WATCH) 7 * 24 * 3600L else 10L,
                maxRetries = if (task.spending) 2 else 3,
                retryDelaySeconds = 10L,
                exponentialBackoff = true,
                maxDailyOperations = if (task.spending) 24 else 8_640,
                maxDailySpendFlop = if (task.spending) 10.0 else 0.0,
                minReserveFlop = if (task.spending) 1.0 else 0.0,
                priority =
                    when (task.category) {
                        TaskCategory.RECOVERY, TaskCategory.PAYMENT -> 8
                        TaskCategory.FAUCET, TaskCategory.REFILL -> 7
                        TaskCategory.COMPUTE -> 6
                        else -> 5
                    },
            )

        /** The recommended [TaskConfig] a given release shipped for [task]. */
        private fun legacyRecommended(
            task: TaskId,
            intervalSeconds: Long,
        ): TaskConfig =
            TaskConfig(
                taskId = task,
                enabled = task in LEGACY_DEFAULT_ENABLED,
                intervalSeconds = intervalSeconds,
                maxRetries = if (task.spending) 2 else 3,
                retryDelaySeconds = 10L,
                exponentialBackoff = true,
                maxDailyOperations = if (task.spending) 4 else 96,
                maxDailySpendFlop = if (task.spending) 2.0 else 0.0,
                minReserveFlop = if (task.spending) 1.0 else 0.0,
                priority =
                    when (task.category) {
                        TaskCategory.RECOVERY, TaskCategory.PAYMENT -> 8
                        TaskCategory.FAUCET, TaskCategory.REFILL -> 7
                        TaskCategory.COMPUTE -> 6
                        else -> 5
                    },
            )

        companion object {
            private val KEY_MIGRATED = booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")

            /** One-time flag for the v0.2.5 faucet-yield defaults lift. */
            private val KEY_MIGRATED_V025 = booleanPreferencesKey("defaults_v0_2_5_faucet_yield_migrated")

            /** One-time flag for the v0.2.6 voucher-yield defaults lift. */
            private val KEY_MIGRATED_V026 = booleanPreferencesKey("defaults_v0_2_6_voucher_yield_migrated")

            /** Default-enabled set shipped by v0.2.2–v0.2.4 (identical shapes). */
            private val DEFAULT_ENABLED_V0_2_2 =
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
                    TaskId.SESSION_MONITOR,
                    TaskId.SETTLEMENT_CHECK,
                    TaskId.TX_RECOVERY,
                    TaskId.VOUCHER_SYNC,
                    TaskId.NETWORK_CHECK,
                    TaskId.BACKUP_CHECK,
                )

            /** Default-enabled set shipped by every release before v0.2.2. */
            private val LEGACY_DEFAULT_ENABLED =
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

            /** Recommended intervals (seconds) shipped in v0.2.0. */
            private val LEGACY_INTERVALS_V0_2_0 =
                mapOf(
                    TaskId.FAUCET_CHECK to 10L,
                    TaskId.FAUCET_CLAIM to 30L,
                    TaskId.FAUCET_STATUS_VERIFY to 10L,
                    TaskId.BALANCE_CHECK to 10L,
                    TaskId.REFILL_CHECK to 10L,
                    TaskId.MINER_DISCOVERY to 30 * 60L,
                    TaskId.MINER_SELECTION to 30 * 60L,
                    TaskId.MINER_MONITOR to 10 * 60L,
                    TaskId.INFERENCE_RUN to 6 * 3600L,
                    TaskId.FARM_SESSION to 1800L,
                    TaskId.SESSION_MONITOR to 10L,
                    TaskId.SETTLEMENT_CHECK to 60L,
                    TaskId.TX_RECOVERY to 10L,
                    TaskId.VOUCHER_SYNC to 30 * 60L,
                    TaskId.VOUCHER_RULES_WATCH to 24 * 3600L,
                    TaskId.NETWORK_CHECK to 60L,
                    TaskId.BACKUP_CHECK to 7 * 24 * 3600L,
                    TaskId.SDK_WATCH to 7 * 24 * 3600L,
                )

            /** Recommended intervals (seconds) shipped in v0.2.1 (fastest-floor release). */
            private val LEGACY_INTERVALS_V0_2_1 =
                TaskId.entries.associateWith { task ->
                    if (task == TaskId.BACKUP_CHECK || task == TaskId.SDK_WATCH) 7 * 24 * 3600L else 10L
                }
        }
    }
