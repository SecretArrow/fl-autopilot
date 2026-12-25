package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.core.data.db.BackupRegistryEntity
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.wallet.BackupFreshness
import com.secretarrow.flap.wallet.BackupManager
import com.secretarrow.flap.wallet.BackupResult
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Wallet onboarding + management screen state. */
data class WalletUiState(
    val loading: Boolean = true,
    /** Null while the initial walletCount check is in flight. */
    val hasWallet: Boolean? = null,
    val wallet: WalletAccount? = null,
    /**
     * Null while the readability check is in flight; false = the stored
     * phrase cannot be decrypted (legacy v0.1.0 encryption bug) — the main
     * view renders the permanent guidance banner and signing will fail.
     */
    val phraseReadable: Boolean? = null,
    // --- create / import ---
    val busy: Boolean = false,
    /** The freshly generated recovery phrase after a successful create. */
    val freshMnemonic: String? = null,
    // --- reveal / rename / delete ---
    val revealedMnemonic: String? = null,
    val deleteConfirmText: String = "",
    // --- backup ---
    val backups: List<BackupRegistryEntity> = emptyList(),
    val backupFreshness: BackupFreshness? = null,
    /** True while a one-shot on-chain balance refresh is in flight. */
    val refreshingBalance: Boolean = false,
    // --- feedback ---
    val message: String? = null,
    val messageSeverity: UiSeverity = UiSeverity.Info,
)

/** Severity of the inline feedback banner. */
enum class UiSeverity { Success, Info, Warning, Error }

/**
 * Wallet ViewModel: onboarding (create/import), summary, reveal phrase,
 * rename, encrypted backups, and the typed-confirmation danger zone.
 */
@HiltViewModel
class WalletViewModel
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val backupManager: BackupManager,
    ) : ViewModel() {
        private val hasWallet = MutableStateFlow<Boolean?>(null)
        private val phraseReadable = MutableStateFlow<Boolean?>(null)
        private val busy = MutableStateFlow(false)
        private val freshMnemonic = MutableStateFlow<String?>(null)
        private val revealedMnemonic = MutableStateFlow<String?>(null)
        private val message = MutableStateFlow<Pair<String, UiSeverity>?>(null)

        private val backups = MutableStateFlow<List<BackupRegistryEntity>>(emptyList())
        private val freshness = MutableStateFlow<BackupFreshness?>(null)
        private val refreshingBalance = MutableStateFlow(false)

        private data class Pane(
            val busy: Boolean,
            val phraseReadable: Boolean?,
            val freshMnemonic: String?,
            val revealedMnemonic: String?,
            val message: Pair<String, UiSeverity>?,
            val backups: List<BackupRegistryEntity>,
            val freshness: BackupFreshness?,
        )

        private val pane: StateFlow<Pane> =
            combine(
                busy,
                phraseReadable,
                freshMnemonic,
                revealedMnemonic,
                combine(message, backups, freshness) { msg, b, f -> Triple(msg, b, f) },
            ) { busy, readable, fresh, revealed, (msg, backupList, freshnessValue) ->
                Pane(busy, readable, fresh, revealed, msg, backupList, freshnessValue)
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                Pane(false, null, null, null, null, emptyList(), null),
            )

        val uiState: StateFlow<WalletUiState> =
            combine(hasWallet, walletRepository.activeAccount, pane, refreshingBalance) { has, wallet, pane, refreshing ->
                WalletUiState(
                    loading = false,
                    hasWallet = has,
                    wallet = wallet,
                    phraseReadable = pane.phraseReadable,
                    busy = pane.busy,
                    freshMnemonic = pane.freshMnemonic,
                    revealedMnemonic = pane.revealedMnemonic,
                    message = pane.message?.first,
                    messageSeverity = pane.message?.second ?: UiSeverity.Info,
                    backups = pane.backups,
                    backupFreshness = pane.freshness,
                    refreshingBalance = refreshing,
                )
            }.catch { e ->
                emit(
                    WalletUiState(
                        loading = false,
                        message = "Failed to load wallet: ${e.message ?: e.javaClass.simpleName}",
                        messageSeverity = UiSeverity.Error,
                    ),
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WalletUiState())

        init {
            viewModelScope.launch {
                hasWallet.value = walletRepository.walletCount() > 0
                refreshPhraseReadability()
                refreshBackupInfo()
            }
        }

        /**
         * Decrypts the active wallet's stored blob once to learn whether the
         * phrase is readable at all — false marks the legacy-wallet banner.
         */
        private suspend fun refreshPhraseReadability() {
            val wallet =
                walletRepository.activeAccount.firstOrNull() ?: run {
                    phraseReadable.value = null
                    return
                }
            phraseReadable.value = walletRepository.isPhraseReadable(wallet.id)
        }

        /** Creates THE one permanent wallet and shows the phrase once. */
        fun createWallet(
            name: String,
            words: Int,
        ) {
            if (busy.value) return
            busy.value = true
            viewModelScope.launch {
                try {
                    val mnemonic = walletRepository.createWalletWithPhrase(name, words)
                    hasWallet.value = true
                    phraseReadable.value = true
                    freshMnemonic.value = mnemonic
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Wallet creation failed") to UiSeverity.Error
                } finally {
                    busy.value = false
                }
            }
        }

        /** Imports a wallet from an existing mnemonic. */
        fun importWallet(
            name: String,
            mnemonic: String,
        ) {
            if (busy.value) return
            busy.value = true
            viewModelScope.launch {
                try {
                    walletRepository.importWallet(name, mnemonic)
                    hasWallet.value = true
                    phraseReadable.value = true
                    message.value = "Wallet imported" to UiSeverity.Success
                } catch (e: com.secretarrow.flap.core.FlCoreException) {
                    message.value = (e.message ?: "Import failed") to UiSeverity.Error
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Import failed") to UiSeverity.Error
                } finally {
                    busy.value = false
                }
            }
        }

        /** Loads the plaintext phrase for the hold-to-reveal card. */
        fun revealMnemonic() {
            val wallet = uiState.value.wallet ?: return
            viewModelScope.launch {
                try {
                    revealedMnemonic.value = walletRepository.revealMnemonic(wallet.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Reveal failed") to UiSeverity.Error
                }
            }
        }

        /** Drops the plaintext from memory when the reveal card hides. */
        fun onRevealHidden() {
            revealedMnemonic.value = null
        }

        /** Dismisses the create-success phrase screen. */
        fun dismissFreshPhrase() {
            freshMnemonic.value = null
        }

        /** Renames the wallet. */
        fun rename(name: String) {
            val wallet = uiState.value.wallet ?: return
            viewModelScope.launch {
                try {
                    walletRepository.rename(wallet.id, name)
                    message.value = "Wallet renamed" to UiSeverity.Success
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Rename failed") to UiSeverity.Error
                }
            }
        }

        /** Deletes the wallet after the typed "DELETE" confirmation. */
        fun deleteWallet() {
            val wallet = uiState.value.wallet ?: return
            busy.value = true
            viewModelScope.launch {
                try {
                    walletRepository.delete(wallet.id)
                    hasWallet.value = false
                    phraseReadable.value = null
                    freshMnemonic.value = null
                    revealedMnemonic.value = null
                    message.value = "Wallet deleted" to UiSeverity.Warning
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Delete failed") to UiSeverity.Error
                } finally {
                    busy.value = false
                }
            }
        }

        /** Creates a passphrase-encrypted backup of the active wallet. */
        fun createBackup(passphrase: String) {
            if (busy.value) return
            busy.value = true
            viewModelScope.launch {
                try {
                    val result: BackupResult =
                        backupManager.createEncryptedBackup(passphrase, kind = "MANUAL").getOrElse { e ->
                            message.value = (e.message ?: "Backup failed") to UiSeverity.Error
                            return@launch
                        }
                    message.value = "Backup sealed: ${result.fileName}" to UiSeverity.Success
                    refreshBackupInfo()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Backup failed") to UiSeverity.Error
                } finally {
                    busy.value = false
                }
            }
        }

        /** Prunes old backup files, keeping the newest [keep]. */
        fun pruneBackups(keep: Int = 10) {
            viewModelScope.launch {
                try {
                    val removed = backupManager.prune(keep)
                    message.value = "Removed $removed old backup file(s)" to UiSeverity.Info
                    refreshBackupInfo()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = (e.message ?: "Prune failed") to UiSeverity.Error
                }
            }
        }

        /**
         * One-shot on-chain balance refresh of the active wallet — the same
         * repository call the Dashboard's refresh uses. Driven by the balance
         * card's refresh button and the 30 s visibility cadence; failures go
         * to the inline banner, successes show up as fresh numbers.
         */
        fun refreshBalance() {
            val wallet = uiState.value.wallet ?: return
            if (refreshingBalance.value) return
            refreshingBalance.value = true
            viewModelScope.launch {
                try {
                    walletRepository.refreshBalance(wallet.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = "Balance refresh failed: ${e.message ?: e.javaClass.simpleName}" to UiSeverity.Error
                } finally {
                    refreshingBalance.value = false
                }
            }
        }

        /** Clears the inline message. */
        fun consumeMessage() {
            message.value = null
        }

        private suspend fun refreshBackupInfo() {
            runCatching {
                backupManager.backups().collect { list ->
                    backups.value = list
                    freshness.value = backupManager.backupFreshness()
                }
            }
        }

        /**
         * Creates the wallet and returns its recovery phrase: the repository
         * generates the phrase internally, so the VM asks the vault for it
         * via revealMnemonic right after creation — the only moment the
         * phrase is shown unprompted (onboarding).
         */
        private suspend fun WalletRepository.createWalletWithPhrase(
            name: String,
            words: Int,
        ): String {
            val account = createWallet(name, words)
            return revealMnemonic(account.id)
        }
    }
