package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.core.FlCoreException
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.model.ClaimEligibility
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** Manifest-listed deep link to the Faucet screen (flap:// scheme). */
internal const val DEEPLINK_FAUCET: String = "flap://faucet"

/**
 * Outcome of one shared automatic claim execution. The calling task maps each
 * case onto its own [com.secretarrow.flap.automation.TaskOutcome] with
 * task-specific messages and scheduling policy — this type carries only what
 * happened on the wire and in storage.
 */
sealed interface ClaimExecution {
    /** Locally not eligible: nothing was signed and nothing was POSTed. */
    data class Ineligible(
        val eligibility: ClaimEligibility,
    ) : ClaimExecution

    /** Granted: the amount is landing on-chain and the grant was persisted. */
    data class Granted(
        val amountFlop: Double,
        val record: ClaimRecord,
    ) : ClaimExecution

    /** Definitive refusal (cooldown, empty pool, daily cap, spend gate, …). */
    data class Refused(
        val reason: String,
    ) : ClaimExecution

    /** Captcha-gated pool: the official web faucet must complete the flow. */
    data class RequiresWeb(
        val reason: String,
    ) : ClaimExecution

    /** Ambiguous (timeout / 5xx): the receipt is held for reconciliation. */
    data class Pending(
        val record: ClaimRecord,
    ) : ClaimExecution

    /** The pipeline threw; terminal=true means retrying cannot help. */
    data class Failed(
        val message: String,
        val terminal: Boolean = false,
    ) : ClaimExecution
}

/**
 * The ONE automatic claim path, shared by the FAUCET_CLAIM and REFILL_CHECK
 * engines (a refill IS a faucet agent claim — only the pre-gates differ).
 *
 * ANTI-ABUSE RULE (hard contract): an automatic claim is only ever POSTed
 * after the local eligibility gate says the wallet is eligible. The gate runs
 * INSIDE the spend lock immediately before the pipeline, so an active
 * cooldown, a stored next-eligible window, an empty pool or an exhausted
 * daily cap can never be raced past — a gated run signs nothing and POSTs
 * nothing. [FaucetRepositoryImpl][com.secretarrow.flap.core.data.repo.FaucetRepositoryImpl]
 * re-checks every rule server-side anyway; the server always has the final
 * word. This executor never re-POSTs a claim while a cooldown is active or
 * while the wallet is not eligible — the eligibility gate IS the enforcement.
 */
interface FaucetClaimExecutor {
    /**
     * Runs one automatic claim for [accountId] under [spendLock]:
     * eligibility gate → claim pipeline (auto) → FAUCET_GRANT transaction row
     * → FAUCET notification on grant. Never throws; failures come back as
     * [ClaimExecution.Failed]. [now] timestamps the transaction row (test
     * injection point; defaults to the wall clock).
     */
    suspend fun executeAutoClaim(
        accountId: String,
        spendLock: SpendLock,
        now: () -> Long = System::currentTimeMillis,
    ): ClaimExecution
}

/**
 * [FaucetClaimExecutor] delegating every protocol step to the proven
 * [FaucetRepository] pipeline (chain check → eligibility → sign → POST →
 * persist → follow-up). This class owns NO claim protocol logic of its own —
 * it gates, delegates, records the ledger row and notifies.
 */
@Singleton
class FaucetClaimExecutorImpl
    @Inject
    constructor(
        private val walletRepository: WalletRepository,
        private val faucetRepository: FaucetRepository,
        private val transactionDao: TransactionDao,
        private val notifier: Notifier,
    ) : FaucetClaimExecutor {
        override suspend fun executeAutoClaim(
            accountId: String,
            spendLock: SpendLock,
            now: () -> Long,
        ): ClaimExecution {
            walletRepository.getAccount(accountId)
                ?: return ClaimExecution.Failed("Account not found", terminal = true)
            return try {
                spendLock.withLock {
                    // Anti-abuse gate: consult the local eligibility estimate
                    // (cooldown, pools, caps, stored windows) BEFORE anything
                    // is signed. Not eligible → no POST, ever.
                    val eligibility = faucetRepository.claimEligibility(accountId)
                    if (!eligibility.eligible) {
                        return@withLock ClaimExecution.Ineligible(eligibility)
                    }
                    val record = faucetRepository.claim(accountId, autoTriggered = true)
                    when (record.kind) {
                        ClaimOutcomeKind.Granted -> {
                            recordFaucetGrant(transactionDao, record, now())
                            notifyGranted(record)
                            ClaimExecution.Granted(record.amountFlop?.toDouble() ?: 0.0, record)
                        }
                        ClaimOutcomeKind.Refused ->
                            ClaimExecution.Refused(record.reason ?: record.message ?: "claim refused")
                        ClaimOutcomeKind.RequiresWeb ->
                            ClaimExecution.RequiresWeb(record.reason ?: record.message ?: "captcha-gated pool")
                        ClaimOutcomeKind.Unknown -> ClaimExecution.Pending(record)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ClaimExecution.Failed(e.message ?: e.javaClass.simpleName, terminal = isChainIdentityFailure(e))
            }
        }

        /** "Faucet claim granted" on the FAUCET channel; one stable id per claim row. */
        private fun notifyGranted(record: ClaimRecord) {
            notifier.post(
                category = NotifCategory.FAUCET,
                id = NotifIds.eventId(NotifCategory.FAUCET, record.id.toInt()),
                title = "Faucet claim granted",
                text = "${record.amountFlop ?: 0L} FLOP received",
                deeplink = DEEPLINK_FAUCET,
            )
        }

        /**
         * True for the chain-identity guard failure thrown by the repository
         * claim pipeline ("Faucet chain identity mismatch"): retrying cannot
         * help until the endpoint situation changes, so it maps to terminal.
         */
        private fun isChainIdentityFailure(e: Exception): Boolean = e is FlCoreException && e.message?.contains("identity mismatch", ignoreCase = true) == true
    }

/**
 * Records one inbound FAUCET_GRANT transaction row. Shared by the claim
 * executor (immediate grant) and the status-verify engine (grant confirmed by
 * reconciliation — the original attempt was Unknown, so no row exists yet and
 * this can never double-book the same grant).
 */
internal suspend fun recordFaucetGrant(
    transactionDao: TransactionDao,
    record: ClaimRecord,
    now: Long,
) {
    transactionDao.insert(
        TransactionEntity(
            kind = TxKind.FAUCET_GRANT.name,
            direction = Direction.INBOUND.name,
            address = record.address,
            counterparty = null,
            amountFlop = record.amountFlop?.toDouble() ?: 0.0,
            feeFlop = null,
            txHash = record.txHash,
            chainStatus = record.transferStatus,
            submittedAtEpochMs = now,
            finalizedAtEpochMs = null,
            note = null,
        ),
    )
}

/** Whole amounts drop the ".0"; fractional ones keep their decimals. */
internal fun formatAmount(flop: Double): String = if (flop.isFinite() && flop == flop.toLong().toDouble()) flop.toLong().toString() else flop.toString()
