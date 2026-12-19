package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.FaucetClaimDao
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.repo.WalletRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * UI-facing Recovery Center: the flap://recovery screen's data source. Reads
 * the three recovery lanes' DAOs (ambiguous claims, stuck sessions,
 * unfinalized grants), exposes the pending items as a [StateFlow], and runs
 * [TxRecoveryTask] on demand ("Run recovery now") while recording the outcome
 * for the screen. It contains no reconciliation logic of its own — every
 * decision belongs to the task, which is read-only with respect to the chain.
 */
@Singleton
class RecoveryCenter
    @Inject
    constructor(
        private val txRecoveryTask: TxRecoveryTask,
        private val claimDao: FaucetClaimDao,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val logDao: AutomationLogDao,
        private val walletRepository: WalletRepository,
        private val spendLock: SpendLock,
    ) {
        /** Which recovery lane a pending item belongs to. */
        enum class RecoveryKind { PENDING_CLAIM, STUCK_SESSION, UNFINALIZED_GRANT }

        /** One item awaiting recovery, as shown in the Recovery Center list. */
        data class RecoveryItem(
            val kind: RecoveryKind,
            val id: Long,
            val summary: String,
            val ageMs: Long,
            val status: String,
        )

        private val _pendingItems = MutableStateFlow<List<RecoveryItem>>(emptyList())

        /** Items currently awaiting recovery; rebuilt by [refresh]. */
        val pendingItems: StateFlow<List<RecoveryItem>> = _pendingItems.asStateFlow()

        private val _lastRecovery = MutableStateFlow<TaskOutcome?>(null)

        /** Outcome of the last on-demand run (null until the first run). */
        val lastRecovery: StateFlow<TaskOutcome?> = _lastRecovery.asStateFlow()

        /** Bounded TX_RECOVERY log history (newest first) for the detail view. */
        val history: Flow<List<AutomationLogEntity>> =
            logDao.observeForTask(TaskId.TX_RECOVERY.name, limit = HISTORY_LIMIT)

        /** Rebuilds [pendingItems] from the three recovery lanes' DAOs. */
        suspend fun refresh() {
            val now = System.currentTimeMillis()
            val items = mutableListOf<RecoveryItem>()

            runCatching { claimDao.allUnreconciled() }.getOrDefault(emptyList()).forEach { claim ->
                items +=
                    RecoveryItem(
                        kind = RecoveryKind.PENDING_CLAIM,
                        id = claim.id,
                        summary =
                            if (claim.receipt != null) {
                                "faucet claim awaiting receipt settlement"
                            } else {
                                "faucet claim awaiting reconciliation"
                            },
                        ageMs = (now - claim.requestedAtEpochMs).coerceAtLeast(0),
                        status = "PENDING",
                    )
            }

            runCatching { sessionDao.active() }
                .getOrDefault(emptyList())
                .filter { now - it.boughtAtEpochMs >= TxRecoveryTask.STUCK_SESSION_MS }
                .forEach { session ->
                    items +=
                        RecoveryItem(
                            kind = RecoveryKind.STUCK_SESSION,
                            id = session.id,
                            summary = "session ${session.offerId} stuck beyond 3x max duration",
                            ageMs = (now - session.boughtAtEpochMs).coerceAtLeast(0),
                            status = "STUCK",
                        )
                }

            runCatching { transactionDao.unfinalizedGrants() }.getOrDefault(emptyList()).forEach { grant ->
                items +=
                    RecoveryItem(
                        kind = RecoveryKind.UNFINALIZED_GRANT,
                        id = grant.id,
                        summary = "faucet grant of ${grant.amountFlop} FLOP not yet finalized on-chain",
                        ageMs = (now - grant.submittedAtEpochMs).coerceAtLeast(0),
                        status = grant.chainStatus ?: "SUBMITTED",
                    )
            }

            _pendingItems.value = items
        }

        /**
         * Runs one full recovery pass NOW (manual trigger from the Recovery
         * Center): builds the [TaskContext] from the active wallet and the
         * shared [SpendLock] and delegates every decision to [TxRecoveryTask].
         */
        suspend fun runRecoveryNow(): TaskOutcome {
            val address = walletRepository.activeAccount.first()?.address
            val context = TaskContext(walletAddress = address, spendLock = spendLock)
            return try {
                txRecoveryTask.execute(context).also { outcome ->
                    _lastRecovery.value = outcome
                    refresh()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                TaskOutcome
                    .Error("recovery run failed: ${e.message ?: e.javaClass.simpleName}")
                    .also { _lastRecovery.value = it }
            }
        }

        private companion object {
            const val HISTORY_LIMIT = 50
        }
    }
