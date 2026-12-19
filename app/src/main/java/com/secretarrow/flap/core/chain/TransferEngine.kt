package com.secretarrow.flap.core.chain

import com.secretarrow.flap.core.crypto.Hex
import com.secretarrow.flap.core.crypto.Sr25519Sign
import com.secretarrow.flap.core.crypto.Ss58
import java.math.BigDecimal
import java.math.BigInteger

/**
 * builds.transfer_keep_alive extrinsic builder + submitter — port of the
 * My-Flop TransferEngine, whose SCALE encoding was verified byte-for-byte
 * against polkadot-js on the live FLOP testnet (runtime 1014057).
 *
 * Encoding contract (golden-tested vs polkadot-js 16):
 *  - amount = Compact<u128> (NOT little-endian u128)
 *  - dest   = MultiAddress::Id = 0x00 + pubkey(32B)
 *  - signed V4 extrinsic:
 *      0x84 | signer(0x00 + 32B) | sig(0x01 + 64B sr25519)
 *      | era(0x00 immortal) | nonce(Compact) | tip(Compact 0)
 *      [| mode 0x00] | call
 *  - signing payload:
 *      call | era | nonce | tip [| mode 0x00] | specVersion u32LE
 *      | txVersion u32LE | genesis32 | genesis32 [| 0x00]
 *  - runtime >= 1014056: CheckMetadataHash mode byte REQUIRED in both the
 *    payload and the extrinsic (without it the node rejects with a wasm trap);
 *    the submitted hex additionally carries a compact length prefix.
 */
object TransferEngine {
    /** Balances pallet index + transfer_keep_alive call index (runtime 1014057, metadata-verified). */
    const val BALANCES_PALLET_INDEX = 4
    const val CALL_TRANSFER_KEEP_ALIVE = 3

    /** First runtime that requires the CheckMetadataHash signed extension. */
    const val SPEC_CHECK_METADATA_HASH = 1014056

    fun checkMetadataHashRequired(specVersion: Int): Boolean = specVersion >= SPEC_CHECK_METADATA_HASH

    /** FLOP → planck (18 decimals) — BigDecimal, never double. */
    fun flopToPlanck(flop: Double): BigInteger = BigDecimal.valueOf(flop).multiply(BigDecimal.TEN.pow(FlConstants.FLOP_DECIMALS)).toBigInteger()

    /** planck → FLOP as Double (UI display only; math stays on strings/BigDecimal). */
    fun planckToFlop(planck: BigInteger): Double = planckToFlopString(planck).toDoubleOrNull() ?: 0.0

    /**
     * SCALE Compact encoding for a non-negative BigInteger (u128 range).
     * Golden vectors match polkadot-js compactToU8a:
     *  - single byte: v < 64 → v<<2
     *  - two bytes: 64..16383 → (v<<2)|1 little-endian
     *  - four bytes: 16384..2^30-1 → (v<<2)|2 little-endian
     *  - big mode: first = ((len-4)<<2)|3, then len value bytes little-endian
     */
    fun compactBigInt(v: BigInteger): ByteArray {
        require(v.signum() >= 0) { "negative compact: $v" }
        if (v.bitLength() <= 6) return byteArrayOf(v.shiftLeft(2).toInt().toByte())
        if (v.bitLength() <= 14) {
            val enc = v.shiftLeft(2).or(BigInteger.ONE)
            return ByteArray(2) {
                enc
                    .shiftRight(8 * it)
                    .and(BigInteger.valueOf(0xFF))
                    .toInt()
                    .toByte()
            }
        }
        if (v.bitLength() <= 30) {
            val enc = v.shiftLeft(2).or(BigInteger.valueOf(2))
            return ByteArray(4) {
                enc
                    .shiftRight(8 * it)
                    .and(BigInteger.valueOf(0xFF))
                    .toInt()
                    .toByte()
            }
        }
        val be = v.toByteArray()
        val n = be.size
        require(n >= 4) { "compact big: length $n < 4" }
        val first = ((n - 4) shl 2) or 3
        return byteArrayOf(first.toByte()) + be.reversedArray()
    }

    /** SCALE Compact for a small Long (nonce/tip). */
    fun compactLong(v: Long): ByteArray = compactBigInt(BigInteger.valueOf(v))

    private fun u32Le(v: Int): ByteArray =
        byteArrayOf(
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 24) and 0xFF).toByte(),
        )

    /**
     * transfer_keep_alive call bytes:
     * [palletIdx, callIdx] + MultiAddress::Id(0x00 + 32B pubkey) + Compact<planck>.
     */
    fun buildTransferCall(
        destAddress: String,
        amountPlanck: BigInteger,
    ): ByteArray {
        val pub = Ss58.decode(destAddress).second
        require(pub.size == 32) { "destination pubkey != 32 bytes" }
        return byteArrayOf(
            BALANCES_PALLET_INDEX.toByte(),
            CALL_TRANSFER_KEEP_ALIVE.toByte(),
        ) + byteArrayOf(0x00) + pub + compactBigInt(amountPlanck)
    }

    /**
     * Immortal-era signing payload. When the runtime requires
     * CheckMetadataHash (>= 1014056), the mode byte 0x00 goes into the extra
     * (after tip) and one empty 0x00 byte lands at the end of the payload.
     */
    fun buildSigningPayload(
        callBytes: ByteArray,
        nonceCompact: ByteArray,
        tipCompact: ByteArray,
        specVersion: Int,
        txVersion: Int,
        genesisBytes: ByteArray,
    ): ByteArray {
        require(genesisBytes.size == 32) { "genesis hash != 32 bytes" }
        val cmh = checkMetadataHashRequired(specVersion)
        val modeByte = if (cmh) byteArrayOf(0x00) else ByteArray(0)
        val tailByte = if (cmh) byteArrayOf(0x00) else ByteArray(0)
        return callBytes +
            byteArrayOf(0x00) + nonceCompact + tipCompact + modeByte +
            u32Le(specVersion) + u32Le(txVersion) + genesisBytes + genesisBytes + tailByte
    }

    /**
     * Signed V4 extrinsic bytes. The extra section must stay byte-identical
     * to the one inside [buildSigningPayload].
     */
    fun buildSignedExtrinsic(
        signerPub: ByteArray,
        sig: ByteArray,
        nonceCompact: ByteArray,
        tipCompact: ByteArray,
        callBytes: ByteArray,
        specVersion: Int,
    ): ByteArray {
        require(signerPub.size == 32) { "signer pubkey != 32 bytes" }
        require(sig.size == 64) { "sr25519 signature != 64 bytes" }
        val modeByte = if (checkMetadataHashRequired(specVersion)) byteArrayOf(0x00) else ByteArray(0)
        return byteArrayOf(0x84.toByte()) +
            byteArrayOf(0x00) + signerPub +
            byteArrayOf(0x01) + sig +
            byteArrayOf(0x00) + nonceCompact + tipCompact + modeByte +
            callBytes
    }

    /**
     * author_submitExtrinsic hex: the raw extrinsic preceded by a compact
     * length prefix (required since runtime 1014057; without it the node
     * answers with a wasm unreachable trap).
     */
    fun extrinsicSubmitHex(ext: ByteArray): String = "0x" + Hex.encode(compactBigInt(BigInteger.valueOf(ext.size.toLong())) + ext)

    /**
     * Signs the full transfer signing payload with an sr25519 mini-secret
     * seed (context "substrate") and returns the final compact length-prefixed
     * submit hex. The seed never leaves the caller's process.
     */
    fun signTransfer(
        seed: ByteArray,
        destAddress: String,
        amountPlanck: BigInteger,
        nonce: Long,
        specVersion: Int,
        txVersion: Int,
        genesisBytes: ByteArray,
    ): String {
        require(seed.size == 32) { "seed != 32 bytes" }
        val callBytes = buildTransferCall(destAddress, amountPlanck)
        val payload =
            buildSigningPayload(
                callBytes,
                compactLong(nonce),
                byteArrayOf(0),
                specVersion,
                txVersion,
                genesisBytes,
            )
        val sig = Sr25519Sign.sign(seed, payload)
        val ext =
            buildSignedExtrinsic(
                Sr25519Sign.publicKeyFromMiniSecret(seed),
                sig,
                compactLong(nonce),
                byteArrayOf(0),
                callBytes,
                specVersion,
            )
        return extrinsicSubmitHex(ext)
    }
}
