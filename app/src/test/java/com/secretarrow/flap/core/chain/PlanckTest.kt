package com.secretarrow.flap.core.chain

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** planckToFlopString table (python3-verified, same table as the Rust core). */
class PlanckTest {
    private fun p(value: Long) = BigInteger.valueOf(value)

    private val cases =
        listOf(
            (BigInteger.ZERO to "0"),
            (BigInteger.ONE to "0"), // dust below 6 dp truncates to the whole part
            (p(1_000_000_000_000_000_000L) to "1"),
            (p(150_000_000_000_000_000L) to "0.15"), // sanity on the 18-decimal scale
            (p(1).multiply(BigInteger("1500000000000000000")) to "1.5"),
            (BigInteger("1623456789012345678") to "1.623456"),
            (BigInteger("123456789012345678") to "0.123456"),
            (p(100_000_000_000_000_000L) to "0.1"),
            (p(500_000_000_000_000_000L) to "0.5"),
            (BigInteger("1000500000000000000") to "1.0005"),
            (BigInteger("1234567890000000000") to "1.234567"),
            (BigInteger("123456789000000000000") to "123.456789"),
            (BigInteger("1000000000000000001") to "1"), // frac 000000 → whole part only
            (BigInteger("2700000000000000000") to "2.7"),
            (BigInteger("75907110919971123336661901") to "75907110.919971"), // live faucet fixture
        )

    @Test
    fun `planck formatting table matches the python reference`() {
        cases.forEach { (planck, expected) ->
            assertEquals("planck=$planck", expected, planckToFlopString(planck))
        }
    }

    @Test
    fun `flopStringToPlanck inverts the formatting`() {
        assertEquals(BigInteger("1500000000000000000"), flopStringToPlanck("1.5"))
        assertEquals(BigInteger("1500000000000000000"), flopStringToPlanck("1.500000"))
        assertEquals(BigInteger.ZERO, flopStringToPlanck("0"))
        assertEquals(p(1), flopStringToPlanck("0.000000000000000001"))
        assertEquals(p(-1), flopStringToPlanck("-0.000000000000000001"))
        // The 6dp display string loses sub-micro precision by design.
        assertEquals(BigInteger("75907110919971000000000000"), flopStringToPlanck("75907110.919971"))
    }

    @Test
    fun `invalid amounts are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { flopStringToPlanck("") }
        assertThrows(IllegalArgumentException::class.java) { flopStringToPlanck("1.2.3") }
        assertThrows(IllegalArgumentException::class.java) { flopStringToPlanck("abc") }
    }
}
