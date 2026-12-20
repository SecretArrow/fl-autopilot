package com.secretarrow.flap.wallet

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.LegacyVaultBlobException
import com.secretarrow.flap.core.crypto.WalletKeys
import com.secretarrow.flap.core.data.db.AutomationStateDao
import com.secretarrow.flap.core.data.db.AutomationStateEntity
import com.secretarrow.flap.core.data.db.BackupRegistryDao
import com.secretarrow.flap.core.data.db.BackupRegistryEntity
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.util.BackupExporter
import com.secretarrow.flap.testing.TEST_MNEMONIC_12
import java.io.File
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

// ---------------------------------------------------------------------------
// In-memory fakes — SHARED with WalletSecurityCenterTest (same package, so
// these are the only declarations; FakeCryptoVault pattern from testing/Fakes.kt)
// ---------------------------------------------------------------------------

/** Deterministic AES-GCM vault — same blob contract as KeystoreVault, no Keystore. */
class FakeCryptoVault : CryptoVault {
    private val key =
        SecretKeySpec(
            MessageDigest.getInstance("SHA-256").digest("fl-test-vault-key".toByteArray(Charsets.UTF_8)),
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

/** In-memory WalletRepository matching the CURRENT single-wallet interface. */
class FakeWalletRepository : WalletRepository {
    val accountsFlow = MutableStateFlow<List<WalletAccount>>(emptyList())
    val activeIdFlow = MutableStateFlow<String?>(null)
    val seeds = mutableMapOf<String, String>()
    val importWalletCalls = mutableListOf<Pair<String, String>>()
    val deleteCalls = mutableListOf<String>()
    var nextIndex = 0

    /** When true, reveal/isPhraseReadable behave like the legacy v0.1.0 dead blob. */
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
    ): WalletAccount {
        importWalletCalls += name to mnemonic
        return addAccount(name, mnemonic)
    }

    override suspend fun setActive(id: String) {
        activeIdFlow.value = id
    }

    override suspend fun delete(id: String) {
        deleteCalls += id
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

    override suspend fun isPhraseReadable(id: String): Boolean = unreadable?.not() ?: seeds.containsKey(id)

    override suspend fun refreshBalance(id: String): WalletAccount = accountsFlow.value.first { it.id == id }

    override suspend fun getAccount(id: String): WalletAccount? = accountsFlow.value.firstOrNull { it.id == id }

    private fun addAccount(
        name: String,
        mnemonic: String = TEST_MNEMONIC_12,
    ): WalletAccount {
        val account =
            WalletAccount(
                id = "account-${nextIndex++}",
                name = name.ifBlank { "Autopilot Wallet" },
                address = WalletKeys.importWallet(mnemonic).address,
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

/** In-memory BackupRegistryDao with the same observable semantics as Room. */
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

/** In-memory AutomationStateDao (only clear() is exercised). */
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
 * Robolectric tests for [BackupManager]: create/verify/restore round-trip,
 * wrong-passphrase and tamper rejection, and the never-silently-replace
 * restore guards. The crypto (PBKDF2 210k + AES-GCM + sr25519 derivation)
 * is JVM-only, so these run as plain Robolectric unit tests.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class BackupManagerTest {
    private lateinit var context: Context
    private lateinit var walletRepository: FakeWalletRepository
    private lateinit var registryDao: FakeBackupRegistryDao
    private lateinit var vault: FakeCryptoVault
    private lateinit var backupManager: BackupManager

    private val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        walletRepository = FakeWalletRepository()
        registryDao = FakeBackupRegistryDao()
        vault = FakeCryptoVault()
        backupManager =
            BackupManager(
                context = context,
                walletRepository = walletRepository,
                backupRegistryDao = registryDao,
                cryptoVault = vault,
                ioDispatcher = dispatcher,
            )
    }

    @Test
    fun `create refuses to back up when no wallet exists`() =
        runTest {
            val result = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL")
            assertTrue(result.isFailure)
            assertEquals("No wallet exists — nothing to back up", result.exceptionOrNull()?.message)
        }

    @Test
    fun `backup restore round-trip restores the same wallet`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            assertTrue(
                registryDao.rows.value
                    .single()
                    .verified,
            )
            assertEquals(64, backup.sha256.length)

            // Delete the wallet, then restore from the sealed file.
            walletRepository.delete(
                walletRepository.accountsFlow.value
                    .single()
                    .id,
            )
            assertTrue(walletRepository.accountsFlow.value.isEmpty())

            val body = File(File(context.filesDir, "backups"), backup.fileName).readText()
            val restore = backupManager.restoreFromBackup(body, PASSPHRASE).getOrThrow()
            assertTrue(restore.imported)
            assertFalse(restore.alreadyPresent)
            assertEquals(WalletKeys.importWallet(TEST_MNEMONIC_12).address, restore.address)
            // Initial import + the restore re-import: the LAST call carries
            // the restored phrase.
            assertEquals(2, walletRepository.importWalletCalls.size)
            assertEquals(TEST_MNEMONIC_12, walletRepository.importWalletCalls.last().second)
        }

    @Test
    fun `a wrong passphrase fails instead of restoring garbage`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val body = File(File(context.filesDir, "backups"), backup.fileName).readText()
            val result = backupManager.restoreFromBackup(body, "not-the-passphrase")
            assertTrue(result.isFailure)
            assertEquals(BackupExporter.AUTOPILOT_ERROR_WRONG_PASSPHRASE, result.exceptionOrNull()?.message)
        }

    @Test
    fun `a tampered payload fails`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val file = File(File(context.filesDir, "backups"), backup.fileName)
            val tampered =
                file.readText().lines().joinToString("\n") { line ->
                    if (line.startsWith("payload:")) {
                        // Flip the last base64 char of the ciphertext to a
                        // GUARANTEED-different char — appending 'A' is a no-op
                        // whenever the original already ends in 'A', which
                        // made this test flaky (the untampered restore then
                        // succeeded).
                        val cipher = line.removePrefix("payload:")
                        "payload:" + cipher.dropLast(1) + if (cipher.last() == 'A') 'B' else 'A'
                    } else {
                        line
                    }
                }
            val result = backupManager.restoreFromBackup(tampered, PASSPHRASE)
            assertTrue(result.isFailure)
        }

    @Test
    fun `verifyBackup detects a file that changed on disk`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val file = File(File(context.filesDir, "backups"), backup.fileName)
            file.writeText(file.readText() + "\n")
            assertTrue(backupManager.verifyBackup(backup.fileName, PASSPHRASE).isFailure)
        }

    @Test
    fun `restore refuses when a different wallet exists`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val body = File(File(context.filesDir, "backups"), backup.fileName).readText()
            // Swap the stored wallet for a DIFFERENT one.
            walletRepository.delete(
                walletRepository.accountsFlow.value
                    .single()
                    .id,
            )
            walletRepository.importWallet("Autopilot Wallet", OTHER_MNEMONIC)
            val before = walletRepository.accountsFlow.value.single()

            val result = backupManager.restoreFromBackup(body, PASSPHRASE)
            assertTrue(result.isFailure)
            assertEquals("a different wallet exists; remove it in Security Center first", result.exceptionOrNull()?.message)
            // The existing wallet was NOT replaced.
            assertEquals(
                before.id,
                walletRepository.accountsFlow.value
                    .single()
                    .id,
            )
        }

    @Test
    fun `restore imports when no wallet exists`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val backup = backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val body = File(File(context.filesDir, "backups"), backup.fileName).readText()
            walletRepository.delete(
                walletRepository.accountsFlow.value
                    .single()
                    .id,
            )

            val restore = backupManager.restoreFromBackup(body, PASSPHRASE).getOrThrow()
            assertTrue(restore.imported)
            assertEquals(WalletKeys.importWallet(TEST_MNEMONIC_12).address, restore.address)
            assertEquals(1, walletRepository.walletCount())
        }

    @Test
    fun `same-address restore reports alreadyPresent and writes nothing`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            val before = walletRepository.accountsFlow.value.single()
            val restore = backupManager.restoreFromMnemonic(TEST_MNEMONIC_12).getOrThrow()
            assertFalse(restore.imported)
            assertTrue(restore.alreadyPresent)
            assertTrue(restore.matchedExisting)
            assertEquals(before.address, restore.address)
            // Only the test's own initial import; the restore imported nothing.
            assertEquals(1, walletRepository.importWalletCalls.size)
        }

    @Test
    fun `backupFreshness reflects the latest verified backup`() =
        runTest {
            assertEquals(null, backupManager.backupFreshness())
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow()
            val freshness = backupManager.backupFreshness()
            assertNotNull(freshness)
            assertEquals(0L, freshness!!.ageDays)
        }

    @Test
    fun `prune removes old backup files beyond the keep window`() =
        runTest {
            walletRepository.importWallet("Autopilot Wallet", TEST_MNEMONIC_12)
            repeat(4) { backupManager.createEncryptedBackup(PASSPHRASE, "MANUAL").getOrThrow() }
            val removed = backupManager.prune(keep = 2)
            assertEquals(2, removed)
            val filesDir = (context as android.app.Application).filesDir
            val remaining = File(filesDir, "backups").listFiles()?.size ?: 0
            assertEquals(2, remaining)
        }

    @Test
    fun `restore rejects an invalid BIP39 phrase`() =
        runTest {
            val result = backupManager.restoreFromMnemonic("not a valid phrase at all here")
            assertTrue(result.isFailure)
        }

    companion object {
        private const val PASSPHRASE = "correct horse battery staple"
        private const val OTHER_MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    }
}
