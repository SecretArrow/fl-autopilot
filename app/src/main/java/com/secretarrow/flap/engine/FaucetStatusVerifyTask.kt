package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.FaucetClaimEntity
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * FAUCET_STATUS_VERIFY — follow pending asynchronous claim receipts on the
 * read-only faucet status lane.
 *
 * Picks the newest unreconciled claim (kind Unknown, `reconciled = 0`) and
 * settles exactly that one through [FaucetRepository.reconcileClaim], which
 * polls the receipt lane when the claim holds an async receipt and otherwise
 * repeats the SAME address + nonce + signature — never a fresh nonce. A grant
 * that only surfaces here (the original POST answered Unknown) is recorded as
 * a FAUCET_GRANT transaction row at this point; the original attempt wrote no
 * row, so this cannot double-book the same grant.
 *
 * Still-Unknown answers are NOT errors: the receipt stays open for the next
 * pass and the outcome is Ok("claim still pending") so the scheduler keeps
 * its normal cadence.
 */
@Singleton
class FaucetStatusVerifyTask
    @Inject
    constructor(
        private val claimDao: FaucetClaimDao,
        private val faucetRepository: FaucetRepository,
        private val transactionDao: TransactionDao,
        private val notifier: Notifier,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.FAUCET_STATUS_VERIFY

        override suspend fun execute(context: TaskContext): TaskOutcome =
            try {
                val pending = claimDao.allUnreconciled()
                val newest =
                    pending.maxByOrNull { it.requestedAtEpochMs }
                        ?: return TaskOutcome.Skipped("no pending claims")
                val record = newest.toDomainRecord()
                val updated = faucetRepository.reconcileClaim(record)
                when (updated.kind) {
                    ClaimOutcomeKind.Granted -> {
                        // The original Unknown attempt wrote no transaction row;
                        // record the grant now that it is confirmed.
                        recordFaucetGrant(transactionDao, updated, context.now())
                        notifier.post(
                            category = NotifCategory.FAUCET,
                            id = NotifIds.eventId(NotifCategory.FAUCET, updated.id.toInt()),
                            title = "Faucet claim granted",
                            text = "${updated.amountFlop ?: 0L} FLOP received",
                            deeplink = DEEPLINK_FAUCET,
                        )
                        TaskOutcome.Ok(
                            "claim reconciled: granted ${updated.amountFlop ?: 0L} FLOP",
                            mutated = true,
                        )
                    }
                    ClaimOutcomeKind.Refused ->
                        TaskOutcome.Ok("claim reconciled: refused — ${updated.reason ?: updated.message ?: "refused"}")
                    ClaimOutcomeKind.RequiresWeb ->
                        TaskOutcome.Ok("claim reconciled: web faucet required — open the web faucet")
                    ClaimOutcomeKind.Unknown ->
                        TaskOutcome.Ok("claim still pending — receipt ${updated.receipt ?: "held"} kept for the next pass")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome.Error(e.message ?: e.javaClass.simpleName)
            }

        /** Minimal entity → domain mapping for the reconcile call. */
        private fun FaucetClaimEntity.toDomainRecord(): ClaimRecord =
            ClaimRecord(
                id = id,
                accountId = accountId,
                address = address,
                nonce = nonce,
                signatureHex = signatureHex,
                requestedAtEpochMs = requestedAtEpochMs,
                kind = runCatching { ClaimOutcomeKind.valueOf(outcomeKind) }.getOrDefault(ClaimOutcomeKind.Unknown),
                amountFlop = amountFlop,
                txHash = txHash,
                transferStatus = transferStatus,
                reason = reason,
                action = action,
                message = message,
                retryAfterSeconds = retryAfterSeconds,
                nextEligibleAtEpochMs = nextEligibleAtEpochMs,
                nextFreeAtEpochMs = nextFreeAtEpochMs,
                rewardGuidance = rewardGuidance,
                inferenceSpendUrl = inferenceSpendUrl,
                reconciled = reconciled,
                receipt = receipt,
            )
    }
