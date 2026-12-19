package com.secretarrow.flap.core.crypto

import java.math.BigInteger

/**
 * Pure-Kotlin Ed25519 (RFC 8032) sign/verify, used for did:key identities.
 * BigInteger-backed (not constant time) — acceptable for DID lane signing of
 * chat text; never used for anything key-material-critical. Validated against
 * the RFC 8032 §7.1 TEST 1/2 vectors byte-exactly (see Ed25519Test).
 */
object Ed25519 {
    fun publicKey(secretSeed: ByteArray): ByteArray {
        val (a, _) = Edwards25519.expandSecret(secretSeed)
        return Edwards25519.encodeEdwards(Edwards25519.scalarMult(a, Edwards25519.BASE))
    }

    fun sign(
        secretSeed: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val (a, prefix) = Edwards25519.expandSecret(secretSeed)
        val pub = Edwards25519.encodeEdwards(Edwards25519.scalarMult(a, Edwards25519.BASE))
        val r = Edwards25519.littleEndian(Sha512.digest(prefix, message)).mod(Edwards25519.L)
        val bigR = Edwards25519.encodeEdwards(Edwards25519.scalarMult(r, Edwards25519.BASE))
        val k = Edwards25519.littleEndian(Sha512.digest(bigR, pub, message)).mod(Edwards25519.L)
        val s = r.add(k.multiply(a)).mod(Edwards25519.L)
        val signature = ByteArray(64)
        bigR.copyInto(signature)
        s.toByteArray32LittleEndian().copyInto(signature, 32)
        return signature
    }

    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        val a =
            if (publicKey.size == 32 && signature.size == 64) {
                Edwards25519.decodeEdwards(publicKey)
            } else {
                null
            } ?: return false
        val rEncoded = signature.copyOfRange(0, 32)
        val s = Edwards25519.littleEndian(signature.copyOfRange(32, 64))
        val bigR =
            if (s < Edwards25519.L) {
                Edwards25519.decodeEdwards(rEncoded)
            } else {
                null
            } ?: return false
        val k = Edwards25519.littleEndian(Sha512.digest(rEncoded, publicKey, message)).mod(Edwards25519.L)
        // [S]B == R + [k]A
        val lhs = Edwards25519.scalarMult(s, Edwards25519.BASE)
        val rhs = Edwards25519.add(bigR, Edwards25519.scalarMult(k, a))
        return Edwards25519.pointsEqual(lhs, rhs)
    }

    private fun BigInteger.toByteArray32LittleEndian(): ByteArray {
        val raw = toByteArray() // big-endian with possible leading zero
        val out = ByteArray(32)
        var src = raw.size - 1
        var dst = 0
        while (src >= 0 && dst < 32) {
            out[dst] = raw[src]
            src--
            dst++
        }
        return out
    }
}
