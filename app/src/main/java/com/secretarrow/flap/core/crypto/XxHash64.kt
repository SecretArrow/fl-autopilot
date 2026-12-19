package com.secretarrow.flap.core.crypto

/**
 * Pure-Kotlin XXH64 (xxHash64) — used by Substrate's Twox128 storage hashing
 * (`xxhash64(data, seed 0) ++ xxhash64(data, seed 1)`, each digest emitted in
 * little-endian byte order). Validated against the canonical empty-input
 * constant 0xEF46DB3751D8E999 and the famous twox128("System") /
 * twox128("Account") prefixes (see XxHash64Test).
 */
object XxHash64 {
    private const val P1: Long = -7046029288634856825
    private const val P2: Long = -4417276706812531889
    private const val P3: Long = 1609587929392839161
    private const val P4: Long = -8796714831421723037
    private const val P5: Long = 2870177450012600261

    fun hash(
        data: ByteArray,
        seed: Long = 0L,
    ): Long {
        var offset = 0
        var h64: Long
        if (data.size >= 32) {
            var v1 = seed + P1 + P2
            var v2 = seed + P2
            var v3 = seed
            var v4 = seed - P1
            while (offset + 32 <= data.size) {
                v1 = round(v1, lane64(data, offset))
                v2 = round(v2, lane64(data, offset + 8))
                v3 = round(v3, lane64(data, offset + 16))
                v4 = round(v4, lane64(data, offset + 24))
                offset += 32
            }
            h64 = java.lang.Long.rotateLeft(v1, 1) + java.lang.Long.rotateLeft(v2, 7) +
                java.lang.Long.rotateLeft(v3, 12) + java.lang.Long.rotateLeft(v4, 18)
            h64 = mergeRound(h64, v1)
            h64 = mergeRound(h64, v2)
            h64 = mergeRound(h64, v3)
            h64 = mergeRound(h64, v4)
        } else {
            h64 = seed + P5
        }
        h64 += data.size.toLong()

        while (offset + 8 <= data.size) {
            val k1 = round(0L, lane64(data, offset))
            h64 = h64 xor k1
            h64 = java.lang.Long.rotateLeft(h64, 27) * P1 + P4
            offset += 8
        }
        if (offset + 4 <= data.size) {
            h64 = h64 xor (lane32(data, offset) * P1)
            h64 = java.lang.Long.rotateLeft(h64, 23) * P2 + P3
            offset += 4
        }
        while (offset < data.size) {
            h64 = h64 xor ((data[offset].toLong() and 0xFF) * P5)
            h64 = java.lang.Long.rotateLeft(h64, 11) * P1
            offset += 1
        }
        return avalanche(h64)
    }

    /** twox128: xxhash64(seed 0) ++ xxhash64(seed 1), each digest little-endian. */
    fun twox128(data: ByteArray): ByteArray {
        val out = ByteArray(16)
        longLeBytes(hash(data, 0L)).copyInto(out, 0)
        longLeBytes(hash(data, 1L)).copyInto(out, 8)
        return out
    }

    private fun round(
        acc: Long,
        lane: Long,
    ): Long {
        var a = acc + lane * P2
        a = java.lang.Long.rotateLeft(a, 31)
        return a * P1
    }

    private fun mergeRound(
        acc: Long,
        value: Long,
    ): Long {
        var h = acc xor round(0L, value)
        h = h * P1 + P4
        return h
    }

    private fun avalanche(h64In: Long): Long {
        var h = h64In
        h = h xor (h ushr 33)
        h *= P2
        h = h xor (h ushr 29)
        h *= P3
        h = h xor (h ushr 32)
        return h
    }

    private fun lane64(
        data: ByteArray,
        offset: Int,
    ): Long {
        var v = 0L
        for (i in 7 downTo 0) {
            v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return v
    }

    private fun lane32(
        data: ByteArray,
        offset: Int,
    ): Long {
        var v = 0L
        for (i in 3 downTo 0) {
            v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return v
    }

    private fun longLeBytes(v: Long): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) {
            out[i] = ((v ushr (8 * i)) and 0xFF).toByte()
        }
        return out
    }
}
