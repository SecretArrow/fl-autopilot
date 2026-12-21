package com.secretarrow.flap.core.data.model

import kotlinx.serialization.Serializable

/** Core/chain metadata reported by the Rust core. */
@Serializable
data class CoreVersion(
    val version: String,
    val network: String,
    val chain: String,
    val ss58Format: Int,
    val tokenSymbol: String,
    val tokenDecimals: Int,
)

/** On-chain balance of one address (decimal strings to avoid float loss). */
@Serializable
data class AccountBalance(
    val address: String,
    val freeFlop: String,
    val reservedFlop: String,
    val nonce: Long,
)

// ---------------------------------------------------------------------------
// Faucet v2 — signed agent claims (official @flop-labs/sdk contract)
// ---------------------------------------------------------------------------

/** Classified outcome of a signed agent-claim attempt. */
@Serializable
enum class ClaimOutcomeKind {
    /** 2xx with a well-formed success payload (still verify on-chain later). */
    Granted,

    /** Definitive refusal or a client-side validation failure. */
    Refused,

    /** Ambiguous (timeout / 5xx without a definitive reason): reconcile the
     * SAME address+nonce+signature, never a fresh nonce. */
    Unknown,

    /** Captcha-gated pool: the official web faucet must complete this flow. */
    RequiresWeb,
}

/** One rolling faucet pool (starter / refill / chat starter). */
@Serializable
data class FaucetPoolSnapshot(
    val limitFlop: Long,
    val usedFlop: Long,
    val remainingFlop: Long,
    val nextFreeAtEpochMs: Long? = null,
)

/** Per-client (IP) limits advertised by the faucet. */
@Serializable
data class FaucetPerClientSnapshot(
    val ipGrantsPerDay: Int,
    val ipRangeGrantsPerDay: Int,
    val ipCooldownSeconds: Long,
)

/** Live faucet status from GET /limits (+ /health), summarized. */
@Serializable
data class FaucetStatusSnapshot(
    val status: String,
    val funded: Boolean,
    val balanceFlop: Long,
    val minBalanceFlop: Long,
    val dailyCapLimitFlop: Long,
    val dailyCapUsedFlop: Long,
    val dailyCapRemainingFlop: Long,
    val grantFlop: Long,
    val refillFlop: Long,
    val rolling24hCapFlop: Long,
    val minimumRefillSpendFlop: Double,
    val cooldownSeconds: Long,
    val pendingGrants: Int,
    val chatStarterAvailable: Boolean,
    val chatStarterSitekey: String? = null,
    val ordinaryStarterPool: FaucetPoolSnapshot? = null,
    val refillPool: FaucetPoolSnapshot? = null,
    val chatStarterPool: FaucetPoolSnapshot? = null,
    val perClient: FaucetPerClientSnapshot? = null,
    val asOfEpochMs: Long,
    /** When the SHARED faucet budget (faucet.dailyCap) frees up again; null while open. */
    val dailyCapNextFreeAtEpochMs: Long? = null,
    /** True when a refill grant is only paid after the previous grant was spent on inference. */
    val rolloverRequiresSpend: Boolean? = null,
    /** The official signed agent-claim route advertised by the faucet. */
    val claimPath: String? = null,
    /** SS58 address of the faucet signer (faucet.signer). */
    val faucetSigner: String? = null,
    /** True when the faucet's claim indexer is caught up with the chain. */
    val indexerReady: Boolean? = null,
    /** Asynchronous claim queue depth: claims waiting to be paid (null when not advertised). */
    val queueWaiting: Int? = null,
    /** Asynchronous claim queue capacity (null when not advertised). */
    val queueCapacity: Int? = null,
    /** False while the claim queue refuses new work (null when not advertised). */
    val queueAccepting: Boolean? = null,
    /** True while the faucet holds new grants for safety (root `signingHeld`). */
    val signingHeld: Boolean? = null,
)

/** Faucet chain identity from GET /chain; verified before any claim is signed. */
@Serializable
data class FaucetChainInfo(
    val network: String,
    val chain: String,
    val genesisHash: String,
    val caip2: String? = null,
    val ss58Format: Int,
    val decimals: Int,
    val tokenSymbol: String,
    val rpc: String,
    val faucetBotDid: String? = null,
    val faucetBotRoom: String? = null,
    /** True when the faucet speaks the 0.16.1+ asynchronous receipt protocol. */
    val asyncClaims: Boolean? = null,
)

/** Transport-level result of one signed claim POST (no persistence fields). */
@Serializable
data class FaucetClaimV2Result(
    val kind: ClaimOutcomeKind,
    val amountFlop: Long? = null,
    val txHash: String? = null,
    val transferStatus: String? = null,
    /** Grant tier reported by the faucet on success (e.g. "anon_agent"). */
    val tier: String? = null,
    val reason: String? = null,
    val action: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Long? = null,
    val nextEligibleAtEpochMs: Long? = null,
    val nextFreeAtEpochMs: Long? = null,
    val rewardGuidance: String? = null,
    val inferenceSpendUrl: String? = null,
    val httpStatus: Int? = null,
    /** Receipt of an asynchronous (202) claim — kept so reconciliation can poll the status lane. */
    val receipt: String? = null,
    /** True when the server shed this attempt pre-origin with `queue:"busy"` (retryable). */
    val queueBusy: Boolean? = null,
    /** Cloudflare request id of a summarized HTML error page (for faucet support). */
    val rayId: String? = null,
)

/** Persisted per-wallet faucet claim state (cached on the wallet row). */
@Serializable
data class FaucetClaimState(
    val lastOutcomeKind: String,
    val lastClaimAtEpochMs: Long,
    val nextEligibleAtEpochMs: Long? = null,
    val lifetimeGrantedFlop: Long = 0,
    val claimCount: Int = 0,
    /** True when the wallet's previous grant appears spent on inference (refill pool). */
    val refillEligible: Boolean? = null,
)

/** One persisted claim attempt (full audit trail, powers history + reconciliation). */
@Serializable
data class ClaimRecord(
    val id: Long,
    val accountId: String,
    val address: String,
    val nonce: String,
    val signatureHex: String,
    val requestedAtEpochMs: Long,
    val kind: ClaimOutcomeKind,
    val amountFlop: Long? = null,
    val txHash: String? = null,
    val transferStatus: String? = null,
    val reason: String? = null,
    val action: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Long? = null,
    val nextEligibleAtEpochMs: Long? = null,
    val nextFreeAtEpochMs: Long? = null,
    val rewardGuidance: String? = null,
    val inferenceSpendUrl: String? = null,
    val reconciled: Boolean = false,
    /** Receipt of an asynchronous claim; reconciliation polls the status lane with it. */
    val receipt: String? = null,
)

/** Local, honest eligibility estimate for one wallet (never a reward promise). */
@Serializable
data class ClaimEligibility(
    val eligible: Boolean,
    val reason: String,
    val nextEligibleAtEpochMs: Long? = null,
    /** "starter" (first grant) or "refill" (previous grant spent on inference). */
    val expectedKind: String,
    /** Granted claims on this IP within the rolling 24 h window (local estimate; null when unknown). */
    val ipGrantsUsedToday: Int? = null,
    /** Server-advertised per-IP grant budget per rolling day (null when unknown). */
    val ipGrantsPerDay: Int? = null,
    /** Remaining FLOP in the pool the next claim would draw from (null when unknown). */
    val poolRemainingFlop: Long? = null,
)

// ---------------------------------------------------------------------------
// Wallet
// ---------------------------------------------------------------------------

/** A wallet stored on-device; the seed phrase lives encrypted in the vault. */
@Serializable
data class WalletAccount(
    val id: String,
    val name: String,
    val address: String,
    val publicKeyHex: String,
    val createdAt: Long,
    val balance: AccountBalance? = null,
    val orderIndex: Int = 0,
    val mnemonicWordCount: Int = 12,
    val claimState: FaucetClaimState? = null,
)

// ---------------------------------------------------------------------------
// App settings
// ---------------------------------------------------------------------------

/**
 * Per-category notification preferences (Android system notifications only —
 * the app never uses Toasts/Snackbars). Each of the six categories is
 * independently configurable in Settings → Notification Center.
 */
@Serializable
data class NotificationCategoryPrefs(
    val enabled: Boolean = true,
    val sound: Boolean = false,
    val vibration: Boolean = false,
    /** IMPORTANCE_LOW..IMPORTANCE_HIGH mapped to the channel. */
    val highPriority: Boolean = false,
    /** Suppress success notifications — only failures surface. */
    val failuresOnly: Boolean = false,
    /** Include amounts/addresses in the notification body. */
    val showSensitiveInfo: Boolean = false,
)

@Serializable
data class NotificationPrefs(
    val quietHoursEnabled: Boolean = false,
    val quietStartHour: Int = 22,
    val quietEndHour: Int = 8,
    val faucet: NotificationCategoryPrefs = NotificationCategoryPrefs(),
    val walletBalance: NotificationCategoryPrefs = NotificationCategoryPrefs(highPriority = true),
    val computeMiners: NotificationCategoryPrefs = NotificationCategoryPrefs(),
    val transactions: NotificationCategoryPrefs = NotificationCategoryPrefs(highPriority = true),
    val voucher: NotificationCategoryPrefs = NotificationCategoryPrefs(highPriority = true),
    val automation: NotificationCategoryPrefs = NotificationCategoryPrefs(),
)

/** Voucher-related notification prefs ride on the voucher category. */
@Serializable
enum class ThemeMode { System, Light, Dark }

@Serializable
data class AppSettings(
    val firstRunDone: Boolean = false,
    val appLockEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.System,
    val notifications: NotificationPrefs = NotificationPrefs(),
    /**
     * Optional custom Substrate JSON-RPC endpoint (must speak the same
     * FLOP Testnet chain). Null/blank = the verified default endpoint.
     */
    val customRpcUrl: String? = null,
    /**
     * FLOP the wallet may spend per day across all automation (global budget).
     * Default 90 = the live agent faucet's rolling 24 h cap (100 FLOP — 10-FLOP
     * refills, verified against /limits 2026-12-21) minus a safety margin: the
     * wallet can convert essentially the whole faucet allowance into settled
     * compute (and therefore vouchers) every day without ever being able to
     * overspend what the faucet can replace.
     */
    val dailySpendBudgetFlop: Double = 90.0,
    /**
     * Wallet balance below which automation pauses spending tasks (the
     * SpendingGuard reserve floor). Kept low on purpose: the refill TRIGGER
     * is [refillTargetFlop], which sits above the escrow cost of one session
     * so the spend loop never stalls in the old [reserve, reserve+escrow]
     * dead zone. 2.0 keeps a fee buffer when the daily faucet allowance is
     * exhausted without draining toward zero.
     */
    val lowBalanceThresholdFlop: Double = 2.0,
    /**
     * Target balance the refill automation tries to reach (≤ max reserve).
     * NOW ACTUALLY USED: REFILL_CHECK triggers when the free balance drops
     * below this target — the setting was stored and editable but never read
     * before v0.2.5. 8.0 comfortably funds several sessions above the reserve
     * floor, so a 10-FLOP refill lands while the loop keeps running.
     */
    val refillTargetFlop: Double = 8.0,
    /**
     * Hard cap on automatic refills per day (claims still respect faucet
     * cooldowns). Default 48 = one multi-refill every ~30 min on average, or
     * a burst every 10 s when the wallet keeps draining; the faucet's own
     * per-IP cooldown and pool limits stay the effective rate limiter.
     */
    val maxDailyRefills: Int = 48,
    /** Preferred miner address override (SS58); null = automatic selection. */
    val preferredMinerAddress: String? = null,
    /** Maximum escrow per inference session (FLOP); covers a full 4-turn session ≈ 3.1 FLOP. */
    val maxSessionEscrowFlop: Double = 4.0,
    /** Model id used for inference sessions (default = cheapest ready miner's model). */
    val inferenceModel: String? = null,
    /** Maximum tokens per inference session (256..8192). */
    val inferenceMaxTokens: Int = 8192,
    /** Inference prompt mode: "unique" (generated) or "fixed" (user text). */
    val inferencePromptMode: String = "unique",
    /** Fixed prompt used when inferencePromptMode == "fixed". */
    val inferenceFixedPrompt: String = "Summarize the current state of distributed AI inference networks.",
)
