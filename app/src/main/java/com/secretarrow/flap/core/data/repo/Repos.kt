package com.secretarrow.flap.core.data.repo

import com.secretarrow.flap.core.data.model.WalletAccount
import kotlinx.coroutines.flow.Flow

/**
 * Wallet management. Seed phrases and per-account DID secrets are encrypted at
 * rest via CryptoVault (Android Keystore) — never in plain DataStore, never logged.
 */
interface WalletRepository {
    val accounts: Flow<List<WalletAccount>>
    val activeAccount: Flow<WalletAccount?>

    /** Creates THE one permanent wallet (fails if one already exists). */
    suspend fun createWallet(
        name: String,
        words: Int,
    ): WalletAccount

    suspend fun importWallet(
        name: String,
        mnemonic: String,
    ): WalletAccount

    suspend fun setActive(id: String)

    suspend fun delete(id: String)

    suspend fun rename(
        id: String,
        name: String,
    )

    /** Number of stored wallets (0 or 1 — the app enforces exactly one permanent wallet). */
    suspend fun walletCount(): Int

    suspend fun revealMnemonic(id: String): String

    suspend fun refreshBalance(id: String): WalletAccount

    suspend fun getAccount(id: String): WalletAccount?
}

/** Activity event kinds recorded in the Room log. */
object ActivityKinds {
    const val BALANCE_CHANGED = "BALANCE_CHANGED"
    const val NONCE_CHANGED = "NONCE_CHANGED"
    const val FAUCET_CLAIM = "FAUCET_CLAIM"
    const val TASK_DONE = "TASK_DONE"
    const val WALLET_CREATED = "WALLET_CREATED"
    const val WALLET_IMPORTED = "WALLET_IMPORTED"
}

/**
 * Faucet v2: signed agent claims with typed outcomes, reconciliation of
 * ambiguous attempts, cooldown/eligibility tracking and pool monitoring.
 */
interface FaucetRepository {
    /** Last cached status snapshot (null until the first refresh). */
    val status: kotlinx.coroutines.flow.StateFlow<com.secretarrow.flap.core.data.model.FaucetStatusSnapshot?>

    suspend fun refreshStatus(): com.secretarrow.flap.core.data.model.FaucetStatusSnapshot

    /** Local, honest eligibility estimate for one wallet. */
    suspend fun claimEligibility(accountId: String): com.secretarrow.flap.core.data.model.ClaimEligibility

    /**
     * Full claim pipeline for one wallet: chain check → eligibility → sign →
     * POST → persist record + wallet state → schedule follow-up. The caller is
     * the UI (explicit user action) or the background worker (opt-in auto-claim).
     */
    suspend fun claim(
        accountId: String,
        autoTriggered: Boolean = false,
    ): com.secretarrow.flap.core.data.model.ClaimRecord

    /** Claim history of one wallet (newest first). */
    fun claimsFor(accountId: String): Flow<List<com.secretarrow.flap.core.data.model.ClaimRecord>>

    /** Recent claims across all wallets (newest first, bounded). */
    fun recentClaims(): Flow<List<com.secretarrow.flap.core.data.model.ClaimRecord>>

    /** Reconciles Unknown-outcome attempts by repeating the same nonce+signature. */
    suspend fun reconcile(): Int
}

/** Schedules one-shot faucet follow-ups (retry / readiness) — implemented in work/. */
interface FaucetRetryScheduler {
    /** Schedules a ready-check at [atEpochMs] (no-op when null or in the past). */
    fun scheduleReadyCheck(atEpochMs: Long?)

    /**
     * Schedules one one-shot reconciliation pass after [delayMs] (repeats the
     * SAME nonce+signature for still-Unknown claims). Default no-op so test
     * doubles only need to record what they care about.
     */
    fun scheduleReconcileCheck(delayMs: Long) {}
}

/** User settings. */
interface SettingsRepository {
    val settings: Flow<com.secretarrow.flap.core.data.model.AppSettings>

    suspend fun update(transform: (com.secretarrow.flap.core.data.model.AppSettings) -> com.secretarrow.flap.core.data.model.AppSettings)
}
