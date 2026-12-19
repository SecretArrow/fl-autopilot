package com.secretarrow.flap.core.util

import java.math.BigDecimal
import java.time.Instant

/**
 * Small, side-effect-free formatting helpers shared by every feature screen.
 * All parsing is defensive: malformed input degrades to a safe value instead
 * of throwing.
 */
object Formatters {
    /**
     * Airdrop snapshot target: 2027-02-28T00:00Z ("~late Feb 2027", genesis Q1 2027).
     * Stable UTC constant so the countdown never shifts with the device time zone.
     */
    val snapshotTargetEpochMs: Long = Instant.parse("2027-02-28T00:00:00Z").toEpochMilli()

    fun epochOfNow(): Long = System.currentTimeMillis()

    /** Whole days between now and [epochMs]; never negative. */
    fun daysUntil(epochMs: Long): Long = ((epochMs - epochOfNow()) / DAY_MS).coerceAtLeast(0L)

    /** Compact human countdown, e.g. "82d 4h", "6h 12m" or "30s". */
    fun formatCountdown(msRemaining: Long): String {
        if (msRemaining <= 0L) return "0s"
        val totalSeconds = msRemaining / 1_000L
        val days = totalSeconds / 86_400L
        val hours = (totalSeconds % 86_400L) / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            days > 0L -> "${days}d ${hours}h"
            hours > 0L -> "${hours}h ${minutes}m"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    /**
     * Formats a decimal FLOP amount for display: parses safely, trims trailing
     * zeros and adds grouping separators. "1234.500" -> "1,234.5", "0" -> "0",
     * malformed or blank input -> "0".
     */
    fun formatFlop(value: String): String {
        val decimal = runCatching { BigDecimal(value.trim()) }.getOrNull() ?: BigDecimal.ZERO
        val plain = decimal.stripTrailingZeros().toPlainString()
        val sign = if (plain.startsWith("-")) "-" else ""
        val unsigned = if (sign.isEmpty()) plain else plain.substring(1)
        val (intPart, fracPart) = unsigned.split(".").let { it[0] to it.getOrElse(1) { "" } }
        val grouped =
            intPart
                .reversed()
                .chunked(3)
                .joinToString(",")
                .reversed()
        return if (fracPart.isEmpty()) sign + grouped else "$sign$grouped.$fracPart"
    }

    /** "5CcDr5…ttgXtw": keeps six characters on each side of an SS58 address. */
    fun shortenAddress(address: String): String = if (address.length <= 13) address else "${address.take(6)}…${address.takeLast(6)}"

    /** Compact relative time for activity entries: "just now", "12m ago", "3h ago", "5d ago". */
    fun formatRelativeTime(epochMs: Long): String {
        val delta = epochOfNow() - epochMs
        if (delta < 60_000L) return "just now"
        val minutes = delta / 60_000L
        if (minutes < 60L) return "${minutes}m ago"
        val hours = minutes / 60L
        if (hours < 24L) return "${hours}h ago"
        return "${hours / 24L}d ago"
    }

    private const val DAY_MS = 86_400_000L
}
