package com.secretarrow.flap.automation

import androidx.datastore.preferences.core.Preferences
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
            assertEquals(10.0, settings.flow.value.dailySpendBudgetFlop, 1e-9)
            assertEquals(4.0, settings.flow.value.maxSessionEscrowFlop, 1e-9)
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
}
