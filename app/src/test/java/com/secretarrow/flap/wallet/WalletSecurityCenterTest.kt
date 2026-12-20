package com.secretarrow.flap.wallet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.LegacyVaultBlobException
import com.secretarrow.flap.core.data.db.AutomationStateDao
import com.secretarrow.flap.core.data.db.AutomationStateEntity
import com.secretarrow.flap.core.data.db.BackupRegistryDao
import com.secretarrow.flap.core.data.db.BackupRegistryEntity
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.testing.TEST_MNEMONIC_12
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

// ---------------------------------------------------------------------------
// In-memory fakes (same pattern as BackupManagerTest / testing/Fakes.kt)
// ---------------------------------------------------------------------------

/** Deterministic AES-GCM vault — same blob contract as KeystoreVault, no Keystore. */
class FakeCryptoVault : CryptoVault {
    private val key =
        SecretKeySpec(
            MessageDigest.getInstance("SHA-256").digest("fl-sc-test-vault-key".toByteArray(Charsets.UTF_8)),
            "AES",
        )

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return byteArrayOf(MAGIC) + cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        check(blob.firstOrNull() == MAGIC) { "Unknown vault blob" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob.copyOfRange(1, IV_LEN + 1)))
        return cipher.doFinal(blob.copyOfRange(IV_LEN + 1, blob.size))
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val MAGIC: Byte = 0x46
        const val IV_LEN = 12
    }
}

/**
 * In-memory [WalletRepository] whose [isPhraseReadable] is presettable, so the
 * unreadable (legacy v0.1.0 encryption bug) wallet behaviour can be exercised.
 */
class FakeWalletRepository : WalletRepository {
    val accountsFlow = MutableStateFlow<List<WalletAccount>>(emptyList())
    val activeIdFlow = MutableStateFlow<String?>(null)
    val seeds = mutableMapOf<String, String>()

    /** When null (default), readability is derived from seed presence. */
    var unreadable: Boolean? = null

    override val accounts: Flow<List<WalletAccount>> = accountsFlow

    override val activeAccount: Flow<WalletAccount?> =
        combine(accountsFlow, activeIdFlow) { list, activeId -> list.firstOrNull { it.id == activeId } ?: list.firstOrNull() }

    override suspend fun createWallet(
        name: String,
        words: Int,
    ): WalletAccount = addAccount(name)

    override suspend fun importWallet(
        name: String,
        mnemonic: String,
    ): WalletAccount = addAccount(name, mnemonic)

    override suspend fun setActive(id: String) {
        activeIdFlow.value = id
    }

    override suspend fun delete(id: String) {
        accountsFlow.value = accountsFlow.value.filterNot { it.id == id }
        seeds.remove(id)
        if (activeIdFlow.value == id) activeIdFlow.value = null
    }

    override suspend fun rename(
        id: String,
        name: String,
    ) {
        accountsFlow.value = accountsFlow.value.map { if (it.id == id) it.copy(name = name) else it }
    }

    override suspend fun walletCount(): Int = accountsFlow.value.size

    override suspend fun revealMnemonic(id: String): String {
        if (unreadable == true) throw LegacyVaultBlobException("cannot be decrypted")
        return seeds[id] ?: error("No recovery phrase stored for this account")
    }

    override suspend fun isPhraseReadable(id: String): Boolean = unreadable ?: seeds.containsKey(id)

    override suspend fun refreshBalance(id: String): WalletAccount = accountsFlow.value.first { it.id == id }

    override suspend fun getAccount(id: String): WalletAccount? = accountsFlow.value.firstOrNull { it.id == id }

    private fun addAccount(
        name: String,
        mnemonic: String = TEST_MNEMONIC_12,
    ): WalletAccount {
        val account =
            WalletAccount(
                id = "account-${accountsFlow.value.size}",
                name = name.ifBlank { "Autopilot Wallet" },
                address =
                    com.secretarrow.flap.core.crypto.WalletKeys
                        .importWallet(mnemonic)
                        .address,
                publicKeyHex = "",
                createdAt = 0L,
                mnemonicWordCount = mnemonic.trim().split("\\s+".toRegex()).size,
            )
        accountsFlow.value = accountsFlow.value + account
        seeds[account.id] = mnemonic
        activeIdFlow.value = account.id
        return account
    }
}

class FakeBackupRegistryDao : BackupRegistryDao {
    val rows = MutableStateFlow<List<BackupRegistryEntity>>(emptyList())

    override fun observeAll(): Flow<List<BackupRegistryEntity>> = rows

    override suspend fun insert(entry: BackupRegistryEntity): Long {
        val id = (rows.value.maxOfOrNull { it.id } ?: 0L) + 1L
        rows.value = rows.value + entry.copy(id = id)
        return id
    }

    override suspend fun latest(): BackupRegistryEntity? = rows.value.maxByOrNull { it.createdAtEpochMs }
}

class FakeAutomationStateDao : AutomationStateDao {
    val rows = MutableStateFlow<List<AutomationStateEntity>>(emptyList())
    var clearCalls = 0

    override fun observeAll(): Flow<List<AutomationStateEntity>> = rows

    override suspend fun get(taskId: String): AutomationStateEntity? = rows.value.firstOrNull { it.taskId == taskId }

    override suspend fun upsert(entity: AutomationStateEntity) {
        rows.value = rows.value.filterNot { it.taskId == entity.taskId } + entity
    }

    override suspend fun clear() {
        clearCalls++
        rows.value = emptyList()
    }
}

// ---------------------------------------------------------------------------
// Tests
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
