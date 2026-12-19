package com.secretarrow.flap.core.crypto

/** Hex helpers shared by the crypto layer. */
object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(DIGITS[v ushr 4]).append(DIGITS[v and 0x0F])
        }
        return sb.toString()
    }

    fun decode(hex: String): ByteArray {
        val cleaned = hex.trim()
        require(cleaned.length % 2 == 0) { "hex string must have an even length" }
        val out = ByteArray(cleaned.length / 2)
        for (i in out.indices) {
            out[i] = ((hexValue(cleaned[2 * i]) shl 4) or hexValue(cleaned[2 * i + 1])).toByte()
        }
        return out
    }

    private fun hexValue(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("invalid hex character: $c")
        }
}
