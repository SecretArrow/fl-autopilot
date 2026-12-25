package com.secretarrow.flap.engine

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.VoucherRecord
import com.secretarrow.flap.automation.model.VoucherStatus
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.di.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Single source of truth for voucher totals the UI observes (Wave 3 Voucher
 * Center). Backed by the voucher table: the confirmed total is the sum of all
 * CONFIRMED records, the pending total is the sum of PENDING/ESTIMATED/
 * ELIGIBLE records, and [history] is the raw record stream. ESTIMATED records
 * are never counted as confirmed (voucher status discipline).
 */
@Singleton
class VoucherLedger
    @Inject
    constructor(
        private val voucherDao: VoucherDao,
    ) {
        /** Address the ledger currently tracks (set by [VoucherSyncTask] on every sync). */
        private val trackedAddress = MutableStateFlow<String?>(null)

        /** Cached confirmed total (FLOP) — the sum of CONFIRMED voucher records. */
        private val confirmedTotalFlow = MutableStateFlow(0.0)

        /** Cached pending total (FLOP) — PENDING + ESTIMATED + ELIGIBLE records. */
        private val pendingTotalFlow = MutableStateFlow(0.0)

        /** All voucher records, newest first (Voucher Center history list). */
        val history: Flow<List<VoucherRecord>> = voucherDao.observeAll().map { rows -> rows.map { it.toModel() } }

        /** Confirmed on-chain voucher total of the tracked wallet (0.0 when none). */
        val confirmedTotal: StateFlow<Double> = confirmedTotalFlow.asStateFlow()

        /** Unconfirmed voucher total of the tracked wallet (PENDING/ESTIMATED/ELIGIBLE). */
        val pendingTotal: StateFlow<Double> = pendingTotalFlow.asStateFlow()

        /** The wallet address the totals refer to (null before the first sync). */
        val address: StateFlow<String?> = trackedAddress.asStateFlow()

        /** Recomputes the cached totals from the voucher table (called by the sync task). */
        suspend fun refresh(address: String?) {
            trackedAddress.value = address
            confirmedTotalFlow.value = voucherDao.confirmedTotal()
            pendingTotalFlow.value = voucherDao.unconfirmedTotal()
        }
    }

/**
 * TaskId.VOUCHER_SYNC — syncs the on-chain voucher ledger from flopmesh
 * `/api/vouchers`.
 *
 * Reads the wallet's live voucher summary and compares it with the last
 * CONFIRMED total recorded in the voucher table:
 *  - **advance >= [MIN_DELTA_FLOP]** → the delta is banked as a new CONFIRMED
 *    `VoucherRecord` (evidence: the on-chain total moved);
 *  - **first sync** (no stored total) → the full current total is recorded;
 *  - **no change / decrease** → nothing is inserted (a decrease means the
 *    indexer rebased; re-recording would double-count).
 *
 * After every pass the [VoucherLedger] caches are refreshed so the Voucher
 * Center renders immediately. A flopmesh outage is a non-terminal Error.
 */
@Singleton
class VoucherSyncTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val voucherDao: VoucherDao,
        private val voucherLedger: VoucherLedger,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.VOUCHER_SYNC

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("voucher sync failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            val wallet = ctx.walletAddress ?: return TaskOutcome.Skipped("no wallet")
            val now = ctx.now()

            val summary =
                meshApi.voucherSummary(wallet)
                    ?: return TaskOutcome.Error("voucher summary unavailable (flopmesh)")

            val lastTotal = voucherDao.lastConfirmedTotal(wallet)
            val delta = summary.totalFlop - (lastTotal ?: 0.0)

            val message =
                when {
                    lastTotal == null -> {
                        voucherDao.insert(
                            VoucherRecord(
                                address = wallet,
                                status = VoucherStatus.CONFIRMED,
                                amountFlop = summary.totalFlop,
                                seenAtEpochMs = now,
                                confirmedAtEpochMs = now,
                                note = "initial voucher ledger sync (${summary.streams ?: 0} streams)",
                            ).toEntity(),
                        )
                        "voucher ledger synced: ${summary.totalFlop} FLOP confirmed"
                    }

                    delta >= MIN_DELTA_FLOP -> {
                        voucherDao.insert(
                            VoucherRecord(
                                address = wallet,
                                status = VoucherStatus.CONFIRMED,
                                amountFlop = delta,
                                seenAtEpochMs = now,
                                confirmedAtEpochMs = now,
                                note = "voucher ledger advance (head ${summary.head ?: '?'})",
                            ).toEntity(),
                        )
                        "voucher ledger advanced by $delta FLOP"
                    }

                    else -> "voucher ledger unchanged (${summary.totalFlop} FLOP)"
                }

            voucherLedger.refresh(wallet)
            return TaskOutcome.Ok(message = message, mutated = delta >= MIN_DELTA_FLOP || lastTotal == null)
        }

        private companion object {
            /** Wei-scale voucher movement that counts as a real ledger advance. */
            const val MIN_DELTA_FLOP = 0.000001
        }
    }

/**
 * TaskId.VOUCHER_RULES_WATCH — watches the flopmesh published terms and the
 * faucet /limits snapshot for changes that affect reward math.
 *
 * Each pass builds a compact canonical JSON snapshot of the live terms
 * (flopmesh `/live`: min escrow, fee multiplier, recommended daily grant —
 * NOT the chain head, which advances every block and is not a rule) and the
 * faucet status (grant/refill amounts, daily caps, minimum refill spend) and
 * compares it with the last stored snapshot (DataStore key
 * `voucher_rules_last`):
 *  - **no stored snapshot** → store it, no notification (first observation);
 *  - **changed** → store the new snapshot, log an INFO diff entry and post a
 *    VOUCHER "Reward rules changed" notification;
 *  - **unchanged** → quiet Ok.
 *
 * Endpoint failures are non-terminal Errors (the watch retries on schedule).
 */
@Singleton
class VoucherRulesWatchTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val faucetRepository: FaucetRepository,
        private val dataStore: DataStore<Preferences>,
        private val logDao: AutomationLogDao,
        private val notifier: Notifier,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.VOUCHER_RULES_WATCH

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                withContext(io) { run(ctx) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("voucher rules watch failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private suspend fun run(ctx: TaskContext): TaskOutcome {
            val now = ctx.now()

            // Live terms; the faucet snapshot is optional (a faucet outage must
            // not blind the flopmesh terms watch).
            val live = meshApi.live()
            val faucet =
                runCatching { faucetRepository.refreshStatus() }.getOrNull()

            // CHANGE-DETECTION KEY ONLY — the chain `head` is deliberately
            // EXCLUDED from the snapshot: it advances with every mined block
            // (~1 s), so keying on it made `previous == snapshot` false on
            // every pass and fired a "Reward rules changed" row + notification
            // on EVERY run (~every 10 s). Only actual RULE fields key the
            // comparison; the live head stays surfaced by NETWORK_CHECK and
            // the farm pipeline's allowance polling.
            val snapshot =
                buildString {
                    append("{\"flopmesh\":{")
                    append("\"minEscrowFlop\":${live.minEscrowFlop},")
                    append("\"feeMultiplier\":${live.feeMultiplier},")
                    append("\"recommendedDailyGrantFlop\":${live.recommendedDailyGrantFlop}")
                    append("},\"faucet\":{")
                    if (faucet != null) {
                        append("\"grantFlop\":${faucet.grantFlop},")
                        append("\"refillFlop\":${faucet.refillFlop},")
                        append("\"dailyCapLimitFlop\":${faucet.dailyCapLimitFlop},")
                        append("\"rolling24hCapFlop\":${faucet.rolling24hCapFlop},")
                        append("\"minimumRefillSpendFlop\":${faucet.minimumRefillSpendFlop}")
                    } else {
                        append("\"unavailable\":true")
                    }
                    append("}}")
                }

            val previous = dataStore.data.first()[LAST_RULES_KEY]
            if (previous == null) {
                dataStore.edit { it[LAST_RULES_KEY] = snapshot }
                return TaskOutcome.Ok(
                    message = "reward rules baseline stored (min escrow ${live.minEscrowFlop ?: "?"} FLOP)",
                    mutated = true,
                )
            }

            if (previous == snapshot) {
                return TaskOutcome.Ok(message = "reward rules unchanged")
            }

            dataStore.edit { it[LAST_RULES_KEY] = snapshot }
            logDao.insert(
                AutomationLogEntity(
                    taskId = taskId.name,
                    level = "INFO",
                    message = "reward rules changed: $previous -> $snapshot",
                    atEpochMs = now,
                ),
            )
            notifier.post(
                category = NotifCategory.VOUCHER,
                id = NotifIds.eventId(NotifCategory.VOUCHER, RULES_CHANGED_SEQ),
                title = "Reward rules changed",
                text = "Flopmesh terms or faucet reward rules changed — review them in the Voucher Center.",
                deeplink = NotifDeeplinks.VOUCHERS,
            )
            return TaskOutcome.Ok(message = "reward rules changed", mutated = true)
        }

        private companion object {
            /** DataStore key holding the last-known terms snapshot JSON. */
            val LAST_RULES_KEY = stringPreferencesKey("voucher_rules_last")

            /** Stable notification slot for "reward rules changed". */
            const val RULES_CHANGED_SEQ = 2
        }
    }
