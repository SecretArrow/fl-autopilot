package com.secretarrow.flap.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The manual interval input (Tasks screen): a value like "10s" is directly
 * typeable — these tests lock the accepted forms and the round-trip with the
 * compact display format.
 */
class IntervalInputTest {
    @Test
    fun `plain numbers are seconds`() {
        assertEquals(10L, parseIntervalInput("10"))
        assertEquals(90L, parseIntervalInput("90 "))
    }

    @Test
    fun `unit suffixes scale the value`() {
        assertEquals(10L, parseIntervalInput("10s"))
        assertEquals(300L, parseIntervalInput("5m"))
        assertEquals(7_200L, parseIntervalInput("2h"))
        assertEquals(604_800L, parseIntervalInput("7d"))
    }

    @Test
    fun `case and surrounding whitespace are tolerated`() {
        assertEquals(300L, parseIntervalInput(" 5M "))
        assertEquals(3_600L, parseIntervalInput("1H"))
    }

    @Test
    fun `invalid input is rejected as null`() {
        assertNull(parseIntervalInput(""))
        assertNull(parseIntervalInput("   "))
        assertNull(parseIntervalInput("abc"))
        assertNull(parseIntervalInput("10x"))
        assertNull(parseIntervalInput("-5s"))
        assertNull(parseIntervalInput("0s"))
        assertNull(parseIntervalInput("1.5h"))
        assertNull(parseIntervalInput("999999999999999999999d"))
    }

    @Test
    fun `format and parse round-trip`() {
        listOf(10L, 45L, 300L, 900L, 3_600L, 7_200L, 86_400L, 604_800L).forEach { seconds ->
            assertEquals(seconds, parseIntervalInput(formatInterval(seconds)))
        }
    }

    @Test
    fun `formatInterval renders compact units`() {
        assertEquals("10s", formatInterval(10L))
        assertEquals("5m", formatInterval(300L))
        assertEquals("90s", formatInterval(90L))
        assertEquals("2h", formatInterval(7_200L))
        assertEquals("7d", formatInterval(604_800L))
        assertEquals("1d", formatInterval(86_400L))
    }
}
