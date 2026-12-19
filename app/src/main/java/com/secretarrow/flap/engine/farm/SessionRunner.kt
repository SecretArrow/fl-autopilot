package com.secretarrow.flap.engine.farm

import com.secretarrow.flap.automation.SpendLock
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.InferenceSession
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TransactionRecord
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.di.IoDispatcher
import com.secretarrow.flap.engine.MeshApi
import com.secretarrow.flap.engine.MeshSessionResult
import com.secretarrow.flap.engine.SpendCaps
import com.secretarrow.flap.engine.SpendingGuard
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How the farm opens its channel to a miner. */
enum class ChannelMode {
    /**
     * The flopmesh community gateway (`POST /api/session`) — the existing,
     * LIVE Wave-2 purchase path. ADAPTED (honestly) from the playbook's
     * 4-turn loop: the gateway bundles prompt submission into the purchase,
     * so ONE call IS the session and the 4-turn × 256-token budget rides as
     * `maxTokens = 4 × 256`. The real allowance wait and the voucher-ledger
     * settlement evidence still run exactly as the playbook prescribes.
     * This is the mode [FarmStrategyTask] and [FarmShooter] use.
     */
    MESH_GATEWAY,

    /**
     * Direct `pallet-compute` channel open against the miner's own
     * `/session/info` + `/v1/chat/completions` endpoints using the mailbox
     * StandingOffer (miner signature + nonce). NOT IMPLEMENTED: round-1 live
     * research proved the miner endpoints answer `unauthorized` without a
     * channel session key, and the Android core has no StandingOffer SCALE
     * codec yet. [SessionRunner] performs every real read-only gate (mailbox
     * pick + capacity fit happen in [FarmPlanner]) and then returns a typed,
     * honest [FarmSessionStatus.FAILED] instead of pretending to open.
     */
    DIRECT_OFFER,
}

/** Terminal status of one farm session attempt. */
enum class FarmSessionStatus {
    /** Channel open + turns dispatched (gateway bought); allowance not yet confirmed. */
    OPENED,

    /** The 4-turn work is covered (allowance satisfied); voucher delta not visible yet. */
    TURNS_DONE,

    /** Voucher ledger delta banked — the session earned real FLOP. */
    SETTLED,

    /** Terminal failure (transport, HTTP, allowance timeout, DIRECT_OFFER). */
    FAILED,

    /** No spend happened; pick the next candidate / retry later. */
    SKIPPED,
}

/**
 * The complete, honest record of one farm session attempt — every field is
 * reported to the caller (task/shooter) which logs and notifies it.
 */
data class FarmSessionResult(
    val status: FarmSessionStatus,
    /** Room row id of the recorded SessionEntity (null when nothing was opened). */
    val sessionId: Long?,
    /** Live G_n covered by the attempt (GN_PER_SESSION once the turns are done). */
    val gnTotal: Long,
    /** Voucher the attempt earned (banked delta) or should earn (estimate). */
    val voucherFlop: Double,
    /** Human-readable English outcome sentence (doubles as the log line). */
    val message: String,
)

/**
 * Runs ONE farm session end-to-end (playbook `offer-4turn-parallel`).
 *
 * This class is the SINGLE WRITER of farm session/escrow rows: it records the
 * [com.secretarrow.flap.core.data.db.SessionEntity] and the
 * `SESSION_ESCROW` [com.secretarrow.flap.core.data.db.TransactionEntity] so
 * every real spend is booked exactly once no matter whether the caller is
 * [FarmStrategyTask] or [FarmShooter]. The task layer adds automation-log and
 * notification entries on top.
 *
 * Steps:
 *  1. **Budget gate** — [SpendingGuard.checkApproval] for the full 3.2 FLOP
 *     shot budget (escrow 0.5 + open fee ~2.6) BEFORE any spend; refusal →
 *     [FarmSessionStatus.SKIPPED] with the guard reason (no spend).
 *  2. **Open + turns** — under the [SpendLock], `MeshApi.buySession` with the
 *     FarmMath escrow and the 4 × 256 token budget (see [ChannelMode]
 *     honesty notes — the gateway bundles the turns into the purchase).
 *  3. **Allowance wait** — polls `MeshApi.live().head` until
 *     `G_n ≤ cap × elapsedBlocks` (cap from the planner's capacity
 *     snapshot), 30 min cap. `cap ≤ 0` (unknown) or an unreadable head does
 *     NOT block — the session is real either way and settlement evidence is
 *     the next gate.
 *  4. **Settlement evidence** — voucher ledger delta
 *     `live total − voucherDao.lastConfirmedTotal` (the same evidence rule
 *     SettlementCheckTask uses); `delta ≥ 1e-6` banks a CONFIRMED voucher
 *     row, marks the session SETTLED and returns the real earned amount.
 *     No delta yet → [FarmSessionStatus.TURNS_DONE] (SettlementCheckTask
 *     banks it later); missing summary → also TURNS_DONE, honestly.
 *
 * Cooperative close: the flopmesh gateway exposes NO close endpoint
 * (MeshApi surface = miners/offers/live/buySession/voucherSummary, verified
 * by grep) — on the mesh path the miner closes on-chain, so the ledger delta
 * IS the settlement proof. The playbook's explicit close call only exists on
 * the DIRECT_OFFER path (not implementable this wave).
 *
 * Failure matrix (playbook §7, mapped to the gateway reality):
 *  - guard refusal → SKIPPED (no spend);
 *  - HTTP 404/501 → SKIPPED (gateway down is a normal testnet state);
 *  - body `OfferNonceUsed` → SKIPPED (pick the next candidate);
 *  - body `MinerCapacityFullyReserved` → SKIPPED (pick the next candidate);
 *  - body `deadline exceeded` → FAILED without a re-buy: the gateway bundles
 *    the turns into the paid purchase, so a second buy would double-spend —
 *    the honest salvage is the on-channel escrow expiry refund (documented
 *    in the message; the DIRECT path's turn-retry ×2 does not apply here);
 *  - transport error (code −1) → FAILED;
 *  - allowance timeout → FAILED with the refund-expected note (the channel
 *    expires cooperatively on-chain and returns the unused escrow);
 *  - `SettlementExceedsCalibrationCap` only surfaces on the DIRECT settle
 *    call — on the gateway path the equivalent state (delta not yet visible)
 *    maps to TURNS_DONE and re-checks later instead of blocking.
 */
@Singleton
class SessionRunner
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val spendingGuard: SpendingGuard,
        private val spendLock: SpendLock,
        private val sessionDao: SessionDao,
        private val transactionDao: TransactionDao,
        private val voucherDao: VoucherDao,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        /**
         * Runs one session for [walletAddress] against [candidate].
         *
         * @param mode channel mode; MESH_GATEWAY is the live path, DIRECT_OFFER
         *   returns the typed honest not-implemented error.
         * @param promptText unique real-work prompt (the caller forges it).
         */
        suspend fun runOneSession(
            walletAddress: String,
            candidate: FarmCandidate,
            mode: ChannelMode,
            promptText: String,
        ): FarmSessionResult =
            withContext(io) {
                if (mode == ChannelMode.DIRECT_OFFER) {
                    return@withContext directOfferUnavailable(candidate)
                }

                // (1) Budget gate — 3.2 FLOP covers escrow 0.5 + fee ~2.6.
                val decision =
                    spendingGuard.checkApproval(
                        walletAddress = walletAddress,
                        plannedFlop = FarmMath.SHOT_BUDGET_DIVISOR,
                        caps = SpendCaps(minReserveFlop = DEFAULT_MIN_RESERVE_FLOP),
                    )
                if (!decision.approved) {
                    return@withContext skipped("spending guard refused: ${decision.reason}")
                }

                val opId = spendingGuard.newOpId("farm")

                // (2) Open + turns — one gateway call IS the session (see KDoc).
                val response =
                    spendLock.withLock {
                        meshApi.buySession(
                            address = walletAddress,
                            offerId = candidate.offerId,
                            maxFlop = FarmMath.SESSION_ESCROW_FLOP,
                            model = FarmMath.QWEN3_14B_MODEL,
                            maxTokens = FarmMath.TURNS * TOKENS_PER_TURN,
                            prompt = promptText,
                        )
                    }

                mapOpenFailure(response)?.let { return@withContext it(candidate) }

                val now = System.currentTimeMillis()
                val sessionId =
                    sessionDao.insert(
                        InferenceSession(
                            offerId = candidate.offerId,
                            minerAddress = candidate.miner,
                            model = FarmMath.QWEN3_14B_MODEL,
                            promptChars = promptText.length,
                            maxTokens = FarmMath.TURNS * TOKENS_PER_TURN,
                            escrowFlop = FarmMath.SESSION_ESCROW_FLOP,
                            status = SessionStatus.RUNNING,
                            boughtAtEpochMs = now,
                        ).toEntity(),
                    )
                transactionDao.insert(
                    TransactionRecord(
                        kind = TxKind.SESSION_ESCROW,
                        direction = Direction.OUTBOUND,
                        address = walletAddress,
                        counterparty = candidate.miner,
                        amountFlop = FarmMath.SESSION_ESCROW_FLOP,
                        chainStatus = "Submitted",
                        submittedAtEpochMs = now,
                        note = "farm offer ${candidate.offerId} op $opId",
                    ).toEntity(),
                )

                // (3) Allowance wait — G_n ≤ cap × elapsed blocks, 30 min cap.
                if (!waitForAllowance(candidate.cap)) {
                    updateSession(sessionId) { it.copy(status = SessionStatus.FAILED.name) }
                    return@withContext FarmSessionResult(
                        status = FarmSessionStatus.FAILED,
                        sessionId = sessionId,
                        gnTotal = FarmMath.GN_PER_SESSION,
                        voucherFlop = 0.0,
                        message =
                            "allowance timeout after ${ALLOWANCE_TIMEOUT_MS / 60_000} min on miner " +
                                "${short(candidate.miner)}: escrow refund expected (the channel expires " +
                                "cooperatively on-chain and returns the unused escrow)",
                    )
                }

                // (4) Settlement evidence — live voucher delta vs the banked total.
                val delta = voucherDelta(walletAddress)
                if (delta != null && delta >= MIN_DELTA_FLOP) {
                    updateSession(sessionId) {
                        it.copy(
                            status = SessionStatus.SETTLED.name,
                            settledAtEpochMs = System.currentTimeMillis(),
                            voucherDeltaFlop = delta,
                            verified = true,
                        )
                    }
                    voucherDao.insert(
                        com.secretarrow.flap.automation.model
                            .VoucherRecord(
                                address = walletAddress,
                                status = com.secretarrow.flap.automation.model.VoucherStatus.CONFIRMED,
                                amountFlop = delta,
                                sessionId = sessionId,
                                seenAtEpochMs = System.currentTimeMillis(),
                                confirmedAtEpochMs = System.currentTimeMillis(),
                                note = "farm settlement of offer ${candidate.offerId}",
                            ).toEntity(),
                    )
                    FarmSessionResult(
                        status = FarmSessionStatus.SETTLED,
                        sessionId = sessionId,
                        gnTotal = FarmMath.GN_PER_SESSION,
                        voucherFlop = delta,
                        message =
                            "session settled: +$delta FLOP voucher " +
                                "(G_n ${FarmMath.GN_PER_SESSION}, miner ${short(candidate.miner)})",
                    )
                } else {
                    updateSession(sessionId) { it.copy(status = SessionStatus.RUNNING.name) }
                    val estimate = FarmMath.voucherFlop(FarmMath.SESSION_ESCROW_FLOP, FarmMath.GN_PER_SESSION)
                    FarmSessionResult(
                        status = FarmSessionStatus.TURNS_DONE,
                        sessionId = sessionId,
                        gnTotal = FarmMath.GN_PER_SESSION,
                        voucherFlop = estimate,
                        message =
                            "turns done, allowance satisfied (G_n ${FarmMath.GN_PER_SESSION}); " +
                                "voucher delta not visible yet — settlement check will bank it " +
                                "(estimated $estimate FLOP)",
                    )
                }
            }

        // ------------------------------------------------------------------
        // Failure mapping (playbook §7 → gateway reality)
        // ------------------------------------------------------------------

        /**
         * Maps the gateway response to a terminal failure producer, or null when
         * the open succeeded. 404/501 = gateway down (skip); nonce/capacity
         * rejections = skip with the next-candidate hint; transport errors and
         * other HTTP codes = FAILED.
         */
        private fun mapOpenFailure(response: MeshSessionResult): ((FarmCandidate) -> FarmSessionResult)? {
            if (response.ok && response.code == 200) return null
            return when {
                response.code == 404 || response.code == 501 ->
                    { c -> skipped("session gateway unavailable (http ${response.code})") }
                response.body.contains("OfferNonceUsed", ignoreCase = true) ->
                    { c -> skipped("offer nonce already used (offer ${c.offerId}) — pick the next candidate") }
                response.body.contains("MinerCapacityFullyReserved", ignoreCase = true) ->
                    { c -> skipped("miner ${short(c.miner)} capacity fully reserved — pick the next candidate") }
                response.body.contains("deadline", ignoreCase = true) ->
                    { c ->
                        failedSessionless(
                            "deadline exceeded on miner ${short(c.miner)}: the gateway bundles the turns into " +
                                "the paid purchase, so a re-buy would double-spend — the unused escrow is " +
                                "salvaged by the on-chain channel expiry refund",
                        )
                    }
                response.code == -1 ->
                    { _ -> failedSessionless("transport error: ${response.body.take(120)}") }
                else ->
                    { _ -> failedSessionless("open failed (http ${response.code}): ${response.body.take(120)}") }
            }
        }

        /**
         * Polls `live().head` until the allowance rule holds or the 30-minute
         * budget ends. `cap ≤ 0` (cap unknown) and an unreadable head never
         * block: the session is real and settlement evidence decides next.
         */
        private suspend fun waitForAllowance(cap: Long): Boolean {
            if (cap <= 0) return true
            val startHead = currentHead() ?: return true
            return withTimeoutOrNull(ALLOWANCE_TIMEOUT_MS) {
                var head = currentHead()
                while (head == null || !FarmMath.allowanceSatisfied(FarmMath.GN_PER_SESSION, cap, (head - startHead).coerceAtLeast(0))) {
                    delay(POLL_INTERVAL_MS)
                    head = currentHead()
                }
                true
            } ?: false
        }

        /** Live chain head, or null when the indexer is momentarily unreachable. */
        private suspend fun currentHead(): Long? =
            try {
                meshApi.live().head
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }

        /**
         * Live voucher delta versus the last banked CONFIRMED total (the same
         * evidence rule SettlementCheckTask uses), or null when the summary is
         * unavailable — never a guessed number.
         */
        private suspend fun voucherDelta(address: String): Double? {
            val summary =
                try {
                    meshApi.voucherSummary(address)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                } ?: return null
            val before = voucherDao.lastConfirmedTotal(address) ?: 0.0
            return summary.totalFlop - before
        }

        /** Applies [transform] to the session row if it still exists. */
        private suspend fun updateSession(
            sessionId: Long,
            transform: (com.secretarrow.flap.core.data.db.SessionEntity) -> com.secretarrow.flap.core.data.db.SessionEntity,
        ) {
            sessionDao.get(sessionId)?.let { sessionDao.upsert(transform(it)) }
        }

        /** The honest DIRECT_OFFER stub: real gates ran in the planner; typed error here. */
        private fun directOfferUnavailable(candidate: FarmCandidate): FarmSessionResult =
            failedSessionless(
                "DIRECT_OFFER requires StandingOffer SCALE codec not yet in the Android core " +
                    "(miner ${short(candidate.miner)} endpoints are live but need a channel session key)",
            )

        private fun skipped(reason: String): FarmSessionResult =
            FarmSessionResult(
                status = FarmSessionStatus.SKIPPED,
                sessionId = null,
                gnTotal = 0,
                voucherFlop = 0.0,
                message = reason,
            )

        private fun failedSessionless(reason: String): FarmSessionResult =
            FarmSessionResult(
                status = FarmSessionStatus.FAILED,
                sessionId = null,
                gnTotal = 0,
                voucherFlop = 0.0,
                message = reason,
            )

        private fun short(address: String): String = if (address.length <= 13) address else "${address.take(6)}…${address.takeLast(6)}"

        private companion object {
            /** 4 turns × 256 tokens — the preset's measured budget. */
            const val TOKENS_PER_TURN = 256

            /** Wallet floor for the farm (the TaskConfig default of spending tasks). */
            const val DEFAULT_MIN_RESERVE_FLOP = 1.0

            /** Allowance wait cap: 30 min (playbook: need ≈ 521 blocks ≈ 9 min + lag). */
            const val ALLOWANCE_TIMEOUT_MS = 30 * 60 * 1000L

            /** Chain-head poll during the allowance wait — 10 s (the app-wide fastest cadence). */
            const val POLL_INTERVAL_MS = 10_000L

            /** Wei-scale voucher movement that counts as a real ledger delta. */
            const val MIN_DELTA_FLOP = 0.000001
        }
    }
