package com.secretarrow.flap.core.crypto

/**
 * Pure-Kotlin BLAKE2b (RFC 7693), unkeyed, digest sizes 1..64 bytes.
 *
 * Used for the SS58 checksum (blake2b-512 over "SS58PRE" ++ body) and for
 * Substrate's Blake2_128 storage hashing (16-byte digests). Validated against
 * hashlib.blake2b reference digests and the live-validated SS58 vectors
 * (see Blake2bTest).
 */
object Blake2b {
    private val IV =
        longArrayOf(
            7640891576956012808,
            -4942790177534073029,
            4354685564936845355,
            -6534734903238641935,
            5840696475078001361,
            -7276294671716946913,
            2270897969802886507,
            6620516959819538809,
        )

    private val SIGMA =
        arrayOf(
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
            intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
            intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
            intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
            intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
            intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
            intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
            intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
            intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        )

    /** BLAKE2b digest of [input] with the given digest size (1..64 bytes). */
    fun digest(
        input: ByteArray,
        hashSize: Int = 64,
    ): ByteArray {
        require(hashSize in 1..64) { "BLAKE2b digest size must be 1..64" }
        val h = IV.copyOf()
        // Parameter block word 0: digest length in the top byte, no key/tree.
        h[0] = h[0] xor 0x01010000L xor hashSize.toLong()

        val blockCount = ((input.size + BLOCK_LEN - 1) / BLOCK_LEN).coerceAtLeast(1)
        val h64 = LongArray(8)
        var offset = 0
        var total = 0L
        for (block in 0 until blockCount) {
            val isLast = block == blockCount - 1
            val start = offset
            val end = minOf(start + BLOCK_LEN, input.size)
            val m = ByteArray(BLOCK_LEN)
            if (end > start) input.copyOfRange(start, end).copyInto(m)
            total += (end - start).toLong()
            compress(h, m, total, isLast)
            offset = end
        }
        h64.indices.forEach { h64[it] = h[it] }
        val out = ByteArray(hashSize)
        for (i in 0 until hashSize) {
            out[i] = ((h64[i / 8] ushr (8 * (i % 8))) and 0xFFL).toByte()
        }
        return out
    }

    private fun compress(
        h: LongArray,
        block: ByteArray,
        counter: Long,
        last: Boolean,
    ) {
        val v = LongArray(16)
        System.arraycopy(h, 0, v, 0, 8)
        System.arraycopy(IV, 0, v, 8, 8)
        v[12] = v[12] xor counter
        v[13] = v[13] xor (counter ushr 32)
        if (last) v[14] = v[14].inv()

        val m = LongArray(16)
        for (i in 0 until 16) {
            var word = 0L
            for (b in 0 until 8) {
                word = word or ((block[i * 8 + b].toLong() and 0xFFL) shl (8 * b))
            }
            m[i] = word
        }

        for (round in 0 until 12) {
            val s = SIGMA[round % 10]
            g(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            g(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            g(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            g(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun g(
        v: LongArray,
        a: Int,
        b: Int,
        c: Int,
        d: Int,
        x: Long,
        y: Long,
    ) {
        v[a] = v[a] + v[b] + x
        v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 32)
        v[c] = v[c] + v[d]
        v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 24)
        v[a] = v[a] + v[b] + y
        v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 63)
    }

    private const val BLOCK_LEN = 128
}
