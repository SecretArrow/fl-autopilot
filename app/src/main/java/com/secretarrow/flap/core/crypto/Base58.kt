package com.secretarrow.flap.core.crypto

import java.math.BigInteger

/**
 * Base58 (Bitcoin alphabet) encode/decode, used for SS58 addresses and
 * did:key multibase strings. Validated against the live SS58 vectors.
 */
object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val CHAR_INDEX =
        IntArray(128) { -1 }.also { table ->
            ALPHABET.forEachIndexed { i, c -> table[c.code] = i }
        }
    private val BIG_58 = BigInteger.valueOf(58)

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val number = BigInteger(1, bytes)
        val sb = StringBuilder()
        var n = number
        while (n.signum() > 0) {
            val parts = n.divideAndRemainder(BIG_58)
            sb.append(ALPHABET[parts[1].toInt()])
            n = parts[0]
        }
        for (byte in bytes) {
            if (byte.toInt() != 0) break
            sb.append('1')
        }
        return sb.reverse().toString()
    }

    fun decode(encoded: String): ByteArray {
        if (encoded.isEmpty()) return ByteArray(0)
        var n = BigInteger.ZERO
        for (c in encoded) {
            require(c.code <= 127 && CHAR_INDEX[c.code] >= 0) { "invalid base58 character: $c" }
            n = n.multiply(BIG_58).add(BigInteger.valueOf(CHAR_INDEX[c.code].toLong()))
        }
        val bytes =
            n.toByteArray().let { raw ->
                // BigInteger strips leading zero bytes; BigInteger(1, …) keeps sign byte rules
                if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
            }
        val zeros = encoded.takeWhile { it == '1' }.length
        val out = ByteArray(zeros + bytes.size)
        bytes.copyInto(out, zeros)
        return out
    }
}
