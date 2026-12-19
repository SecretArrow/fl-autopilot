package com.secretarrow.flap.core.crypto

/**
 * Merlin transcript (zkcrypto/merlin 1.0 protocol; crate versions 1.0 through
 * 2.0 share identical wire behaviour): a STROBE-128 context seeded with the
 * label `"Merlin v1.0"` plus a `"dom-sep"` domain separator.
 *
 * The API mirrors merlin's `Transcript`: [new], [appendM[message] (merlin's
 * `append_message`, formerly `commit_bytes`), [challengeBytes], and [buildRng]
 * for the deterministic-RNG construction schnorrkel derives signing nonces
 * from (`rekey_with_witness_bytes` + `finalize` + `fill_bytes`).
 */
internal class MerlinTranscript private constructor(
    private val strobe: Strobe128,
) {
    /** Appends a `label`-tagged message to the transcript (`meta-AD(label ‖ LE32(len)); AD(data)`). */
    fun appendMessage(
        label: ByteArray,
        message: ByteArray,
    ) {
        strobe.metaAd(label, false)
        strobe.metaAd(leU32(message.size), true)
        strobe.ad(message, false)
    }

    /** Fills [dest] with challenge bytes (`meta-AD(label ‖ LE32(len)); PRF`). */
    fun challengeBytes(
        label: ByteArray,
        dest: ByteArray,
    ) {
        strobe.metaAd(label, false)
        strobe.metaAd(leU32(dest.size), true)
        strobe.prf(dest, false)
    }

    /** Forks the transcript state into a [MerlinRngBuilder] bound to prover witnesses. */
    fun buildRng(): MerlinRngBuilder = MerlinRngBuilder(strobe.copy())

    /** Deep copy of the transcript (schnorrkel clones the context transcript per message). */
    fun copy(): MerlinTranscript = MerlinTranscript(strobe.copy())

    /**
     * A forked transcript state plus witness rekeying, finalized into a
     * [MerlinTranscriptRng]; mirrors merlin's `TranscriptRngBuilder`.
     */
    internal class MerlinRngBuilder internal constructor(
        private val strobe: Strobe128,
    ) {
        /** Rekeys the forked state with witness bytes (`meta-AD(label ‖ LE32(len)); KEY(witness)`). */
        fun rekeyWithWitnessBytes(
            label: ByteArray,
            witness: ByteArray,
        ): MerlinRngBuilder {
            strobe.metaAd(label, false)
            strobe.metaAd(leU32(witness.size), true)
            strobe.key(witness, false)
            return this
        }

        /** Mixes 32 bytes of external randomness (`meta-AD("rng"); KEY(random)`) and finalizes. */
        fun finalize(randomBytes: ByteArray): MerlinTranscriptRng {
            require(randomBytes.size == 32) { "merlin finalize expects exactly 32 random bytes" }
            strobe.metaAd(RNG_LABEL, false)
            strobe.key(randomBytes, false)
            return MerlinTranscriptRng(strobe)
        }
    }

    /** The finalized `TranscriptRng`: `fill_bytes` = `meta-AD(LE32(len)); PRF`. */
    internal class MerlinTranscriptRng internal constructor(
        private val strobe: Strobe128,
    ) {
        fun fillBytes(dest: ByteArray) {
            strobe.metaAd(leU32(dest.size), false)
            strobe.prf(dest, false)
        }
    }

    internal companion object {
        private val MERLIN_PROTOCOL_LABEL = "Merlin v1.0".toByteArray(Charsets.UTF_8)
        private val DOM_SEP_LABEL = "dom-sep".toByteArray(Charsets.UTF_8)
        private val RNG_LABEL = "rng".toByteArray(Charsets.UTF_8)

        /** Creates a transcript with the domain-separation [label] (`STROBE-128("Merlin v1.0")`). */
        fun new(label: ByteArray): MerlinTranscript {
            val transcript = MerlinTranscript(Strobe128(MERLIN_PROTOCOL_LABEL))
            transcript.appendMessage(DOM_SEP_LABEL, label)
            return transcript
        }

        /** Little-endian u32 length encoding, as merlin's `encode_usize_as_u32`. */
        internal fun leU32(value: Int): ByteArray =
            byteArrayOf(
                (value and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 24) and 0xFF).toByte(),
            )
    }
}
