package com.secretarrow.flap.farm

import com.secretarrow.flap.engine.farm.FarmMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FarmMath] coverage against the live-measured playbook numbers
 * (`offer-4turn-parallel`, verified 2026-12-18): G_n per turn/session, the
 * voucher conversion, the need/fit rules, the allowance rule and the shots
 * budget.
 */
class FarmMathTest {
    @Test
    fun `gn per session is four measured turns`() {
        assertEquals(1_875_781L, FarmMath.GN_PER_TURN)
        assertEquals(4, FarmMath.TURNS)
        assertEquals(7_503_124L, FarmMath.GN_PER_SESSION)
    }

    @Test
    fun `voucher is min of escrow and gn times conversion`() {
        // Playbook: 4 turns → G_n 7.503.124 × 2e-8 = 0.15006248 FLOP
        // (displayed as 0.1501 at 4 dp) at the standard 0.5 escrow.
        assertEquals(FarmMath.GN_PER_SESSION * FarmMath.GN_TO_FLOP, FarmMath.sessionVoucherFlop(), 1e-12)
        // A tiny escrow caps the voucher below the G_n term.
        assertEquals(0.01, FarmMath.voucherFlop(escrowFlop = 0.01, gn = FarmMath.GN_PER_SESSION), 1e-12)
        // Zero G_n earns nothing regardless of escrow.
        assertEquals(0.0, FarmMath.voucherFlop(escrowFlop = 0.5, gn = 0), 1e-12)
    }

    @Test
    fun `gn formula reproduces the measured turn`() {
        // prompt 40.367 + output 256 ≈ 40.623 tokens → 1.875.781 G_n.
        assertEquals(1_875_781.0, FarmMath.gnForTokens(40_623), 5_000.0)
        // The work-order prompt size both compute lanes calibrate against.
        assertEquals(40_367L, FarmMath.WORK_ORDER_PROMPT_TOKENS)
    }

    @Test
    fun `need blocks is ceil of gn over rate`() {
        // Playbook example: cap/rate 14.423 → 521 blocks for 4 turns.
        assertEquals(521L, FarmMath.needBlocks(FarmMath.GN_PER_SESSION, rate = 14_423))
        // Ceil, not floor.
        assertEquals(2L, FarmMath.needBlocks(gn = 15, rate = 10))
        // A zero rate never fits (need is unbounded).
        assertEquals(Long.MAX_VALUE, FarmMath.needBlocks(gn = 1, rate = 0))
    }

    @Test
    fun `fit rule requires free rate and duration headroom`() {
        // The playbook fit: free ≥ rate && need ≤ 0.6 × maxDuration.
        assertTrue(
            FarmMath.fits(free = 20_000, rate = 14_423, need = 521, maxDuration = 3600),
        )
        // free < rate → no fit even with endless duration.
        assertFalse(
            FarmMath.fits(free = 10_000, rate = 14_423, need = 521, maxDuration = 3600),
        )
        // need > 0.6 × duration → no fit (521 > 0.6 × 800 = 480).
        assertFalse(
            FarmMath.fits(free = 20_000, rate = 14_423, need = 521, maxDuration = 800),
        )
        // Zero rate never fits.
        assertFalse(FarmMath.fits(free = 20_000, rate = 0, need = 0, maxDuration = 3600))
    }

    @Test
    fun `allowance rule is gn le cap times elapsed`() {
        // cap 14.423 × 520 elapsed = 7.499.960 < 7.503.124 → not yet.
        assertFalse(FarmMath.allowanceSatisfied(gn = 7_503_124, cap = 14_423, elapsedBlocks = 520))
        // 521 elapsed = 7.514.383 ≥ 7.503.124 → satisfied (the playbook's 521).
        assertTrue(FarmMath.allowanceSatisfied(gn = 7_503_124, cap = 14_423, elapsedBlocks = 521))
        // Zero cap can never satisfy.
        assertFalse(FarmMath.allowanceSatisfied(gn = 1, cap = 0, elapsedBlocks = 1_000_000))
    }

    @Test
    fun `shots floor divides the balance by the budget divisor`() {
        assertEquals(3, FarmMath.shotsFor(10.0)) // floor(10 / 3.2) = 3
        assertEquals(1, FarmMath.shotsFor(3.2))
        assertEquals(0, FarmMath.shotsFor(3.19))
        assertEquals(0, FarmMath.shotsFor(0.0))
        assertEquals(0, FarmMath.shotsFor(-5.0))
    }

    @Test
    fun `session cost and plan estimates are consistent`() {
        assertEquals(3.1, FarmMath.SESSION_COST_FLOP, 1e-9)
        assertEquals(0.5, FarmMath.SESSION_ESCROW_FLOP, 1e-9)
        assertEquals(3.2, FarmMath.SHOT_BUDGET_DIVISOR, 1e-9)
    }
}
