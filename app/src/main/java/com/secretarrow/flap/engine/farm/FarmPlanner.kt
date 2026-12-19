package com.secretarrow.flap.engine.farm

import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.di.IoDispatcher
import com.secretarrow.flap.engine.BalanceProvider
import com.secretarrow.flap.engine.mailbox.MailboxClient
import com.secretarrow.flap.engine.mailbox.MailboxOffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * TaskId.FARM_SESSION planner: turns live mailbox offers + live on-chain
 * capacity into one [FarmPlan] (how many shots the balance affords, which
 * miners host them, in `need` order).
 *
 * Pipeline (all inputs LIVE, no caching across refreshes):
 *  1. **Balance** — [BalanceProvider.freeFlop] (`free − reserved`, FLOP);
 *  2. **Offers** — [MailboxClient.fetchOffers] for the qwen3-14b model hash,
 *     gated by the playbook rules `minEscrow ≤ 0.5 FLOP` and
 *     `maxDuration ≥ 1200` (a block is ~1 s on the FLOP testnet, so the
 *     playbook's "1200 blocks" and the mailbox's seconds agree);
 *  3. **Capacity** — [CapacityOracle.snapshot] per offered miner (null →
 *     skip; never guessed); a miner fits when
 *     `free ≥ rate && need ≤ 0.6 × maxDuration`;
 *  4. **Order** — fitting candidates first, each group sorted by `need`
 *     ascending (smaller need = faster allowance = faster settle), capped at
 *     [MAX_CANDIDATES];
 *  5. **Shots** — `floor(balance / 3.2)` (playbook §6).
 *
 * Exposes [plan] as a [StateFlow] the Farm Dashboard (another wave) renders;
 * call [refresh] to recompute. The [WalletRepository] is kept wired so later
 * waves can resolve the active account; this class takes the address
 * directly from the task context.
 */
@Singleton
class FarmPlanner
    @Inject
    constructor(
        private val mailbox: MailboxClient,
        private val oracle: CapacityOracle,
        private val balanceProvider: BalanceProvider,
        private val walletRepository: WalletRepository,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        private val planFlow = MutableStateFlow(emptyPlan())

        /** The latest plan (zero shots + empty candidates until the first [refresh]). */
        val plan: StateFlow<FarmPlan> = planFlow.asStateFlow()

        /**
         * Recomputes the plan for [address] and publishes it. Honest failure
         * modes, in order:
         *  - no/blank address → a zero plan with an empty candidate list;
         *  - balance read fails → a zero plan (never a guessed balance);
         *  - mailbox fetch fails → a plan with the balance/shots only
         *    (`candidates` empty — the dashboard sees no fitting miner);
         *  - capacity read fails for a miner → that miner is skipped (null), the
         *    others still plan;
         *  - miners failing only the fit rule stay listed with `fits=false`
         *    (visible for the dashboard, exactly like the playbook's
         *    `fit4_out.json` rows).
         */
        suspend fun refresh(address: String?): FarmPlan =
            withContext(io) {
                if (address.isNullOrBlank()) {
                    planFlow.value = emptyPlan()
                    return@withContext planFlow.value
                }

                val balance =
                    try {
                        balanceProvider.freeFlop(address)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        planFlow.value = emptyPlan()
                        return@withContext planFlow.value
                    }

                val offers =
                    try {
                        mailbox.fetchOffers(FarmMath.QWEN3_14B_MODEL_HASH)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        emptyList()
                    }
                val endpoints = mailbox.minerEndpoints()

                val candidates =
                    offers
                        .asSequence()
                        .filter { it.miner.isNotBlank() }
                        // Playbook mailbox gates (FarmMath constants).
                        .filter { it.minEscrowFlop <= FarmMath.MAX_MIN_ESCROW_FLOP }
                        .filter { it.maxDurationSec >= FarmMath.MIN_MAX_DURATION }
                        .groupBy { it.miner }
                        .mapNotNull { (miner, minerOffers) -> buildCandidate(miner, minerOffers, endpoints[miner]) }
                        .sortedWith(compareBy({ !it.fits }, { it.need }))
                        .take(MAX_CANDIDATES)
                        .toList()

                val next =
                    FarmPlan(
                        shots = FarmMath.shotsFor(balance),
                        balanceFlop = balance,
                        candidates = candidates,
                        computedAtEpochMs = System.currentTimeMillis(),
                    )
                planFlow.value = next
                next
            }

        /**
         * One candidate from a miner's gate-passing offers: takes the largest
         * maxDuration among them (most headroom for the 4 turns + close), reads
         * the live capacity snapshot, and computes the playbook `need`/`fit`.
         * Null when the capacity read fails (miner skipped honestly).
         */
        private suspend fun buildCandidate(
            miner: String,
            offers: List<MailboxOffer>,
            endpoint: String?,
        ): FarmCandidate? {
            val snapshot = oracle.snapshot(miner) ?: return null
            val dur = offers.maxOf { it.maxDurationSec }
            val rate = snapshot.rate
            val need = FarmMath.needBlocks(FarmMath.GN_PER_SESSION, rate)
            val fits =
                FarmMath.fits(
                    free = snapshot.free,
                    rate = rate,
                    need = need,
                    maxDuration = dur,
                )
            return FarmCandidate(
                miner = miner,
                endpoint = endpoint ?: "",
                offerId = offers.first().nonce.ifBlank { offers.first().minerSignature.ifBlank { miner } },
                rate = rate,
                free = snapshot.free,
                need = need,
                dur = dur,
                fits = fits,
                cap = snapshot.cap,
            )
        }

        private fun emptyPlan(): FarmPlan = FarmPlan(shots = 0, balanceFlop = 0.0, candidates = emptyList(), computedAtEpochMs = System.currentTimeMillis())

        private companion object {
            /** Candidate cap (one plan feeds up to 20 shots; more is waste). */
            const val MAX_CANDIDATES = 20
        }
    }
