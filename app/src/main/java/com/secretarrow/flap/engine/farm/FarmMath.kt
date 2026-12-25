package com.secretarrow.flap.engine.farm

import kotlin.math.ceil
import kotlin.math.min

/**
 * Pure math of the playbook `offer-4turn-parallel` preset (live-verified
 * 2026-12-18; see upload/offer-4turn-parallel.md). No I/O — every constant
 * below is taken verbatim from the measured sessions and is unit-tested.
 *
 * Live-verified numbers (Qwen3-14B, prompt11 40.367 tokens, max_tokens 256):
 *  - one turn N = 40.623 tokens → 1.875.781 G_n;
 *  - 4 turns → 7.503.124 G_n, voucher 0.1501 FLOP, minerPaid 0.425;
 *  - escrow 0.5 FLOP + fee ~2.6 (mult ~94x) ≈ 3.1 FLOP per session;
 *  - allowance: G_n ≤ cap × elapsed blocks (need = ceil(G_n / rate), cap 14.423
 *    → 521 blocks for 4 turns).
 */
object FarmMath {
    /** Qwen3-14B model hash (the mailbox `model` query parameter). */
    const val QWEN3_14B_MODEL_HASH: String =
        "0x4f8fcb1427199f8eaeaab751b6df123366a5792d021a695223c2c78e9e2634ce"

    /** Qwen3-14B model id sent to miner inference endpoints. */
    const val QWEN3_14B_MODEL: String = "qwen/qwen3-14b"

    /**
     * Qwen3-14B active-parameter count used by the effective-FLOP formula.
     * Calibrated so the formula reproduces the measured 1.875.781 G_n per
     * turn at N = 40.623 (playbook §11).
     */
    const val QWEN3_14B_ACTIVE_PARAMS: Double = 14.8e9

    /** Qwen3-14B attention dimension × layer count product (d_attn × n_layer). */
    const val QWEN3_14B_ATTN_DIM_TIMES_LAYERS: Double = 5120.0 * 40.0

    /** Measured per-turn G_n at prompt 40.367 + output 256 tokens. */
    const val GN_PER_TURN: Long = 1_875_781L

    /**
     * The playbook's live-verified work-order PROMPT size (40.367 tokens;
     * with the 256-token turn budget that is the 40.623-token G_n calibration
     * of [GN_PER_TURN]). The voucher formula `min(paid, G_n × 2e-8)` is
     * linear-ish in total tokens, so the single-session inference lane forges
     * its prompts to the LARGEST work order the gateway accepts — this
     * constant is the shared calibration reference for both lanes.
     */
    const val WORK_ORDER_PROMPT_TOKENS: Long = 40_367L

    /** The preset's turn count — the proven sweet spot (5+ unproven). */
    const val TURNS: Int = 4

    /** Total G_n of one 4-turn session (4 × 1.875.781). */
    const val GN_PER_SESSION: Long = GN_PER_TURN * TURNS

    /** Escrow of one farm session (playbook §2). */
    const val SESSION_ESCROW_FLOP: Double = 0.5

    /** Total session cost incl. the ~2.6 FLOP open fee at market mult ~94x. */
    const val SESSION_COST_FLOP: Double = 3.1

    /** Budget divisor for the shot formula: shots = floor(balance / 3.2). */
    const val SHOT_BUDGET_DIVISOR: Double = 3.2

    /** Voucher conversion: voucher = min(escrow, G_n × 2e-8) FLOP. */
    const val GN_TO_FLOP: Double = 2e-8

    /** Mailbox gate: offers must ask minEscrow ≤ 0.5 FLOP (5e17 planck). */
    const val MAX_MIN_ESCROW_FLOP: Double = 0.5

    /** Mailbox gate: maxDuration must be ≥ 1200 blocks. */
    const val MIN_MAX_DURATION: Int = 1200

    /** Fit rule: need ≤ 0.6 × maxDuration (0.6 leaves room for turns + close). */
    const val DURATION_HEADROOM_RATIO: Double = 0.6

    /** Voucher of one session: min(escrow, G_n × 2e-8). */
    fun voucherFlop(
        escrowFlop: Double,
        gn: Long,
    ): Double = min(escrowFlop, gn * GN_TO_FLOP)

    /** Voucher of one standard 4-turn session at the standard 0.5 escrow. */
    fun sessionVoucherFlop(): Double = voucherFlop(SESSION_ESCROW_FLOP, GN_PER_SESSION)

    /** effectiveFlops = 2·P_act·N + 4·d_attn·n_layer·N(N+1)/2; G_n = flops/1e9. */
    fun gnForTokens(totalTokens: Long): Double {
        val n = totalTokens.toDouble()
        val flops = 2 * QWEN3_14B_ACTIVE_PARAMS * n + 4 * QWEN3_14B_ATTN_DIM_TIMES_LAYERS * n * (n + 1) / 2
        return flops / 1e9
    }

    /** Blocks a miner needs to cover [gn] at [rate] G_n per block: ceil(gn/rate). */
    fun needBlocks(
        gn: Long,
        rate: Long,
    ): Long = if (rate <= 0) Long.MAX_VALUE else ceil(gn.toDouble() / rate).toLong()

    /** The playbook fit test: free ≥ rate && need ≤ 0.6 × maxDuration. */
    fun fits(
        free: Long,
        rate: Long,
        need: Long,
        maxDuration: Int,
    ): Boolean = rate > 0 && free >= rate && need <= (maxDuration * DURATION_HEADROOM_RATIO).toLong()

    /** Allowance rule: G_n ≤ cap × elapsed blocks since open. */
    fun allowanceSatisfied(
        gn: Long,
        cap: Long,
        elapsedBlocks: Long,
    ): Boolean = cap > 0 && gn <= cap * elapsedBlocks

    /** shots = floor(balance / 3.2), leaving 0–1 FLOP buffer (playbook §6). */
    fun shotsFor(balanceFlop: Double): Int = (balanceFlop / SHOT_BUDGET_DIVISOR).toInt().coerceAtLeast(0)
}

/**
 * One candidate miner for a farm session, exactly the `fit4_out.json` row of
 * the playbook: `{miner, endpoint, rate, free, need, dur, fits}` sorted by
 * `need` ascending (smaller need = faster allowance = faster settle).
 */
data class FarmCandidate(
    val miner: String,
    val endpoint: String,
    val offerId: String,
    /** G_n per block the miner charges each new channel (reservation rate). */
    val rate: Long,
    /** Free capacity right now: cap − Σ unlapsed reservation rates. */
    val free: Long,
    /** Blocks needed to cover a full 4-turn session: ceil(7.503.124 / rate). */
    val need: Long,
    /** Largest still-live offer maxDuration for this miner (blocks). */
    val dur: Int,
    /** The playbook fit verdict. */
    val fits: Boolean,
    /** Miner burst cap in G_n per block (benchmarkBurstCaps). */
    val cap: Long = 0,
)

/**
 * The complete plan of one farm run: how many shots the balance affords and
 * which miners (in need order) would host them. Exposed as a StateFlow by
 * [FarmPlanner]; the Farm Dashboard screen (another wave) renders it.
 */
data class FarmPlan(
    val shots: Int,
    val balanceFlop: Double,
    val candidates: List<FarmCandidate>,
    val computedAtEpochMs: Long,
) {
    /** Total cost if every shot runs (shots × 3.1 FLOP). */
    val estimatedCostFlop: Double get() = shots * FarmMath.SESSION_COST_FLOP

    /** Total voucher if every shot settles (shots × 0.1501 FLOP). */
    val estimatedVoucherFlop: Double get() = shots * FarmMath.sessionVoucherFlop()

    /** Fitting candidates only, still in need order. */
    val fittingCandidates: List<FarmCandidate> get() = candidates.filter { it.fits }
}
