package com.secretarrow.flap.wallet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.core.data.db.AutomationStateEntity
import com.secretarrow.flap.testing.TEST_MNEMONIC_12
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

// ---------------------------------------------------------------------------
// Tests — the in-memory fakes (FakeCryptoVault, FakeWalletRepository,
// FakeBackupRegistryDao, FakeAutomationStateDao) live in BackupManagerTest.kt;
// same package, shared by both suites.
// ---------------------------------------------------------------------------

/**
 * Robolectric tests for [WalletSecurityCenter]: the backup-first deletion
 * guard for healthy wallets and its ONE waiver — a wallet whose phrase is
 * unreadable (legacy v0.1.0 encryption bug) can never be backed up, so
 * guarded deletion must proceed or the user is deadlocked forever.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class WalletSecurityCenterTest {
    private lateinit var context: Context
    private lateinit var walletRepository: FakeWalletRepository
    private lateinit var registryDao: FakeBackupRegistryDao
    private lateinit var automationStateDao: FakeAutomationStateDao
    private lateinit var securityCenter: WalletSecurityCenter

    private val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        walletRepository = FakeWalletRepository()
        registryDao = FakeBackupRegistryDao()
        automationStateDao = FakeAutomationStateDao()
        val backupManager =
            BackupManager(
                context = context,
                walletRepository = walletRepository,
                backupRegistryDao = registryDao,
                cryptoVault = FakeCryptoVault(),
                ioDispatcher = dispatcher,
            )
        securityCenter =
            WalletSecurityCenter(
                context = context,
                walletRepository = walletRepository,
                backupManager = backupManager,
                automationStateDao = automationStateDao,
                ioDispatcher = dispatcher,
            )
    }

    @Test
    fun `deletion refuses without a verified backup for a healthy wallet`() =
        runTest {
            val account = walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val result = securityCenter.deleteWalletWithGuard(account.address, backupVerified = false)
            assertTrue(result.isFailure)
            assertEquals("Refusing to delete: create and verify a backup first", result.exceptionOrNull()?.message)
            // The wallet is untouched.
            assertEquals(1, walletRepository.walletCount())
        }

    @Test
    fun `an unreadable wallet can be deleted WITHOUT a backup - the deadlock waiver`() =
        runTest {
            walletRepository.unreadable = true
            val account = walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            automationStateDao.upsert(AutomationStateEntity(taskId = "FAUCET_CLAIM", json = "{}"))

            val result = securityCenter.deleteWalletWithGuard(account.address, backupVerified = false, phraseUnreadable = true)
            assertTrue(result.isSuccess)
            assertEquals(0, walletRepository.walletCount())
            // Automation state is cleared so tasks never reference the dead wallet.
            assertEquals(1, automationStateDao.clearCalls)
        }

    @Test
    fun `the unreadable-wallet waiver still demands the exact address`() =
        runTest {
            val account = walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val result =
                securityCenter.deleteWalletWithGuard(
                    expectedAddress = "5D8AfWDeadBeef",
                    backupVerified = false,
                    phraseUnreadable = true,
                )
            assertTrue(result.isFailure)
            assertTrue(
                result
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .startsWith("Address mismatch"),
            )
            assertEquals(1, walletRepository.walletCount())
        }

    @Test
    fun `readiness flags an unreadable wallet with the recovery guidance`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            walletRepository.unreadable = true

            val readiness = securityCenter.recoveryReadiness()
            assertFalse(readiness.phraseReadable!!)
            assertTrue(readiness.risks.any { it.contains("unreadable") && it.contains("Delete this wallet") })
        }

    @Test
    fun `readiness of a readable wallet keeps the backup risk but not the legacy one`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)

            val readiness = securityCenter.recoveryReadiness()
            assertTrue(readiness.phraseReadable!!)
            assertTrue(readiness.risks.any { it.contains("No verified backup") })
            assertFalse(readiness.risks.any { it.contains("unreadable") })
        }
}
