package com.secretarrow.flap.core.crypto

/**
 * Keccak-f[1600] permutation (FIPS 202), the sponge underneath STROBE-128 and
 * therefore underneath the Merlin transcripts that schnorrkel sr25519 signing
 * is built on.
 *
 * The permutation operates on 25 64-bit lanes. Lane `i` is the little-endian
 * u64 at byte offset `8*i` of the 200-byte STROBE state, which is exactly the
 * memory layout merlin's `keccak::f1600` backend uses; [lanesFromBytes] and
 * [lanesToBytes] provide that translation.
 */
internal object KeccakF1600 {
    private val ROUND_CONSTANTS =
        longArrayOf(
            0x0000000000000001L,
            0x0000000000008082L,
            0x800000000000808aUL.toLong(),
            0x8000000080008000UL.toLong(),
            0x000000000000808bL,
            0x0000000080000001L,
            0x8000000080008081UL.toLong(),
            0x8000000000008009UL.toLong(),
            0x000000000000008aL,
            0x0000000000000088L,
            0x0000000080008009L,
            0x000000008000000aL,
            0x000000008000808bL,
            0x800000000000008bUL.toLong(),
            0x8000000000008089UL.toLong(),
            0x8000000000008003UL.toLong(),
            0x8000000000008002UL.toLong(),
            0x8000000000000080UL.toLong(),
            0x000000000000800aL,
            0x800000008000000aUL.toLong(),
            0x8000000080008081UL.toLong(),
            0x8000000000008080UL.toLong(),
            0x0000000080000001L,
            0x8000000080008008UL.toLong(),
        )

    /** Rho rotation offsets indexed by lane `x + 5*y` (FIPS 202, section 2.3.2). */
    private val RHO =
        intArrayOf(
            0,
            1,
            62,
            28,
            27,
            36,
            44,
            6,
            55,
            20,
            3,
            10,
            43,
            25,
            39,
            41,
            45,
            15,
            21,
            8,
            18,
            2,
            61,
            56,
            14,
        )

    /** Applies all 24 Keccak-f[1600] rounds to [lanes] in place (25 lanes). */
    fun permute(lanes: LongArray) {
        require(lanes.size == 25) { "Keccak-f[1600] state must hold 25 lanes" }
        val c = LongArray(5)
        val b = LongArray(25)
        for (round in ROUND_CONSTANTS.indices) {
            // theta
            for (x in 0 until 5) {
                c[x] = lanes[x] xor lanes[x + 5] xor lanes[x + 10] xor lanes[x + 15] xor lanes[x + 20]
            }
            for (x in 0 until 5) {
                val d = c[(x + 4) % 5] xor java.lang.Long.rotateLeft(c[(x + 1) % 5], 1)
                for (y in 0 until 5) {
                    lanes[x + 5 * y] = lanes[x + 5 * y] xor d
                }
            }
            // rho + pi
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    b[y + 5 * ((2 * x + 3 * y) % 5)] = java.lang.Long.rotateLeft(lanes[x + 5 * y], RHO[x + 5 * y])
                }
            }
            // chi
            for (x in 0 until 5) {
                for (y in 0 until 5) {
                    lanes[x + 5 * y] = b[x + 5 * y] xor (b[(x + 1) % 5 + 5 * y].inv() and b[(x + 2) % 5 + 5 * y])
                }
            }
            // iota
            lanes[0] = lanes[0] xor ROUND_CONSTANTS[round]
        }
    }

    /** Interprets the 200-byte STROBE state as 25 little-endian u64 lanes. */
    fun lanesFromBytes(state: ByteArray): LongArray {
        require(state.size == 200) { "Keccak-f[1600] state must be 200 bytes" }
        val lanes = LongArray(25)
        for (i in 0 until 25) {
            var lane = 0L
            for (j in 7 downTo 0) {
                lane = (lane shl 8) or (state[8 * i + j].toLong() and 0xFF)
            }
            lanes[i] = lane
        }
        return lanes
    }

    /** Writes 25 lanes back into the 200-byte state as little-endian u64s. */
    fun lanesToBytes(
        lanes: LongArray,
        out: ByteArray,
    ) {
        require(lanes.size == 25) { "Keccak-f[1600] state must hold 25 lanes" }
        require(out.size == 200) { "Keccak-f[1600] state must be 200 bytes" }
        for (i in 0 until 25) {
            var lane = lanes[i]
            for (j in 0 until 8) {
                out[8 * i + j] = (lane and 0xFF).toByte()
                lane = lane ushr 8
            }
        }
    }
}
