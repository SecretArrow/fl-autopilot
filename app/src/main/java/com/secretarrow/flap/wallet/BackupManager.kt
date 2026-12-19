package com.secretarrow.flap.wallet

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.WalletKeys
import com.secretarrow.flap.core.data.db.BackupRegistryDao
import com.secretarrow.flap.core.data.db.BackupRegistryEntity
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.util.BackupExporter
import com.secretarrow.flap.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Directory under [Context.getFilesDir] that holds sealed backup files. */
private const val BACKUP_DIR = "backups"

/**
 * Result of a successful backup creation: the file name inside
 * `filesDir/backups/`, the SHA-256 of the file body (hex) and the seal time.
 */
data class BackupResult(
    val fileName: String,
    val sha256: String,
    val createdAtEpochMs: Long,
)

/**
 * Outcome of a restore attempt. Exactly one of the booleans explains what
 * happened; [address] is always the SS58 address derived from the restored
 * phrase so the UI can show it even when nothing was imported.
 *
 * - [imported] — no wallet existed; the phrase was imported as the new
 *   permanent automation wallet.
 * - [alreadyPresent] / [matchedExisting] — a wallet exists AND the phrase
 *   derives to the same address; nothing was written.
 */
data class RestoreReport(
    val address: String,
    val imported: Boolean,
    val alreadyPresent: Boolean,
    val matchedExisting: Boolean,
)

/** Age snapshot of the most recent VERIFIED backup (null when there is none). */
data class BackupFreshness(
    val fileName: String,
    val createdAtEpochMs: Long,
    val ageDays: Long,
)

/**
 * Sealed, passphrase-protected backups of the ONE permanent automation
 * wallet, plus the restore path used by the Security Center.
 *
 * A backup file (`filesDir/backups/autopilot-backup-<timestamp>.txt`) is a
 * `FLOP-AUTOPILOT-BACKUP-V1` envelope (see [BackupExporter.sealAutopilotBackup]):
 * AES-256-GCM under a PBKDF2-HMAC-SHA256 (210k) key, JSON payload
 * {kind, createdAt, address, phrase}. Every file also carries a device-local
 * Keystore-vault copy of the plaintext so the OWNING device can re-verify it
 * without asking for the passphrase; that copy is meaningless elsewhere.
 *
 * Safety properties:
 * - creation is refused when no wallet exists;
 * - restore NEVER silently replaces a different existing wallet — it reports
 *   the derived address and fails with an explicit "remove it first" error;
 * - a registry row is only marked verified after a decrypt round-trip AND an
 *   address re-derivation succeeded;
 * - the recovery phrase is never logged and never leaves [ioDispatcher]
 *   memory except inside the sealed envelope.
 */
@Singleton
class BackupManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val walletRepository: WalletRepository,
        private val backupRegistryDao: BackupRegistryDao,
        private val cryptoVault: CryptoVault,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) {
        /**
         * Derives the active wallet's phrase via [WalletRepository.revealMnemonic],
         * seals it into a `FLOP-AUTOPILOT-BACKUP-V1` file under
         * `filesDir/backups/` (0600 best-effort), computes the SHA-256 of the
         * file, records a [BackupRegistryEntity] (verified only after a
         * decrypt round-trip) and returns file name + hash.
         */
        suspend fun createEncryptedBackup(
            passphrase: String,
            kind: String,
        ): Result<BackupResult> =
            withContext(ioDispatcher) {
                runCatching {
                    val account =
                        walletRepository.activeAccount.first()
                            ?: error(NO_WALLET_MESSAGE)
                    val phrase = walletRepository.revealMnemonic(account.id)
                    val createdAt = System.currentTimeMillis()
                    val document =
                        BackupExporter.AutopilotBackupDocument(
                            kind = kind,
                            createdAtEpochMs = createdAt,
                            address = account.address,
                            phrase = phrase,
                        )
                    val body = BackupExporter.sealAutopilotBackup(document, passphrase.toCharArray(), cryptoVault)
                    val dir = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
                    val fileName = "autopilot-backup-$createdAt.txt"
                    val file = File(dir, fileName)
                    file.writeText(body)
                    // 0600 best-effort: not supported below API 21 or on some
                    // filesystems; failure never blocks the backup itself.
                    runCatching {
                        file.setReadable(false, false)
                        file.setReadable(true, true)
                        file.setWritable(false, false)
                        file.setWritable(true, true)
                    }
                    val sha256 = sha256Hex(body)
                    // A backup only counts as verified when it actually opens
                    // again: decrypt round-trip + BIP39 + address re-derivation.
                    val verified =
                        runCatching { verifyBody(body, passphrase, expectedAddress = account.address) }.getOrDefault(false)
                    backupRegistryDao.insert(
                        BackupRegistryEntity(
                            createdAtEpochMs = createdAt,
                            kind = kind,
                            fileName = fileName,
                            sha256 = sha256,
                            verified = verified,
                        ),
                    )
                    BackupResult(fileName = fileName, sha256 = sha256, createdAtEpochMs = createdAt)
                }
            }

        /**
         * Verifies a stored backup file end-to-end. For FULL backups of the
         * current wallet (file hash matches the registry row and the wallet
         * still exists) the decrypted phrase must re-derive the CURRENT wallet
         * address; otherwise (generic restore-file verification) the envelope
         * must open and the phrase must be valid BIP39. An optional
         * [passphrase] uses the PBKDF2 lane; when it is null the device-local
         * vault lane is tried.
         */
        suspend fun verifyBackup(
            fileName: String,
            passphrase: String? = null,
        ): Result<Boolean> =
            withContext(ioDispatcher) {
                runCatching {
                    val file = backupFile(fileName)
                    require(file.isFile) { "Backup file not found: $fileName" }
                    val body = file.readText()
                    val entry = backupRegistryDao.observeAll().first().firstOrNull { it.fileName == fileName }
                    if (entry != null && entry.sha256 != sha256Hex(body)) {
                        error("Backup file changed on disk since it was recorded (hash mismatch)")
                    }
                    val account = walletRepository.activeAccount.first()
                    when {
                        passphrase != null -> verifyBody(body, passphrase, account?.address)
                        else -> {
                            val document =
                                BackupExporter.openAutopilotBackupVault(body, cryptoVault)
                                    ?: error("This backup has no device-local vault copy; pass the passphrase to verify it")
                            verifyDocument(document, account?.address)
                        }
                    }
                }
            }

        /**
         * [android.net.Uri] a share intent can hand to another app. The provider
         * authority is `<applicationId>.fileprovider`; `res/xml/file_paths.xml`
         * exposes `files/backups/` for exactly these files.
         */
        fun shareFileUri(fileName: String): Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", backupFile(fileName))

        /**
         * Restores from a raw `FLOP-AUTOPILOT-BACKUP-V1` file body: parse the
         * envelope, decrypt with [passphrase], verify BIP39, derive the address
         * (reported in the result), then either import (no wallet exists), report
         * "already present" (same address) or fail (a DIFFERENT wallet exists).
         * Never silently replaces.
         */
        suspend fun restoreFromBackup(
            raw: String,
            passphrase: String,
        ): Result<RestoreReport> =
            withContext(ioDispatcher) {
                runCatching {
                    val document =
                        try {
                            BackupExporter.openAutopilotBackup(raw, passphrase.toCharArray())
                        } catch (e: IllegalArgumentException) {
                            error(e.message ?: BackupExporter.AUTOPILOT_ERROR_WRONG_PASSPHRASE)
                        }
                    restorePhrase(document.phrase)
                }
            }

        /** Same guards as [restoreFromBackup], from a raw 12/24-word phrase. */
        suspend fun restoreFromMnemonic(mnemonic: String): Result<RestoreReport> =
            withContext(ioDispatcher) {
                runCatching { restorePhrase(mnemonic) }
            }

        /** All registry rows, newest first (observable). */
        suspend fun backups(): Flow<List<BackupRegistryEntity>> = backupRegistryDao.observeAll()

        /** Age snapshot of the newest VERIFIED backup whose file still exists; null when there is none. */
        suspend fun backupFreshness(): BackupFreshness? {
            val latest =
                backupRegistryDao
                    .observeAll()
                    .first()
                    .filter { it.verified && backupFile(it.fileName).isFile }
                    .maxByOrNull { it.createdAtEpochMs } ?: return null
            val now = System.currentTimeMillis()
            return BackupFreshness(
                fileName = latest.fileName,
                createdAtEpochMs = latest.createdAtEpochMs,
                ageDays = TimeUnit.MILLISECONDS.toDays(now - latest.createdAtEpochMs).coerceAtLeast(0),
            )
        }

        /**
         * Deletes the backup FILES beyond the newest [keep] registry rows and
         * returns how many files were removed. The registry itself is append-only
         * ([BackupRegistryDao] has no delete), so rows of removed files stay as
         * history; every reader in this class ([backupFreshness], [verifyBackup])
         * already ignores entries whose file is gone.
         */
        suspend fun prune(keep: Int = 10): Int =
            withContext(ioDispatcher) {
                val entries = backupRegistryDao.observeAll().first().sortedByDescending { it.createdAtEpochMs }
                val survivors = entries.take(keep.coerceAtLeast(1)).map { it.fileName }.toSet()
                val dir = File(context.filesDir, BACKUP_DIR)
                entries.filter { it.fileName !in survivors }.count { entry -> File(dir, entry.fileName).delete() }
            }

        // -------------------------------------------------------------------
        // Internals
        // -------------------------------------------------------------------

        private fun backupFile(fileName: String): File {
            val safe = File(fileName).name // refuse path traversal
            return File(File(context.filesDir, BACKUP_DIR), safe)
        }

        /**
         * Full verification of one backup body: decrypt round-trip plus
         * [verifyDocument] (valid BIP39 and, when [expectedAddress] is given — a
         * FULL backup of that wallet — the phrase must re-derive exactly that
         * address). A null [expectedAddress] means generic restore-file
         * verification: envelope opens + valid BIP39 is enough.
         */
        private fun verifyBody(
            body: String,
            passphrase: String,
            expectedAddress: String?,
        ): Boolean = verifyDocument(BackupExporter.openAutopilotBackup(body, passphrase.toCharArray()), expectedAddress)

        /** BIP39 + (optional) address re-derivation check over an open document. */
        private fun verifyDocument(
            document: BackupExporter.AutopilotBackupDocument,
            expectedAddress: String?,
        ): Boolean {
            if (!WalletKeys.verifyMnemonic(document.phrase)) return false
            if (expectedAddress == null) return true
            return runCatching { WalletKeys.importWallet(document.phrase).address == expectedAddress }.getOrDefault(false)
        }

        /**
         * Shared restore decision table. Runs on [ioDispatcher] (callers wrap).
         */
        private suspend fun restorePhrase(phrase: String): RestoreReport {
            if (!WalletKeys.verifyMnemonic(phrase)) error("Invalid recovery phrase")
            val derived = WalletKeys.importWallet(phrase).address
            val existing = walletRepository.activeAccount.first()
            if (existing == null) {
                walletRepository.importWallet("Autopilot Wallet", phrase)
                return RestoreReport(address = derived, imported = true, alreadyPresent = false, matchedExisting = false)
            }
            if (derived == existing.address) {
                return RestoreReport(address = derived, imported = false, alreadyPresent = true, matchedExisting = true)
            }
            error("a different wallet exists; remove it in Security Center first")
        }

        private fun sha256Hex(body: String): String = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private companion object {
            const val NO_WALLET_MESSAGE = "No wallet exists — nothing to back up"
        }
    }
