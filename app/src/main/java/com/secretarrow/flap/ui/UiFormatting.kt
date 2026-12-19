package com.secretarrow.flap.ui

import java.util.Locale

/**
 * Pure, unit-testable formatting helpers for the UI wave. No Compose or
 * Android dependencies on purpose: everything here must run in plain JVM
 * unit tests (see `ui/UiFormattingTest.kt`).
 */
object UiFormatting {
    /** One minute / hour / day in milliseconds. */
    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 86_400_000L

    /**
     * Formats a FLOP amount for display: 4-6 significant decimals, never
     * scientific notation, trailing zeros trimmed.
     *
     * Examples: 0.15006248 -> "0.1501 FLOP", 1234.5 -> "1,234.5 FLOP",
     * 0.0 -> "0 FLOP", 10.0 -> "10 FLOP", 0.0000123456 -> "0.000012 FLOP"
     * (non-zero dust never collapses to "0").
     */
    fun formatFlop(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "— FLOP"
        if (value == 0.0) return "0 FLOP"

        val abs = kotlin.math.abs(value)
        val rounded =
            when {
                abs >= 1000.0 -> kotlin.math.round(value * 10.0) / 10.0
                abs >= 100.0 -> kotlin.math.round(value * 100.0) / 100.0
                abs >= 1.0 -> kotlin.math.round(value * 1000.0) / 1000.0
                else -> {
                    val four = kotlin.math.round(value * 10_000.0) / 10_000.0
                    // Dust that vanishes at 4 decimals keeps 6 instead of lying "0".
                    if (four == 0.0) kotlin.math.round(value * 1_000_000.0) / 1_000_000.0 else four
                }
            }
        if (rounded == 0.0) return "0 FLOP"
        // Plain-string conversion avoids any scientific notation.
        val plain = String.format(Locale.US, "%.6f", rounded).trimEnd('0').trimEnd('.')
        val (intPart, fracPart) =
            if (plain.contains('.')) {
                plain.split('.').let { it[0] to it[1] }
            } else {
                plain to ""
            }
        val sign = if (intPart.startsWith("-")) "-" else ""
        val digits = if (sign.isEmpty()) intPart else intPart.substring(1)
        val grouped =
            digits
                .reversed()
                .chunked(3)
                .joinToString(",")
                .reversed()
        val number = if (fracPart.isEmpty()) "$sign$grouped" else "$sign$grouped.$fracPart"
        return "$number FLOP"
    }

    /**
     * Relative age of a past timestamp: "just now" (< 60 s), "5m ago",
     * "3h ago", "2d ago". Future timestamps (clock skew) read as "just now".
     */
    fun formatAge(
        epochMs: Long,
        nowMs: Long,
    ): String {
        val delta = nowMs - epochMs
        if (delta < MINUTE_MS) return "just now"
        val minutes = delta / MINUTE_MS
        if (minutes < 60L) return "${minutes}m ago"
        val hours = minutes / 60L
        if (hours < 24L) return "${hours}h ago"
        return "${hours / 24L}d ago"
    }

    /**
     * Relative countdown to a future timestamp: "in 42m", "in 3h 5m",
     * "in 2d 4h", "due now" when it is past or imminent (< 1 s).
     */
    fun formatCountdown(
        targetEpochMs: Long,
        nowMs: Long,
    ): String {
        val delta = targetEpochMs - nowMs
        if (delta <= 1_000L) return "due now"
        val totalSeconds = delta / 1_000L
        val days = totalSeconds / 86_400L
        val hours = (totalSeconds % 86_400L) / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            days > 0L -> "in ${days}d ${hours}h"
            hours > 0L -> "in ${hours}h ${minutes}m"
            minutes > 0L -> "in ${minutes}m"
            else -> "in ${seconds}s"
        }
    }

    /**
     * Middle-ellipsized SS58 address keeping the FIRST 3 and LAST 4
     * characters: "5G…8Qv". Short inputs (<= 8 chars) are returned unchanged.
     */
    fun shortenAddress(address: String): String = if (address.length <= 8) address else "${address.take(3)}…${address.takeLast(4)}"

    /**
     * Truncates a long hex hash for one-line display: first 10 + last 8
     * characters with a middle ellipsis. Short values pass through.
     */
    fun shortenHash(hash: String): String = if (hash.length <= 18 + 1) hash else "${hash.take(10)}…${hash.takeLast(8)}"

    /** Automation log severity levels rendered by the Activity screen. */
    enum class LogLevel { OK, INFO, WARN, ERROR }

    /** Maps a raw log level string to its enum (unknown values -> INFO). */
    fun levelOf(raw: String): LogLevel =
        when (raw.uppercase(Locale.US)) {
            "OK" -> LogLevel.OK
            "WARN" -> LogLevel.WARN
            "ERROR" -> LogLevel.ERROR
            else -> LogLevel.INFO
        }
}
