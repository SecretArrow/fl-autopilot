package com.secretarrow.flap.automation

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.engine.FakeTaskConfigStore
import com.secretarrow.flap.testing.FakeSettingsRepository
import com.secretarrow.flap.testing.newTestDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [DefaultsUpgrader] migration tests: a device that already stored the old
 * recommended configs (v0.2.0/v0.2.1 shapes) must be lifted onto the
 * keep-alive defaults on first launch after update, while anything the user
 * actually customized is preserved untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DefaultsUpgraderTest {
    private lateinit var dataStore: androidx.datastore.core.DataStore<Preferences>
    private lateinit var configStore: FakeTaskConfigStore
    private lateinit var settings: FakeSettingsRepository

    private fun setUp() {
        dataStore = newTestDataStore("upgrader")
        configStore = FakeTaskConfigStore()
        settings = FakeSettingsRepository(AppSettings(dailySpendBudgetFlop = 2.0, maxSessionEscrowFlop = 2.0))
    }

    private fun upgrader() = DefaultsUpgrader(dataStore, configStore, settings)

    @Test
    fun `legacy v0_2_1 configs are lifted onto the keep-alive defaults`() =
        runTest {
            setUp()
            // The exact shape v0.2.1 shipped for FAUCET_CLAIM: disabled, 10 s,
            // 96-op cap — stored on the user's device since that release.
            configStore.overrides.value =
                mapOf(
                    TaskId.FAUCET_CLAIM to
                        TaskConfig(
                            taskId = TaskId.FAUCET_CLAIM,
                            enabled = false,
                            intervalSeconds = 10L,
                            maxRetries = 3,
                            retryDelaySeconds = 10L,
                            exponentialBackoff = true,
                            maxDailyOperations = 96,
                            maxDailySpendFlop = 0.0,
                            minReserveFlop = 0.0,
                            priority = 7,
                        ),
                )
            upgrader().migrateIfNeeded()
            val migrated = configStore.configs.first()[TaskId.FAUCET_CLAIM]!!
            assertTrue(migrated.enabled)
            assertEquals(10L, migrated.intervalSeconds)
            assertEquals(8_640, migrated.maxDailyOperations)
        }

    @Test
    fun `legacy v0_2_0 intervals are migrated too`() =
        runTest {
            setUp()
            configStore.overrides.value =
                mapOf(
                    TaskId.MINER_DISCOVERY to
                        TaskConfig(
                            taskId = TaskId.MINER_DISCOVERY,
                            enabled = true,
                            intervalSeconds = 30 * 60L,
                            maxRetries = 3,
                            retryDelaySeconds = 10L,
                            exponentialBackoff = true,
                            maxDailyOperations = 96,
                            maxDailySpendFlop = 0.0,
                            minReserveFlop = 0.0,
                            priority = 5,
                        ),
                )
            upgrader().migrateIfNeeded()
            val migrated = configStore.configs.first()[TaskId.MINER_DISCOVERY]!!
            assertTrue(migrated.enabled)
            assertEquals(10L, migrated.intervalSeconds)
            assertEquals(8_640, migrated.maxDailyOperations)
        }

    @Test
    fun `customized configs are preserved`() =
        runTest {
            setUp()
            val custom =
                TaskConfig(
                    taskId = TaskId.NETWORK_CHECK,
                    enabled = true,
                    intervalSeconds = 120L,
                    maxRetries = 3,
                    retryDelaySeconds = 10L,
                    exponentialBackoff = true,
                    maxDailyOperations = 96,
                    maxDailySpendFlop = 0.0,
                    minReserveFlop = 0.0,
                    priority = 5,
                )
            configStore.overrides.value = mapOf(TaskId.NETWORK_CHECK to custom)
            upgrader().migrateIfNeeded()
            val after = configStore.configs.first()[TaskId.NETWORK_CHECK]!!
            assertEquals(custom, after)
        }

    @Test
    fun `spend settings still on old defaults are bumped, custom values kept`() =
        runTest {
            setUp()
            upgrader().migrateIfNeeded()
            // Pre-v0.2.2 values walk the FULL chain: 2.0 → 10.0 (v0.2.2
            // keep-alive) → 90.0 (v0.2.5 faucet-yield) in one launch.
            assertEquals(90.0, settings.flow.value.dailySpendBudgetFlop, 1e-9)
            assertEquals(4.0, settings.flow.value.maxSessionEscrowFlop, 1e-9)
            assertEquals(2.0, settings.flow.value.lowBalanceThresholdFlop, 1e-9)
        }

    @Test
    fun `v0_2_4 default configs are lifted onto the faucet-yield defaults`() =
        runTest {
            setUp()
            // The exact INFERENCE_RUN shape v0.2.2–v0.2.4 shipped: 10 s,
            // 24-op cap, 10 FLOP/day task budget. The device already ran the
            // v0.2.2 migration (KEY_MIGRATED set) — only the v0.2.5 lift runs.
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")] = true }
            configStore.overrides.value =
                mapOf(
                    TaskId.INFERENCE_RUN to
                        TaskConfig(
                            taskId = TaskId.INFERENCE_RUN,
                            enabled = true,
                            intervalSeconds = 10L,
                            maxRetries = 2,
                            retryDelaySeconds = 10L,
                            exponentialBackoff = true,
                            maxDailyOperations = 24,
                            maxDailySpendFlop = 10.0,
                            minReserveFlop = 1.0,
                            priority = 6,
                        ),
                )
            settings.flow.value =
                settings.flow.value.copy(dailySpendBudgetFlop = 10.0, lowBalanceThresholdFlop = 1.0)

            upgrader().migrateIfNeeded()

            val migrated = configStore.configs.first()[TaskId.INFERENCE_RUN]!!
            assertEquals(288, migrated.maxDailyOperations)
            assertEquals(90.0, migrated.maxDailySpendFlop, 1e-9)
            assertEquals(90.0, settings.flow.value.dailySpendBudgetFlop, 1e-9)
            assertEquals(2.0, settings.flow.value.lowBalanceThresholdFlop, 1e-9)
        }

    @Test
    fun `customized v0_2_4 configs survive the faucet-yield lift`() =
        runTest {
            setUp()
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")] = true }
            // The user tuned their own interval — nothing matches a legacy
            // shape, so the lift must not touch it.
            val custom =
                TaskConfig(
                    taskId = TaskId.INFERENCE_RUN,
                    enabled = true,
                    intervalSeconds = 300L,
                    maxRetries = 2,
                    retryDelaySeconds = 10L,
                    exponentialBackoff = true,
                    maxDailyOperations = 24,
                    maxDailySpendFlop = 10.0,
                    minReserveFlop = 1.0,
                    priority = 6,
                )
            configStore.overrides.value = mapOf(TaskId.INFERENCE_RUN to custom)
            settings.flow.value =
                settings.flow.value.copy(dailySpendBudgetFlop = 55.0, lowBalanceThresholdFlop = 1.5)

            upgrader().migrateIfNeeded()

            assertEquals(custom, configStore.configs.first()[TaskId.INFERENCE_RUN]!!)
            assertEquals(55.0, settings.flow.value.dailySpendBudgetFlop, 1e-9)
            assertEquals(1.5, settings.flow.value.lowBalanceThresholdFlop, 1e-9)
        }

    @Test
    fun `migration runs exactly once`() =
        runTest {
            setUp()
            configStore.overrides.value = emptyMap()
            upgrader().migrateIfNeeded()
            // The user customizes AFTER the upgrade — the second pass must
            // not fight them.
            configStore.setEnabled(TaskId.FAUCET_CLAIM, false)
            upgrader().migrateIfNeeded()
            assertFalse(configStore.configs.first()[TaskId.FAUCET_CLAIM]!!.enabled)
        }

    @Test
    fun `v0_2_5 default configs are lifted onto the voucher-yield defaults`() =
        runTest {
            setUp()
            // A v0.2.5 device: both earlier one-time flags are already set, so
            // only the v0.2.6 pass runs.
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")] = true }
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_5_faucet_yield_migrated")] = true }
            // The exact v0.2.5 recommended shapes: INFERENCE_RUN at the old
            // 192-op cap, FARM_SESSION disabled by default.
            configStore.overrides.value =
                mapOf(
                    TaskId.INFERENCE_RUN to AutomationDefaults.config(TaskId.INFERENCE_RUN).copy(maxDailyOperations = 192),
                    TaskId.FARM_SESSION to AutomationDefaults.config(TaskId.FARM_SESSION).copy(enabled = false),
                )

            upgrader().migrateIfNeeded()

            val inference = configStore.configs.first()[TaskId.INFERENCE_RUN]!!
            assertEquals(288, inference.maxDailyOperations)
            val farm = configStore.configs.first()[TaskId.FARM_SESSION]!!
            assertTrue("the farm playbook lifts ON for default-shaped configs", farm.enabled)
        }

    @Test
    fun `customized v0_2_5 configs survive the voucher-yield lift`() =
        runTest {
            setUp()
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")] = true }
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_5_faucet_yield_migrated")] = true }
            // The user tuned their own interval (INFERENCE_RUN) and opted into
            // the farm lane early with a custom cadence (FARM_SESSION) —
            // neither matches a legacy shape, so the lift must not touch them.
            val customInference = AutomationDefaults.config(TaskId.INFERENCE_RUN).copy(intervalSeconds = 300L, maxDailyOperations = 192)
            val customFarm = AutomationDefaults.config(TaskId.FARM_SESSION).copy(enabled = true, intervalSeconds = 1800L)
            configStore.overrides.value =
                mapOf(
                    TaskId.INFERENCE_RUN to customInference,
                    TaskId.FARM_SESSION to customFarm,
                )

            upgrader().migrateIfNeeded()

            assertEquals(customInference, configStore.configs.first()[TaskId.INFERENCE_RUN]!!)
            assertEquals(customFarm, configStore.configs.first()[TaskId.FARM_SESSION]!!)
        }

    @Test
    fun `the voucher-yield lift runs exactly once`() =
        runTest {
            setUp()
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_2_keep_alive_migrated")] = true }
            dataStore.edit { it[booleanPreferencesKey("defaults_v0_2_5_faucet_yield_migrated")] = true }
            configStore.overrides.value =
                mapOf(TaskId.FARM_SESSION to AutomationDefaults.config(TaskId.FARM_SESSION).copy(enabled = false))
            upgrader().migrateIfNeeded()
            assertTrue(configStore.configs.first()[TaskId.FARM_SESSION]!!.enabled)
            // The user turns the lane back OFF after the upgrade — the second
            // pass must not fight them.
            configStore.setEnabled(TaskId.FARM_SESSION, false)
            upgrader().migrateIfNeeded()
            assertFalse(configStore.configs.first()[TaskId.FARM_SESSION]!!.enabled)
        }
}
