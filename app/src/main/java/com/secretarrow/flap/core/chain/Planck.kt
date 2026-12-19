package com.secretarrow.flap.core.chain

import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

/**
 * Converts planck (u128, 18 decimals) to a decimal string of FLOP with up to
 * 6 decimal places, trailing zeros trimmed. Port of the Rust `planck_to_flop_string`.
 *
 * Table (python3-verified):
 * 0 → "0", 10^18 → "1", 15·10^17 → "1.5", 10^17 → "0.1",
 * 1.23456789…·10^18 → "1.234567", 0x00003EC9F4BA739BB8A2F14B8D → "75907110.919971".
 */
fun planckToFlopString(planck: BigInteger): String {
    val unit = BigInteger.TEN.pow(FlConstants.FLOP_DECIMALS)
    val parts = planck.divideAndRemainder(unit)
    val whole = parts[0]
    val frac = parts[1]
    if (frac.signum() == 0) return whole.toString()
    val fracPadded = String.format(Locale.ROOT, "%018d", frac)
    val trimmed = fracPadded.substring(0, 6).trimEnd('0')
    return if (trimmed.isEmpty()) {
        whole.toString()
    } else {
        "$whole.$trimmed"
    }
}

/** Parses a whole-FLOP decimal string into planck (inverse of [planckToFlopString]). */
fun flopStringToPlanck(flop: String): BigInteger {
    val cleaned = flop.trim()
    require(cleaned.isNotEmpty()) { "empty FLOP amount" }
    val negative = cleaned.startsWith("-")
    val body = if (negative || cleaned.startsWith("+")) cleaned.substring(1) else cleaned
    val dot = body.indexOf('.')
    val whole = if (dot >= 0) body.substring(0, dot) else body
    val frac = if (dot >= 0) body.substring(dot + 1) else ""
    require(whole.isNotEmpty() && whole.all { it.isDigit() } && frac.all { it.isDigit() }) {
        "invalid FLOP amount: $flop"
    }
    val unit = BigInteger.TEN.pow(FlConstants.FLOP_DECIMALS)
    val fracPadded = frac.padEnd(FlConstants.FLOP_DECIMALS, '0')
    val planck = BigInteger(whole).multiply(unit).add(BigInteger(fracPadded))
    return if (negative) planck.negate() else planck
}

/** Formats a Double without exponent notation or trailing noise ("781.666" stays exact). */
internal fun doubleToPlainString(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
