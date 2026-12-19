package com.secretarrow.flap.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Thorough tests for the pure UI formatting helpers. All assertions document
 * the exact behavior the screens rely on.
 */
class UiFormattingTest {
    // ------------------------------------------------------------------
    // formatFlop
    // ------------------------------------------------------------------

    @Test
    fun `formatFlop keeps 4 significant decimals for sub-1 amounts`() {
        assertEquals("0.1501 FLOP", UiFormatting.formatFlop(0.15006248))
    }

    @Test
    fun `formatFlop groups thousands and trims zeros`() {
        assertEquals("1,234.5 FLOP", UiFormatting.formatFlop(1234.5))
    }

    @Test
    fun `formatFlop formats plain integers without decimals`() {
        assertEquals("10 FLOP", UiFormatting.formatFlop(10.0))
    }

    @Test
    fun `formatFlop renders zero as bare zero`() {
        assertEquals("0 FLOP", UiFormatting.formatFlop(0.0))
    }

    @Test
    fun `formatFlop never uses scientific notation for tiny values`() {
        val out = UiFormatting.formatFlop(0.0000123456)
        assert(!out.contains("E") && !out.contains("e")) { "scientific notation leaked: $out" }
        // Dust below the 4-decimal window keeps 6 decimals instead of lying "0".
        assertEquals("0.000012 FLOP", out)
    }

    @Test
    fun `formatFlop keeps 3 decimals for amounts between 1 and 100`() {
        assertEquals("12.346 FLOP", UiFormatting.formatFlop(12.3456))
    }

    @Test
    fun `formatFlop keeps 2 decimals for hundreds`() {
        assertEquals("123.46 FLOP", UiFormatting.formatFlop(123.456))
    }

    @Test
    fun `formatFlop keeps 1 decimal for thousands`() {
        assertEquals("1,234.6 FLOP", UiFormatting.formatFlop(1234.56))
    }

    @Test
    fun `formatFlop handles very large amounts with grouping`() {
        assertEquals("1,234,567.9 FLOP", UiFormatting.formatFlop(1_234_567.89))
    }

    @Test
    fun `formatFlop degrades gracefully for non-finite input`() {
        assertEquals("— FLOP", UiFormatting.formatFlop(Double.NaN))
        assertEquals("— FLOP", UiFormatting.formatFlop(Double.POSITIVE_INFINITY))
    }

    @Test
    fun `formatFlop rounds half away from zero for display`() {
        assertEquals("0.1501 FLOP", UiFormatting.formatFlop(0.150051))
    }

    // ------------------------------------------------------------------
    // formatAge
    // ------------------------------------------------------------------

    private val now = 1_700_000_000_000L

    @Test
    fun `formatAge under one minute is just now`() {
        assertEquals("just now", UiFormatting.formatAge(now - 59_000L, now))
        assertEquals("just now", UiFormatting.formatAge(now, now))
    }

    @Test
    fun `formatAge minutes boundary`() {
        assertEquals("1m ago", UiFormatting.formatAge(now - 60_000L, now))
        assertEquals("59m ago", UiFormatting.formatAge(now - 59 * 60_000L, now))
    }

    @Test
    fun `formatAge hours boundary`() {
        assertEquals("1h ago", UiFormatting.formatAge(now - 3_600_000L, now))
        assertEquals("23h ago", UiFormatting.formatAge(now - 23 * 3_600_000L, now))
    }

    @Test
    fun `formatAge days`() {
        assertEquals("1d ago", UiFormatting.formatAge(now - 24 * 3_600_000L, now))
        assertEquals("2d ago", UiFormatting.formatAge(now - 2 * 86_400_000L, now))
    }

    @Test
    fun `formatAge future timestamps read as just now`() {
        assertEquals("just now", UiFormatting.formatAge(now + 5_000L, now))
    }

    // ------------------------------------------------------------------
    // formatCountdown (relative "in 42m")
    // ------------------------------------------------------------------

    @Test
    fun `countdown due now for past or imminent targets`() {
        assertEquals("due now", UiFormatting.formatCountdown(now - 10_000L, now))
        assertEquals("due now", UiFormatting.formatCountdown(now, now))
    }

    @Test
    fun `countdown seconds`() {
        assertEquals("in 42s", UiFormatting.formatCountdown(now + 42_000L, now))
    }

    @Test
    fun `countdown minutes`() {
        assertEquals("in 42m", UiFormatting.formatCountdown(now + 42 * 60_000L, now))
        assertEquals("in 1m", UiFormatting.formatCountdown(now + 60_000L, now))
    }

    @Test
    fun `countdown hours and minutes`() {
        assertEquals("in 3h 5m", UiFormatting.formatCountdown(now + (3 * 3_600 + 5 * 60) * 1_000L, now))
    }

    @Test
    fun `countdown days and hours`() {
        assertEquals("in 2d 4h", UiFormatting.formatCountdown(now + (2 * 86_400 + 4 * 3_600) * 1_000L, now))
    }

    // ------------------------------------------------------------------
    // shortenAddress
    // ------------------------------------------------------------------

    @Test
    fun `shortenAddress preserves first 3 and last 4 characters`() {
        val address = "5GrwvaJSiuBh7mPWvNfX6HmA2VrL9GHvTaQWJ3Ltm6D5U8Qv"
        val short = UiFormatting.shortenAddress(address)
        // First 3 + middle ellipsis + last 4, per the UI contract.
        assertEquals("5Gr…U8Qv", short)
        assertEquals(address.take(3), "5Gr")
        assertEquals(address.takeLast(4), "U8Qv")
    }

    @Test
    fun `shortenAddress leaves short values untouched`() {
        assertEquals("5Gx", UiFormatting.shortenAddress("5Gx"))
        assertEquals("12345678", UiFormatting.shortenAddress("12345678"))
    }

    // ------------------------------------------------------------------
    // shortenHash
    // ------------------------------------------------------------------

    @Test
    fun `shortenHash truncates long hex hashes`() {
        val hash = "0x" + "ab".repeat(32)
        val short = UiFormatting.shortenHash(hash)
        assertEquals(10 + 1 + 8, short.length)
        assertEquals(hash.take(10), short.take(10))
        assertEquals(hash.takeLast(8), short.takeLast(8))
    }

    // ------------------------------------------------------------------
    // level mapping (levelColor input)
    // ------------------------------------------------------------------

    @Test
    fun `levelOf maps the four automation log levels`() {
        assertEquals(UiFormatting.LogLevel.OK, UiFormatting.levelOf("OK"))
        assertEquals(UiFormatting.LogLevel.INFO, UiFormatting.levelOf("INFO"))
        assertEquals(UiFormatting.LogLevel.WARN, UiFormatting.levelOf("WARN"))
        assertEquals(UiFormatting.LogLevel.ERROR, UiFormatting.levelOf("ERROR"))
    }

    @Test
    fun `levelOf is case-insensitive and defaults unknown to INFO`() {
        assertEquals(UiFormatting.LogLevel.OK, UiFormatting.levelOf("ok"))
        assertEquals(UiFormatting.LogLevel.ERROR, UiFormatting.levelOf("error"))
        assertEquals(UiFormatting.LogLevel.INFO, UiFormatting.levelOf("whatever"))
        assertEquals(UiFormatting.LogLevel.INFO, UiFormatting.levelOf(""))
    }

    @Test
    fun `ok and error levels are distinct for color mapping`() {
        assertNotEquals(UiFormatting.levelOf("OK"), UiFormatting.levelOf("ERROR"))
        assertNotEquals(
            UiFormatting.levelOf("OK").hashCode(),
            UiFormatting.levelOf("ERROR").hashCode(),
        )
        val all = UiFormatting.LogLevel.entries
        assertEquals(4, all.size)
        assertEquals(4, all.distinct().size)
    }
}
