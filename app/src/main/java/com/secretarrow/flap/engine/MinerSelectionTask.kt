package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.automation.model.MinerEntry
import com.secretarrow.flap.automation.model.SessionOffer
import com.secretarrow.flap.core.data.db.MinerDao
import com.secretarrow.flap.core.data.db.MinerEntity
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.toModel
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.di.IoDispatcher
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * The result of one miner/offer selection pass — everything the inference
 * engine needs to buy a session and the Miner Manager screen needs to explain
 * the choice.
 *
 * @param minerAddress SS58 address of the chosen miner.
 * @param offerId flopmesh offer id to buy.
 * @param minEscrowFlop the offer's minimum escrow (FLOP; wei-strings already
 *   normalized by the client).
 * @param model model id to send with the purchase (explicit setting, else the
 *   miner's advertised model).
 * @param maxTokens token budget for the session.
 * @param score the 0..1 total score of the winning candidate.
 * @param reasons human-readable trace of the decision (filters passed,
 *   component scores) — shown verbatim in the Miner Manager.
 */
data class Selection(
    val minerAddress: String,
    val offerId: String,
    val minEscrowFlop: Double,
    val model: String,
    val maxTokens: Int,
    val score: Double,
    val reasons: List<String>,
)

/**
 * Shared miner-selection brain. Recomputed by [MinerSelectionTask] on its
 * schedule AND callable synchronously by [InferenceRunTask] via [selectPoolNow]
 * when no cached selection exists (or the cached one has gone stale).
 *
 * THE POOL IS THE SELECTION: instead of pinning the whole app to one miner,
 * every pass ranks EVERY usable miner from the LIVE flopmesh offer list —
 * [pool] exposes the ranked list (one entry per miner: its best offer),
 * [selected] is simply the pool's head. [InferenceRunTask] buys against the
 * pool in rank order (failover on the first ranks), and the Dashboard shows
 * the same ranked list — there is exactly one selection source in the app.
 *
 * Scoring (total = 0.4 price + 0.3 availability + 0.2 reliability + 0.1 capacity):
 *  - **price**: cheapest usable offer = 1.0, linearly down to 0.0 at the most
 *    expensive (`1 - (escrow - min) / (max - min)`, 1.0 when only one offer);
 *  - **availability**: latency-driven from the freshest telemetry (offer
 *    endpoint has no latency, so the miner row's `latencyMs` is used);
 *    `< 250 ms` → 1.0, `> 2000 ms` → 0.0, unknown → 0.5;
 *  - **reliability**: `settled / (settled + failed)` from the local session
 *    history; no history → 0.5 (neutral);
 *  - **capacity**: free slots > 0 or waiting < inProgress → 1.0, else 0.0
 *    (unknown counts as 0.5 — the offer already passed `capacityFits`).
 *
 * Offer hard filters (an offer must pass ALL to be a candidate):
 * `routable && capacityFits && not expired && maxDurationSec >= 60 &&
 * minEscrowFlop <= settings.maxSessionEscrowFlop`.
 *
 * Preferred miner override: when `settings.preferredMinerAddress` has a
 * usable candidate it is promoted to pool rank 1 (the buy target) — the
 * user asked for it — but a preference is never FORCED: if the preferred
 * miner fails the filters or has no usable offer, the pool stays purely
 * score-ranked and the reasons say so.
 */
@Singleton
class MinerSelector
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val minerDao: MinerDao,
        private val sessionDao: SessionDao,
        private val settingsRepository: SettingsRepository,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        private val selectionFlow = MutableStateFlow<Selection?>(null)
        private val poolFlow = MutableStateFlow<List<Selection>>(emptyList())

        /** The latest selection (null = no usable offer at last evaluation). */
        val selected: StateFlow<Selection?> = selectionFlow.asStateFlow()

        /**
         * The latest ranked miner pool from live offers — one entry per usable
         * miner (its best offer), best score first. Empty = no usable offer.
         */
        val pool: StateFlow<List<Selection>> = poolFlow.asStateFlow()

        /**
         * Recomputes and caches the selection from live flopmesh offers +
         * cached miners + session history. Returns the new selection (null
         * when no usable candidate exists — the caller decides whether that
         * is a skip or an error). Equivalent to [selectPoolNow].firstOrNull().
         */
        suspend fun selectNow(now: () -> Long = System::currentTimeMillis): Selection? = selectPoolNow(now).firstOrNull()

        /**
         * Recomputes and caches the FULL ranked pool from live flopmesh
         * offers + cached miners + session history, publishing both [pool]
         * and [selected]. Returns the new ranking (empty when no usable
         * candidate exists).
         */
        suspend fun selectPoolNow(now: () -> Long = System::currentTimeMillis): List<Selection> =
            withContext(io) {
                val pool = computePool(now)
                poolFlow.value = pool
                selectionFlow.value = pool.firstOrNull()
                pool
            }

        /** Pure scoring core — also exercised directly by unit tests. */
        internal suspend fun computePool(now: () -> Long): List<Selection> {
            val settings = settingsRepository.settings.first()
            val usable = usableOffers(settings.maxSessionEscrowFlop, now())
            if (usable.isEmpty()) return emptyList()

            val minEscrow = usable.minOf { it.minEscrowFlop }
            val escrowSpan = (usable.maxOf { it.minEscrowFlop } - minEscrow).takeIf { it > 1e-12 }
            val minersByAddress = minerDao.observeAll().first().associateBy { it.address }
            val scored = usable.map { scoreCandidate(it, minersByAddress, minEscrow, escrowSpan) }

            // The POOL: rank EVERY usable miner — one entry per miner, its
            // best offer by score — so the app never depends on a single node
            // and the Dashboard shows the whole live market.
            val pool =
                scored
                    .groupBy { it.offer.minerAddress }
                    .map { (_, perMiner) ->
                        perMiner.maxWith(
                            compareBy<PoolCandidate> { it.total }.thenBy { it.offer.minEscrowFlop }.thenBy { it.offer.id },
                        )
                    }.sortedWith(
                        compareByDescending<PoolCandidate> { it.total }.thenBy { it.offer.minEscrowFlop }.thenBy { it.offer.id },
                    )

            val preferred = settings.preferredMinerAddress?.trim()?.takeIf { it.isNotBlank() }
            val preferredCandidate = preferred?.let { address -> pool.firstOrNull { it.offer.minerAddress == address } }
            val ranked =
                if (preferredCandidate != null) {
                    listOf(preferredCandidate) + pool.filterNot { it === preferredCandidate }
                } else {
                    pool
                }

            val maxTokens = settings.inferenceMaxTokens.coerceIn(MIN_TOKENS, MAX_TOKENS)
            val explicitModel = settings.inferenceModel?.trim()?.takeIf { it.isNotBlank() }
            return ranked.mapIndexed { index, candidate ->
                toSelection(candidate, index, preferred, preferredCandidate != null, pool.size, explicitModel, maxTokens)
            }
        }

        /** Hard offer filters — the My-Flop battle-tested set. */
        private suspend fun usableOffers(
            cap: Double,
            nowMs: Long,
        ): List<SessionOffer> =
            meshApi
                .offers()
                .filter { offer ->
                    offer.routable &&
                        offer.capacityFits &&
                        offer.maxDurationSec >= MIN_MAX_DURATION_SEC &&
                        offer.minEscrowFlop <= cap &&
                        (offer.expiresAtEpochMs == null || offer.expiresAtEpochMs > nowMs)
                }

        /** Scores one usable offer against its miner row (discovery cache;
         *  unknown miners still score, with neutral telemetry). */
        private suspend fun scoreCandidate(
            offer: SessionOffer,
            minersByAddress: Map<String, MinerEntity>,
            minEscrow: Double,
            escrowSpan: Double?,
        ): PoolCandidate {
            val entity = minersByAddress[offer.minerAddress]
            val miner = entity?.toModel()
            val settled = sessionDao.settledFor(offer.minerAddress)
            val failed = sessionDao.failedFor(offer.minerAddress)

            val priceScore =
                if (escrowSpan == null) {
                    1.0
                } else {
                    1.0 - (offer.minEscrowFlop - minEscrow) / escrowSpan
                }
            val availabilityScore =
                when (val latency = miner?.latencyMs) {
                    null -> 0.5
                    else -> (1.0 - (latency - FAST_LATENCY_MS) / (SLOW_LATENCY_MS - FAST_LATENCY_MS)).coerceIn(0.0, 1.0)
                }
            val reliabilityScore =
                if (settled + failed == 0) {
                    0.5
                } else {
                    settled.toDouble() / (settled + failed)
                }
            val capacityScore =
                when {
                    entity == null -> 0.5
                    entity.capacityFreeSlots != null ->
                        if (entity.capacityFreeSlots > 0) 1.0 else 0.0
                    entity.waiting < entity.inProgress -> 1.0
                    entity.inProgress == 0 && entity.waiting == 0 -> 0.5
                    else -> 0.0
                }
            val total =
                PRICE_WEIGHT * priceScore +
                    AVAILABILITY_WEIGHT * availabilityScore +
                    RELIABILITY_WEIGHT * reliabilityScore +
                    CAPACITY_WEIGHT * capacityScore
            val reasons =
                buildList {
                    add("offer ${offer.id}: min escrow ${offer.minEscrowFlop} FLOP")
                    add(String.format(Locale.ROOT, "price %.2f", priceScore))
                    add(String.format(Locale.ROOT, "availability %.2f", availabilityScore))
                    add(
                        String.format(Locale.ROOT, "reliability %.2f (%d settled / %d failed)", reliabilityScore, settled, failed),
                    )
                    add(String.format(Locale.ROOT, "capacity %.2f", capacityScore))
                    add(String.format(Locale.ROOT, "total %.2f", total))
                }
            return PoolCandidate(offer = offer, miner = miner, total = total, reasons = reasons)
        }

        /** Maps one ranked candidate into the published [Selection] shape. */
        private fun toSelection(
            candidate: PoolCandidate,
            rank: Int,
            preferred: String?,
            preferredUsable: Boolean,
            poolSize: Int,
            explicitModel: String?,
            maxTokens: Int,
        ): Selection {
            val model =
                explicitModel ?: candidate.miner
                    ?.model
                    ?.trim()
                    ?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
            val reasons =
                buildList {
                    if (preferred != null && rank == 0) {
                        if (preferredUsable) {
                            add("preferred miner honored (${candidate.offer.minerAddress})")
                        } else {
                            add(
                                "preferred miner $preferred has no usable offer — fell back to the best candidate",
                            )
                        }
                    }
                    if (rank == 0) add("pool: $poolSize usable ${if (poolSize == 1) "miner" else "miners"} (live)")
                    addAll(candidate.reasons)
                }
            return Selection(
                minerAddress = candidate.offer.minerAddress,
                offerId = candidate.offer.id,
                minEscrowFlop = candidate.offer.minEscrowFlop,
                model = model,
                maxTokens = maxTokens,
                score = candidate.total,
                reasons = reasons,
            )
        }

        private companion object {
            const val MIN_MAX_DURATION_SEC = 60
            const val FAST_LATENCY_MS = 250.0
            const val SLOW_LATENCY_MS = 2000.0
            const val PRICE_WEIGHT = 0.4
            const val AVAILABILITY_WEIGHT = 0.3
            const val RELIABILITY_WEIGHT = 0.2
            const val CAPACITY_WEIGHT = 0.1
            const val MIN_TOKENS = 256
            const val MAX_TOKENS = 8192
            const val DEFAULT_MODEL = "default"
        }
    }

/**
 * One scored offer while building the pool — the intermediate shape between
 * the raw flopmesh offer and the published [Selection].
 */
private data class PoolCandidate(
    val offer: SessionOffer,
    val miner: MinerEntry?,
    val total: Double,
    val reasons: List<String>,
)

/**
 * TaskId.MINER_SELECTION — re-evaluates the ranked miner POOL on its own
 * schedule (30 min default). The heavy lifting is [MinerSelector.selectPoolNow];
 * this wrapper maps the outcome, records the top offer id in
 * `TaskRuntime.pendingOpId` (the scheduler state lane — the authoritative
 * pool cache is [MinerSelector.pool]) and never throws.
 */
@Singleton
class MinerSelectionTask
    @Inject
    constructor(
        private val minerSelector: MinerSelector,
        private val configStore: TaskConfigStore,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.MINER_SELECTION

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                val pool = minerSelector.selectPoolNow(ctx.now)
                if (pool.isEmpty()) {
                    TaskOutcome.Skipped("no usable offer (routable, capacity fits, escrow within cap, duration >= 60 s)")
                } else {
                    val top = pool.first()
                    // The scheduler state lane mirrors the selected offer id
                    // (recovery/diagnostics); the authoritative live value is
                    // MinerSelector.pool.
                    configStore.updateState(TaskId.MINER_SELECTION) { it.copy(pendingOpId = top.offerId) }
                    // STABLE message (no score/escrow digits — they drift with
                    // every re-rank and would defeat the log's repeat
                    // suppression). The full ranked pool with scores stays on
                    // the Dashboard's Miner pool card.
                    TaskOutcome.Ok(
                        message =
                            "pool re-ranked: ${pool.size} usable ${if (pool.size == 1) "miner" else "miners"} — " +
                                "top ${shortAddress(top.minerAddress)} (offer ${top.offerId})",
                        mutated = true,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("miner selection failed: ${e.message ?: e.javaClass.simpleName}")
            }

        private fun shortAddress(address: String): String = if (address.length <= 13) address else "${address.take(6)}…${address.takeLast(6)}"
    }
