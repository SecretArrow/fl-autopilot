package com.secretarrow.flap.core.crypto

/**
 * STROBE-128, the minimal operation subset Merlin needs: `meta-AD`, `AD`,
 * `KEY` and `PRF` only. Faithful port of the `Strobe128` that merlin vendors
 * (merlin 1.0-2.0 `src/strobe.rs`, itself derived from strobe-rs 0.3.x):
 * STROBEv1.0.2 initial state, rate `R = 166`, `begin_op` direction bytes,
 * `run_f` padding `pos_begin || 0x04 || 0x80` and the C/K forced permutation.
 */
internal class Strobe128 private constructor(
    private val state: ByteArray,
    private var pos: Int,
    private var posBegin: Int,
    private var curFlags: Int,
) {
    private constructor() : this(ByteArray(200), 0, 0, 0)

    /** Initializes `STROBE-128(protocolLabel)` and absorbs the protocol label via `meta-AD`. */
    constructor(protocolLabel: ByteArray) : this() {
        byteArrayOf(1, (STROBE_R + 2).toByte(), 1, 0, 1, 96).copyInto(state, 0)
        PROTOCOL_TAG.copyInto(state, 6)
        // plain permutation of the initial STROBEv1.0.2 state (no run_f padding here)
        val lanes = KeccakF1600.lanesFromBytes(state)
        KeccakF1600.permute(lanes)
        KeccakF1600.lanesToBytes(lanes, state)
        metaAd(protocolLabel, false)
    }

    /** meta-AD: absorb [data] as metadata, optionally continuing the previous operation. */
    fun metaAd(
        data: ByteArray,
        more: Boolean,
    ) {
        beginOp(FLAG_M or FLAG_A, more)
        absorb(data)
    }

    /** AD: absorb [data], optionally continuing the previous operation. */
    fun ad(
        data: ByteArray,
        more: Boolean,
    ) {
        beginOp(FLAG_A, more)
        absorb(data)
    }

    /** PRF: squeeze [out] bytes of output, optionally continuing the previous operation. */
    fun prf(
        out: ByteArray,
        more: Boolean,
    ) {
        beginOp(FLAG_I or FLAG_A or FLAG_C, more)
        squeeze(out)
    }

    /** KEY: overwrite the rate buffer with [data], optionally continuing the previous operation. */
    fun key(
        data: ByteArray,
        more: Boolean,
    ) {
        beginOp(FLAG_A or FLAG_C, more)
        overwrite(data)
    }

    /** Deep copy of the STROBE context (merlin's transcript forking). */
    fun copy(): Strobe128 = Strobe128(state.copyOf(), pos, posBegin, curFlags)

    /** The raw 200-byte Keccak state — only for KAT-style conformance tests. */
    internal fun stateForTests(): ByteArray = state.copyOf()

    private fun runF() {
        state[pos] = (state[pos].toInt() xor posBegin).toByte()
        state[pos + 1] = (state[pos + 1].toInt() xor 0x04).toByte()
        state[STROBE_R + 1] = (state[STROBE_R + 1].toInt() xor 0x80).toByte()
        val lanes = KeccakF1600.lanesFromBytes(state)
        KeccakF1600.permute(lanes)
        KeccakF1600.lanesToBytes(lanes, state)
        pos = 0
        posBegin = 0
    }

    private fun absorb(data: ByteArray) {
        for (byte in data) {
            state[pos] = (state[pos].toInt() xor byte.toInt()).toByte()
            pos += 1
            if (pos == STROBE_R) runF()
        }
    }

    private fun overwrite(data: ByteArray) {
        for (byte in data) {
            state[pos] = byte
            pos += 1
            if (pos == STROBE_R) runF()
        }
    }

    private fun squeeze(out: ByteArray) {
        for (i in out.indices) {
            out[i] = state[pos]
            state[pos] = 0
            pos += 1
            if (pos == STROBE_R) runF()
        }
    }

    private fun beginOp(
        flags: Int,
        more: Boolean,
    ) {
        if (more) {
            require(curFlags == flags) { "tried to continue op $curFlags but changed flags to $flags" }
            return
        }
        require(flags and FLAG_T == 0) { "the T flag is not supported" }
        val oldBegin = posBegin
        posBegin = pos + 1
        curFlags = flags
        absorb(byteArrayOf(oldBegin.toByte(), flags.toByte()))
        // Force a permutation when C (ciphertext) or K (key) is set.
        if (flags and (FLAG_C or FLAG_K) != 0 && pos != 0) runF()
    }

    private companion object {
        const val STROBE_R = 166
        const val FLAG_I = 1
        const val FLAG_A = 1 shl 1
        const val FLAG_C = 1 shl 2
        const val FLAG_T = 1 shl 3
        const val FLAG_M = 1 shl 4
        const val FLAG_K = 1 shl 5
        val PROTOCOL_TAG = "STROBEv1.0.2".toByteArray(Charsets.UTF_8)
    }
}
