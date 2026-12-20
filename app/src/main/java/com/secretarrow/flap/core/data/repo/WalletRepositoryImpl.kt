package com.secretarrow.flap.core.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import com.secretarrow.flap.core.FlCoreBridge
import com.secretarrow.flap.core.FlCoreException
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.LegacyVaultBlobException
import com.secretarrow.flap.core.crypto.WalletKeys
import com.secretarrow.flap.core.data.db.ActivityEventDao
import com.secretarrow.flap.core.data.db.ActivityEventEntity
import com.secretarrow.flap.core.data.db.FlDatabase
import com.secretarrow.flap.core.data.db.WalletAccountEntity
import com.secretarrow.flap.core.data.db.WalletDao
import com.secretarrow.flap.core.data.db.WalletSecretEntity
import com.secretarrow.flap.core.data.model.AccountBalance
import com.secretarrow.flap.core.data.model.FaucetClaimState
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.di.IoDispatcher
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

private val WHITESPACE = Regex("\\s+")

/**
 * Room-backed [WalletRepository] enforcing EXACTLY ONE permanent wallet
 * ([WalletRepository.MAX_WALLETS] == 1): create/import fail while a wallet
 * exists, so the automation wallet can never be silently replaced. Storage layout:
 * - `wallet_account` rows hold identity, display order and the cached balance
 *   and faucet claim state, so updating one wallet is one row update — never
 *   a whole-list rewrite;
 * - `wallet_secret` rows hold the vault-encrypted seed blob plus the optional
 *   vault-encrypted DID blob, created together with the account in one Room
 *   transaction (`insertWalletWithSecret`);
 * - DataStore keeps ONLY the active account id ([KEY_ACTIVE_ID]); when that id
 *   is missing (or stale after a delete) the active wallet falls back to the
 *   first account.
 *
 * Heavy crypto (BIP39 derivation,
 * sr25519 point math) and the vault (Android Keystore) run on the injected
 * [IoDispatcher] — never on the caller's (Main) dispatcher. No Android UI
 * dependencies: the Room database, vault, bridge and DataStore are injectable,
 * so the class is fully unit-testable with fakes.
 */
@Singleton
class WalletRepositoryImpl
    @Inject
    constructor(
        private val walletDao: WalletDao,
        private val bridge: FlCoreBridge,
        private val vault: CryptoVault,
        private val dataStore: DataStore<Preferences>,
        private val activityDao: ActivityEventDao,
        private val db: FlDatabase,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : WalletRepository {
        override val accounts: Flow<List<WalletAccount>> =
            walletDao.observeAll().map { rows -> rows.map { it.toModel() } }

        override val activeAccount: Flow<WalletAccount?> =
            combine(accounts, dataStore.data) { list, prefs ->
                val activeId = prefs[KEY_ACTIVE_ID]
                list.firstOrNull { it.id == activeId } ?: list.firstOrNull()
            }

        override suspend fun createWallet(
            name: String,
            words: Int,
        ): WalletAccount {
            // Single permanent wallet: creation is refused while one exists.
            // Replacement is only possible through an explicit, confirmed
            // delete in the Security Center (which demands a fresh backup).
            if (walletDao.count() > 0) {
                throw FlCoreException(
                    "A wallet already exists. FLOP AutoPilot keeps exactly one permanent wallet — " +
                        "export a backup and remove it in Security Center before creating another.",
                )
            }
            val mnemonic = bridge.generateMnemonic(words)
            val account = storeAccount(name, mnemonic, words)
            setActive(account.id)
            activityDao.insert(
                walletEvent(account.id, account.address, ActivityKinds.WALLET_CREATED, "Wallet created in the app"),
            )
            return account
        }

        override suspend fun importWallet(
            name: String,
            mnemonic: String,
        ): WalletAccount {
            if (walletDao.count() > 0) {
                throw FlCoreException(
                    "A wallet already exists. FLOP AutoPilot keeps exactly one permanent wallet — " +
                        "export a backup and remove it in Security Center before importing another.",
                )
            }
            if (!bridge.verifyMnemonic(mnemonic)) throw FlCoreException("Invalid recovery phrase")
            val account = storeAccount(name, mnemonic, countWords(mnemonic))
            setActive(account.id)
            activityDao.insert(
                walletEvent(account.id, account.address, ActivityKinds.WALLET_IMPORTED, "Recovery phrase imported"),
            )
            return account
        }

        override suspend fun setActive(id: String) {
            dataStore.edit { prefs -> prefs[KEY_ACTIVE_ID] = id }
        }

        override suspend fun rename(
            id: String,
            name: String,
        ) {
            val trimmed = name.trim()
            if (trimmed.isNotEmpty()) walletDao.rename(id, trimmed)
        }

        override suspend fun walletCount(): Int = walletDao.count()

        override suspend fun delete(id: String) {
            // One atomic Room transaction: the account row, its secret, the
            // activity log AND the faucet claim history disappear together, so
            // a crash can never leave ghost claim rows or an orphaned secret.
            db.withTransaction {
                walletDao.delete(id)
                walletDao.deleteSecret(id)
                activityDao.clearForAccount(id)
                db.faucetClaimDao().deleteForAccount(id)
            }
            // DataStore is a separate store and cannot join the Room
            // transaction; the active-id cleanup happens right after.
            if (dataStore.data.first()[KEY_ACTIVE_ID] == id) {
                dataStore.edit { prefs -> prefs.remove(KEY_ACTIVE_ID) }
            }
        }

        override suspend fun revealMnemonic(id: String): String =
            withContext(ioDispatcher) {
                val secret =
                    walletDao.getSecret(id)
                        ?: throw FlCoreException("No recovery phrase stored for this account")
                try {
                    String(vault.decrypt(secret.seedBlob), Charsets.UTF_8)
                } catch (e: LegacyVaultBlobException) {
                    // Dead v0.1.0 blob: surface the actionable guidance, never
                    // the raw crypto error (the historical "IV required when
                    // decrypting" dialog).
                    throw FlCoreException(e.message ?: LEGACY_WALLET_GUIDANCE)
                } catch (e: Exception) {
                    throw FlCoreException(
                        "The recovery phrase could not be decrypted (${e.javaClass.simpleName}). " +
                            "If this device was restored from a backup or its screen lock was removed, " +
                            "the encryption key may have been reset. If a verified backup exists, " +
                            "restore it; otherwise delete this wallet and create or import a new one.",
                        e,
                    )
                }
            }

        /**
         * Checks the seed blob by actually decrypting it: legacy v0.1.0 blobs
         * that still open are upgraded in place to the current v2 format (so
         * the legacy path is never taken again), and everything that fails to
         * open reports the wallet as unreadable — the UI shows the legacy
         * guidance banner and the Security Center allows guarded deletion
         * without a backup (nothing recoverable to back up).
         */
        override suspend fun isPhraseReadable(id: String): Boolean =
            withContext(ioDispatcher) {
                val secret = walletDao.getSecret(id) ?: return@withContext false
                val plain =
                    try {
                        vault.decrypt(secret.seedBlob)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@withContext false
                    }
                if (vault.isLegacyBlob(secret.seedBlob)) {
                    runCatching { walletDao.updateSeedBlob(id, vault.encrypt(plain)) }
                }
                true
            }

        override suspend fun refreshBalance(id: String): WalletAccount {
            val current = walletDao.get(id) ?: throw FlCoreException("Account not found")
            val balance = bridge.balance(current.address)
            walletDao.updateBalance(
                id = id,
                freeFlop = balance.freeFlop,
                reservedFlop = balance.reservedFlop,
                nonce = balance.nonce,
                updatedAt = System.currentTimeMillis(),
            )
            val previous = current.toModel()
            recordBalanceActivity(id, previous, balance)
            return previous.copy(balance = balance)
        }

        override suspend fun getAccount(id: String): WalletAccount? = walletDao.get(id)?.toModel()

        /**
         * Records balance / nonce changes into the Room activity log so the
         * participation statistics and the activity panel work offline. The
         * baseline is the balance cached before this refresh, so the first
         * observed change is logged too.
         */
        private suspend fun recordBalanceActivity(
            id: String,
            previous: WalletAccount,
            balance: AccountBalance,
        ) {
            // The first observed balance (baseline == null) establishes the
            // baseline silently; only *changes* afterwards are logged.
            val baseline = previous.balance ?: return
            val freeChanged = baseline.freeFlop != balance.freeFlop
            val nonceChanged = baseline.nonce != balance.nonce
            if (!freeChanged && !nonceChanged) return
            val detail =
                buildString {
                    if (freeChanged) append("Balance changed: ${baseline.freeFlop} → ${balance.freeFlop} FLOP. ")
                    if (nonceChanged) append("Nonce changed: ${baseline.nonce} → ${balance.nonce} (new on-chain activity).")
                }.trim()
            activityDao.insert(
                ActivityEventEntity(
                    accountId = id,
                    address = balance.address,
                    kind =
                        if (nonceChanged) {
                            ActivityKinds.NONCE_CHANGED
                        } else {
                            ActivityKinds.BALANCE_CHANGED
                        },
                    detail = detail,
                    freeFlop = balance.freeFlop,
                    nonce = balance.nonce,
                    occurredAt = System.currentTimeMillis(),
                ),
            )
        }

        /**
         * Persists one new wallet account plus its vault-encrypted seed in a
         * single Room transaction and returns the stored model. The address
         * pre-check keeps the duplicate error typed (`wallet_account.address`
         * is UNIQUE in the schema as the hard guarantee). The body runs on
         * [ioDispatcher]: address derivation (sr25519 point math + PBKDF2) and
         * Keystore wrapping are seconds-scale at batch size, never Main-safe.
         */
        private suspend fun storeAccount(
            name: String,
            mnemonic: String,
            wordCount: Int,
        ): WalletAccount =
            withContext(ioDispatcher) {
                val address = bridge.importWallet(mnemonic)
                if (walletDao.getByAddress(address) != null) {
                    throw FlCoreException("This wallet is already on this device")
                }
                // The pure-Kotlin core derives the sr25519 public key locally, so
                // the row stores the real key; a phrase the local derivation cannot
                // read still yields a usable wallet with an empty key.
                val publicKeyHex =
                    runCatching { WalletKeys.importWallet(mnemonic).publicKeyHex }.getOrDefault("")
                val id = UUID.randomUUID().toString()
                val entity =
                    WalletAccountEntity(
                        id = id,
                        name = name.trim().ifBlank { "Account ${walletDao.count() + 1}" },
                        address = address,
                        publicKeyHex = publicKeyHex,
                        mnemonicWordCount = wordCount,
                        createdAt = System.currentTimeMillis(),
                        orderIndex = walletDao.nextOrderIndex(),
                    )
                val secret =
                    WalletSecretEntity(
                        accountId = id,
                        seedBlob = vault.encrypt(mnemonic.toByteArray(Charsets.UTF_8)),
                    )
                walletDao.insertWalletWithSecret(entity, secret)
                entity.toModel()
            }

        companion object {
            private val KEY_ACTIVE_ID = stringPreferencesKey("wallet_active_id")

            /** Guidance shown when a wallet's phrase is unrecoverable. */
            internal const val LEGACY_WALLET_GUIDANCE =
                "This wallet's recovery phrase cannot be decrypted: it was stored by an obsolete app " +
                    "build (v0.1.0) whose encryption format is irrecoverably incomplete. Your on-chain " +
                    "funds are NOT affected, but signing and backups are impossible with this wallet. " +
                    "Delete it in the Danger zone below, then create or import a new wallet."
        }
    }

// ---------------------------------------------------------------------------
// File-private Room ⇄ domain mapping helpers
// ---------------------------------------------------------------------------

/** Room row → domain model; balance and claim state map only when present. */
private fun WalletAccountEntity.toModel(): WalletAccount =
    WalletAccount(
        id = id,
        name = name,
        address = address,
        publicKeyHex = publicKeyHex,
        createdAt = createdAt,
        balance = balanceOrNull(),
        orderIndex = orderIndex,
        mnemonicWordCount = mnemonicWordCount,
        claimState = claimStateJson?.let(::decodeClaimState),
    )

/** Balance columns map to [AccountBalance] only when all of them are cached. */
private fun WalletAccountEntity.balanceOrNull(): AccountBalance? {
    val free = balanceFreeFlop ?: return null
    val reserved = balanceReservedFlop ?: return null
    val nonce = balanceNonce ?: return null
    return AccountBalance(address = address, freeFlop = free, reservedFlop = reserved, nonce = nonce)
}

private fun decodeClaimState(raw: String): FaucetClaimState? = runCatching { json.decodeFromString<FaucetClaimState>(raw) }.getOrNull()

private fun countWords(mnemonic: String): Int = mnemonic.trim().split(WHITESPACE).size

private fun walletEvent(
    accountId: String,
    address: String,
    kind: String,
    detail: String,
): ActivityEventEntity =
    ActivityEventEntity(
        accountId = accountId,
        address = address,
        kind = kind,
        detail = detail,
        freeFlop = null,
        nonce = null,
        occurredAt = System.currentTimeMillis(),
    )
