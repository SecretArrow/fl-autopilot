package com.secretarrow.flap.wallet

import android.content.Context
import com.secretarrow.flap.core.data.db.AutomationStateDao
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * Recovery readiness snapshot for the Security Center screen. [risks] lists
 * human-readable, prioritized problems (empty when the wallet is fully
 * recoverable).
 */
data class RecoveryReadiness(
    val walletExists: Boolean,
    val hasVerifiedBackup: Boolean,
    val lastBackupAgeDays: Long?,
    val biometricAvailable: Boolean,
    val phraseWordCount: Int,
    /** Null when unknown (no wallet / check not run); false = unrecoverable phrase. */
    val phraseReadable: Boolean?,
    val risks: List<String>,
)

/** Observable wallet state exposed to the Security Center. */
data class WalletSecurityState(
    val walletPresent: Boolean,
    val walletAddress: String?,
    val backupAgeDays: Long?,
)

/**
 * Facade the Security Center screen uses for everything wallet-safety
 * related: state flows, guarded deletion, backup freshness and the recovery
 * readiness check. All destructive actions go through explicit guards —
 * [deleteWalletWithGuard] refuses to run without a VERIFIED backup and an
 * address match, so an accidental tap can never destroy the only seed. The
 * one exception is a wallet whose phrase is UNREADABLE (legacy v0.1.0
 * encryption bug): it can never be backed up, so deletion is allowed without
 * one — refusing would deadlock the user forever.
 */
@Singleton
class WalletSecurityCenter
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val walletRepository: WalletRepository,
        private val backupManager: BackupManager,
        private val automationStateDao: AutomationStateDao,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) {
        /** Wallet presence, address and verified-backup age, as one observable state. */
        val securityState: Flow<WalletSecurityState> =
            combine(
                walletRepository.activeAccount,
                flow { emit(backupManager.backupFreshness()) },
            ) { account, freshness ->
                WalletSecurityState(
                    walletPresent = account != null,
                    walletAddress = account?.address,
                    backupAgeDays = freshness?.ageDays,
                )
            }

        /**
         * Deletes the permanent wallet AFTER two guards: the caller must confirm
         * the wallet's exact address ([expectedAddress] — accidental deletion
         * guard) and must have a VERIFIED backup ([backupVerified]). The backup
         * guard is waived when the wallet's phrase is unreadable
         * ([phraseUnreadable] — legacy v0.1.0 encryption bug): such a wallet
         * can never be backed up, holds nothing recoverable, and delete +
         * recreate is its ONLY exit, so refusing would deadlock the user
         * forever. On success the wallet is removed via [WalletRepository.delete]
         * and the automation state is cleared ([AutomationStateDao.clear]) so
         * tasks never reference a removed wallet.
         */
        suspend fun deleteWalletWithGuard(
            expectedAddress: String,
            backupVerified: Boolean,
            phraseUnreadable: Boolean = false,
        ): Result<Unit> =
            withContext(ioDispatcher) {
                runCatching {
                    if (!backupVerified && !phraseUnreadable) {
                        error("Refusing to delete: create and verify a backup first")
                    }
                    val account =
                        walletRepository.activeAccount.firstOrNull()
                            ?: error("No wallet exists")
                    if (!account.address.equals(expectedAddress, ignoreCase = true)) {
                        error("Address mismatch: the stored wallet is ${account.address}")
                    }
                    walletRepository.delete(account.id)
                    automationStateDao.clear()
                }
            }

        /**
         * Full recovery readiness check: wallet present, verified backup exists,
         * its age, biometric availability and the phrase word count, plus a
         * prioritized risk list the UI renders as warnings.
         */
        suspend fun recoveryReadiness(): RecoveryReadiness =
            withContext(ioDispatcher) {
                val account = walletRepository.activeAccount.firstOrNull()
                val freshness = backupManager.backupFreshness()
                val biometricAvailable = BiometricGate.canAuthenticate(context)
                val phraseWordCount = account?.mnemonicWordCount ?: 0
                val phraseReadable =
                    account?.let { walletRepository.isPhraseReadable(it.id) }
                val risks = mutableListOf<String>()
                if (account == null) {
                    risks += "No wallet on this device"
                }
                if (phraseReadable == false) {
                    risks +=
                        "Wallet phrase unreadable (legacy encryption bug) — faucet claims, miner " +
                            "purchases and backups cannot work. Delete this wallet and create a new one"
                }
                if (account != null && phraseReadable == true && freshness == null) {
                    risks += "No verified backup — the seed would be lost with this device"
                }
                if (account != null && freshness != null && freshness.ageDays > STALE_BACKUP_DAYS) {
                    risks += "Last verified backup is ${freshness.ageDays} days old"
                }
                if (account != null && phraseWordCount !in setOf(12, 24)) {
                    risks += "Unexpected recovery phrase length ($phraseWordCount words)"
                }
                if (account != null && !BiometricGate.isDeviceSecured(context)) {
                    risks += "Device has no screen lock — anyone holding it can open the app"
                }
                RecoveryReadiness(
                    walletExists = account != null,
                    hasVerifiedBackup = freshness != null,
                    lastBackupAgeDays = freshness?.ageDays,
                    biometricAvailable = biometricAvailable,
                    phraseWordCount = phraseWordCount,
                    phraseReadable = phraseReadable,
                    risks = risks,
                )
            }

        private companion object {
            const val STALE_BACKUP_DAYS = 30L
        }
    }
