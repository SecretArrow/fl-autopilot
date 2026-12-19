package com.secretarrow.flap.core.crypto

import java.math.BigInteger

/**
 * Edwards25519 arithmetic (extended coordinates, a = -1) over GF(2^255 - 19),
 * plus the ristretto255 encoding (RFC 9496).
 *
 * BigInteger-backed and therefore not constant time. That is acceptable here:
 * it is used only for occasional sr25519 wallet derivation and Ed25519 DID
 * signing, never on hot paths, and every operation is validated byte-exactly
 * against sp-core sr25519 vectors, RFC 8032 test vectors and the live-validated
 * SS58 addresses (see the crypto unit tests).
 */
internal object Edwards25519 {
    /** Field modulus p = 2^255 - 19. */
    val P: BigInteger = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19))

    /** Group order l = 2^252 + 2774231777737235353585193779088364204893. */
    val L: BigInteger =
        BigInteger.valueOf(2).pow(252).add(
            BigInteger("27742317777372353535851937790883648493"),
        )

    /** sqrt(-1) mod p. */
    private val SQRT_M1: BigInteger =
        BigInteger.valueOf(2).modPow(
            P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)),
            P,
        )

    private val D: BigInteger =
        BigInteger
            .valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)

    /** add-2008-hwcd-3 constant k = 2d. */
    private val K2: BigInteger = D.shiftLeft(1).mod(P)

    /** Extended point (X : Y : Z : T) with x = X/Z, y = Y/Z, T = XY/Z. */
    internal data class Point(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    internal val IDENTITY =
        Point(
            BigInteger.ZERO,
            BigInteger.ONE,
            BigInteger.ONE,
            BigInteger.ZERO,
        )

    /** Ed25519 base point: y = 4/5, canonical x. */
    internal val BASE: Point =
        run {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modPow(P.subtract(BigInteger.valueOf(2)), P)).mod(P)
            val x2 =
                by
                    .multiply(by)
                    .subtract(BigInteger.ONE)
                    .mod(P)
                    .multiply(
                        D
                            .multiply(by)
                            .multiply(by)
                            .mod(P)
                            .add(BigInteger.ONE)
                            .modInverse(P),
                    ).mod(P)
            val bx = sqrtP58(x2) ?: error("base point x recovery failed")
            val canonical =
                BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
            val x = if (bx == canonical) bx else P.subtract(bx)
            require(x == canonical) { "base point x recovery failed" }
            Point(x, by, BigInteger.ONE, x.multiply(by).mod(P))
        }

    /** dalek convention: "negative" field element == odd canonical representative. */
    private fun isNegative(v: BigInteger): Boolean = v.testBit(0)

    private fun feAbs(v: BigInteger): BigInteger = if (isNegative(v)) P.subtract(v) else v

    /** Square root for p = 5 mod 8; null when [v] is not a square. */
    private fun sqrtP58(v: BigInteger): BigInteger? {
        val r = v.modPow(P.add(BigInteger.valueOf(3)).divide(BigInteger.valueOf(8)), P)
        if (r.multiply(r).mod(P) == v.mod(P)) return r
        val r2 = r.multiply(SQRT_M1).mod(P)
        if (r2.multiply(r2).mod(P) == v.mod(P)) return r2
        return null
    }

    /** RFC 9496 sqrt_ratio_i: (was_square, r) with r = sqrt(u/v) when possible. */
    private fun sqrtRatioI(
        u: BigInteger,
        v: BigInteger,
    ): Pair<Boolean, BigInteger> {
        val v3 =
            v
                .multiply(v)
                .mod(P)
                .multiply(v)
                .mod(P)
        val v7 =
            v3
                .multiply(v3)
                .mod(P)
                .multiply(v)
                .mod(P)
        var r =
            u
                .multiply(v3)
                .mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8)), P))
                .mod(P)
        val check =
            v
                .multiply(r)
                .mod(P)
                .multiply(r)
                .mod(P)
        val correct = check == u.mod(P)
        val flipped = check == P.subtract(u).mod(P)
        val flippedI = check == P.subtract(u).multiply(SQRT_M1).mod(P)
        if (flipped || flippedI) r = r.multiply(SQRT_M1).mod(P)
        return correct or flipped to feAbs(r)
    }

    private fun invsqrt(v: BigInteger): BigInteger = sqrtRatioI(BigInteger.ONE, v).second

    /** add-2008-hwcd-3 (a = -1, strongly unified), k = 2d. */
    internal fun add(
        p1: Point,
        p2: Point,
    ): Point {
        val a =
            p1.y
                .subtract(p1.x)
                .mod(P)
                .multiply(p2.y.subtract(p2.x).mod(P))
                .mod(P)
        val b =
            p1.y
                .add(p1.x)
                .mod(P)
                .multiply(p2.y.add(p2.x).mod(P))
                .mod(P)
        val c =
            p1.t
                .multiply(K2)
                .mod(P)
                .multiply(p2.t)
                .mod(P)
        val dd =
            p1.z
                .shiftLeft(1)
                .mod(P)
                .multiply(p2.z)
                .mod(P)
        val e = b.subtract(a).mod(P)
        val f = dd.subtract(c).mod(P)
        val g = dd.add(c).mod(P)
        val h = b.add(a).mod(P)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P),
        )
    }

    private fun BigInteger.modP(): BigInteger = this.mod(P)

    /** Double-and-add scalar multiplication (MSB-first). */
    internal fun scalarMult(
        s: BigInteger,
        point: Point,
    ): Point {
        var q = IDENTITY
        val bits = s.toString(2)
        for (bit in bits) {
            q = add(q, q)
            if (bit == '1') q = add(q, point)
        }
        return q
    }

    /**
     * RFC 9496 ristretto255 encoding of a curve point, 32 bytes little-endian.
     * Returns the canonical ("abs") encoding, matching curve25519-dalek output.
     */
    internal fun ristrettoEncode(point: Point): ByteArray {
        var x = point.x.modP()
        var y = point.y.modP()
        val z = point.z.modP()
        val t = point.t.modP()
        val u1 =
            z
                .add(y)
                .modP()
                .multiply(z.subtract(y).modP())
                .modP()
        val u2 = x.multiply(y).modP()
        val inv =
            invsqrt(
                u1
                    .multiply(u2)
                    .modP()
                    .multiply(u2)
                    .modP(),
            )
        val den1 = u1.multiply(inv).modP()
        var den2 = u2.multiply(inv).modP()
        val zInv =
            den1
                .multiply(den2)
                .modP()
                .multiply(t)
                .modP()
        val ix0 = x.multiply(SQRT_M1).modP()
        val iy0 = y.multiply(SQRT_M1).modP()
        // INVSQRT_A_MINUS_D = 1/sqrt(a - d) with a = -1
        val aMinusD =
            BigInteger.ONE
                .negate()
                .subtract(D)
                .mod(P)
        val sqrtAMinusD = sqrtP58(aMinusD) ?: error("sqrt(a-d) undefined")
        val enchantedDenominator = den1.multiply(sqrtAMinusD.modPow(P.subtract(BigInteger.valueOf(2)), P)).modP()
        if (isNegative(t.multiply(zInv).modP())) {
            x = iy0
            y = ix0
            den2 = enchantedDenominator
        }
        if (isNegative(x.multiply(zInv).modP())) {
            y = P.subtract(y).modP()
        }
        val s =
            z
                .subtract(y)
                .modP()
                .multiply(den2)
                .modP()
        return feAbs(s).toByteArrayUnsigned32LittleEndian()
    }

    /**
     * Plain Edwards25519 point compression (NOT ristretto): 32 bytes
     * little-endian y with the parity of x in the top bit. Used by Ed25519.
     */
    internal fun encodeEdwards(point: Point): ByteArray {
        val zInv = point.z.modInverse(P)
        val x = point.x.multiply(zInv).mod(P)
        val y = point.y.multiply(zInv).mod(P)
        val encoded = y.toByteArrayUnsigned32LittleEndian()
        if (x.testBit(0)) encoded[31] = (encoded[31].toInt() or 0x80).toByte()
        return encoded
    }

    /** Decodes a compressed Edwards25519 point; null when invalid. */
    internal fun decodeEdwards(bytes: ByteArray): Point? {
        val parsed =
            if (bytes.size == 32) {
                parseEdwardsCoordinates(bytes)
            } else {
                null
            }
        return parsed
    }

    private fun parseEdwardsCoordinates(bytes: ByteArray): Point? {
        val yBytes = bytes.copyOf()
        val xSign = (yBytes[31].toInt() and 0x80) != 0
        yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
        val y = BigInteger(1, yBytes.reversedArray())
        val y2 = y.multiply(y).mod(P)
        // x^2 = (y^2 - 1) / (d*y^2 + 1)
        val denominator =
            D
                .multiply(y2)
                .mod(P)
                .add(BigInteger.ONE)
                .mod(P)
        if (y >= P || denominator == BigInteger.ZERO) return null
        val x2 =
            y2
                .subtract(BigInteger.ONE)
                .mod(P)
                .multiply(denominator.modInverse(P))
                .mod(P)
        var x = sqrtP58(x2) ?: return null
        if (x.testBit(0) != xSign) x = P.subtract(x)
        return if (x.multiply(x).mod(P) == x2) {
            Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        } else {
            null
        }
    }

    /** Points are equal when their affine coordinates match. */
    internal fun pointsEqual(
        a: Point,
        b: Point,
    ): Boolean =
        a.x.multiply(b.z).mod(P) == b.x.multiply(a.z).mod(P) &&
            a.y.multiply(b.z).mod(P) == b.y.multiply(a.z).mod(P)

    /** Ed25519 secret expansion: clamped scalar a and the SHA-512 suffix (prefix). */
    internal fun expandSecret(secret: ByteArray): Pair<BigInteger, ByteArray> {
        val h = Sha512.digest(secret)
        val key = h.copyOfRange(0, 32)
        key[0] = (key[0].toInt() and 248).toByte()
        key[31] = ((key[31].toInt() and 63) or 64).toByte()
        val a = BigInteger(1, key.reversedArray())
        return a to h.copyOfRange(32, 64)
    }

    /** Scalar clamped for sr25519's Ed25519 expansion (a // 8 happens in Sr25519). */
    internal fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    internal fun BigInteger.toByteArrayUnsigned32LittleEndian(): ByteArray {
        // canonical 32-byte little-endian representation of this < 2^255 value
        val raw = toByteArray() // big-endian, possibly with a leading zero sign byte
        val big = ByteArray(32)
        var src = raw.size - 1
        var dst = 0
        while (src >= 0 && dst < 32) {
            big[dst] = raw[src]
            src--
            dst++
        }
        return big
    }
}
