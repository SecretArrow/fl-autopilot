package com.secretarrow.flap.core.crypto

import java.math.BigInteger

/**
 * Pure-Kotlin sr25519 (schnorrkel) signing and verification, byte-compatible
 * with schnorrkel 0.9.1 as pinned by @polkadot/wasm-crypto (the reference
 * @polkadot/util-crypto builds on) and with Substrate's "substrate" signing
 * context.
 *
 * Port map (source references in comments):
 * - `w3f/schnorrkel 0.9.1 src/keys.rs` — `MiniSecretKey::expand_ed25519`
 *   (SHA-512, clamp, cofactor division) for the secret key.
 * - `w3f/schnorrkel 0.9.1 src/context.rs` — `SigningContext::new` (merlin
 *   transcript `"SigningContext"`, context bytes under an empty label) and
 *   `.bytes(msg)` (`"sign-bytes"` label).
 * - `w3f/schnorrkel 0.9.1 src/sign.rs` — `SecretKey::sign` /
 *   `PublicKey::verify` / `sign_simple` / `verify_simple`: proto-name
 *   `"Schnorr-sig"`, `"sign:pk"` point commit, `"signing"` witness nonce,
 *   `"sign:R"` point commit, `"sign:c"` 64-byte challenge, signature marker
 *   bit in byte 63.
 * - Ristretto255 point arithmetic comes from the shared [Edwards25519] helper.
 *
 * Nonces are derived deterministically from the Merlin transcript RNG fork
 * (`build_rng → rekey_with_witness_bytes → finalize → fill_bytes`), so signing
 * is reproducible: the `finalize` randomness input defaults to 32 zero bytes
 * (schnorrkel's own `attach_test_vector_rng` convention).
 */
internal object Sr25519Sign {
    /** sr25519 signatures are 64 raw bytes: R (ristretto compressed) ‖ s (scalar LE). */
    const val SIGNATURE_LENGTH = 64

    /** The default SigningContext of Substrate / polkadot.js. */
    val DEFAULT_CONTEXT = "substrate".toByteArray(Charsets.UTF_8)

    private val SIGNING_TRANSCRIPT_LABEL = "SigningContext".toByteArray(Charsets.UTF_8)
    private val LABEL_SIGN_BYTES = "sign-bytes".toByteArray(Charsets.UTF_8)
    private val LABEL_PROTO_NAME = "proto-name".toByteArray(Charsets.UTF_8)
    private val PROTO_NAME = "Schnorr-sig".toByteArray(Charsets.UTF_8)
    private val LABEL_PK = "sign:pk".toByteArray(Charsets.UTF_8)
    private val LABEL_NONCES = "signing".toByteArray(Charsets.UTF_8)
    private val LABEL_R = "sign:R".toByteArray(Charsets.UTF_8)
    private val LABEL_CHALLENGE = "sign:c".toByteArray(Charsets.UTF_8)

    private val EIGHT = BigInteger.valueOf(8)

    /** schnorrkel `SecretKey`: the signing scalar plus the 32-byte nonce seed. */
    internal class SecretKey(
        val key: BigInteger,
        val nonce: ByteArray,
    )

    /** `MiniSecretKey::expand_to_keypair(ExpansionMode::Ed25519)` secret half. */
    fun expandEd25519(miniSecret: ByteArray): SecretKey {
        require(miniSecret.size == 32) { "mini secret must be 32 bytes" }
        val (clamped, nonce) = Edwards25519.expandSecret(miniSecret)
        // We need not clamp in a Schnorr group, but schnorrkel keeps ed25519
        // comparability and then divides by the cofactor (clean mod-l form).
        return SecretKey(clamped.divide(EIGHT), nonce)
    }

    /** `SecretKey::to_public()`: ristretto255(key · B). */
    fun publicKey(secretKey: SecretKey): ByteArray = Edwards25519.ristrettoEncode(Edwards25519.scalarMult(secretKey.key, Edwards25519.BASE))

    /** Convenience: mini secret → public key (identical to [Sr25519.publicKeyFromMiniSecret]). */
    fun publicKeyFromMiniSecret(miniSecret: ByteArray): ByteArray = publicKey(expandEd25519(miniSecret))

    /**
     * `Keypair::sign_simple(ctx, msg)` with a mini secret. Deterministic: the
     * transcript RNG's external randomness input [rngBytes] defaults to zeros.
     */
    fun sign(
        miniSecret: ByteArray,
        message: ByteArray,
        context: ByteArray = DEFAULT_CONTEXT,
        rngBytes: ByteArray = ByteArray(32),
    ): ByteArray = signSecret(expandEd25519(miniSecret), message, context, rngBytes)

    /** `Keypair::sign_simple(ctx, msg)`, taking the expanded secret and its public key. */
    fun signSecret(
        secretKey: SecretKey,
        message: ByteArray,
        context: ByteArray = DEFAULT_CONTEXT,
        rngBytes: ByteArray = ByteArray(32),
    ): ByteArray {
        val publicKey = publicKey(secretKey)
        val transcript = signingTranscript(context, message)
        return signTranscript(transcript, secretKey, publicKey, rngBytes)
    }

    /** `SecretKey::sign`: the schnorrkel 0.9.x transcript flow over a pre-built transcript. */
    fun signTranscript(
        transcript: MerlinTranscript,
        secretKey: SecretKey,
        publicKey: ByteArray,
        rngBytes: ByteArray,
    ): ByteArray {
        require(publicKey.size == 32) { "public key must be 32 bytes" }
        require(rngBytes.size == 32) { "rng bytes must be 32" }
        transcript.appendMessage(LABEL_PROTO_NAME, PROTO_NAME)
        transcript.appendMessage(LABEL_PK, publicKey)
        // witness_scalar("signing", &[nonce]) via the forked transcript RNG
        val witness =
            transcript
                .buildRng()
                .rekeyWithWitnessBytes(LABEL_NONCES, secretKey.nonce)
                .finalize(rngBytes)
        val nonceBytes = ByteArray(64)
        witness.fillBytes(nonceBytes)
        val r = reduceWide(nonceBytes)
        val bigR = Edwards25519.ristrettoEncode(Edwards25519.scalarMult(r, Edwards25519.BASE))
        transcript.appendMessage(LABEL_R, bigR)
        val challenge = ByteArray(64)
        transcript.challengeBytes(LABEL_CHALLENGE, challenge)
        val k = reduceWide(challenge)
        val s = k.multiply(secretKey.key).add(r).mod(Edwards25519.L)
        val signature = bigR + le32(s)
        // Distinguish schnorrkel signatures from ed25519 ones.
        signature[63] = (signature[63].toInt() or 0x80).toByte()
        return signature
    }

    /** `PublicKey::verify_simple(ctx, msg, sig)`: `s·B == R + k·A` over the same transcript. */
    fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
        context: ByteArray = DEFAULT_CONTEXT,
    ): Boolean {
        if (publicKey.size != 32 || signature.size != SIGNATURE_LENGTH) return false
        val rBytes = signature.copyOfRange(0, 32)
        val sBytes = signature.copyOfRange(32, SIGNATURE_LENGTH)
        // Signature::from_bytes rejects signatures without the schnorrkel marker.
        if (sBytes[31].toInt() and 0x80 == 0) return false
        sBytes[31] = (sBytes[31].toInt() and 0x7F).toByte()
        // Same-outcome null checks, kept in the original lazy order: the scalar
        // check first, then the public-key point, then the nonce point — each
        // runs only when the previous one held.
        val s = checkScalar(sBytes)
        val a = s?.let { ristrettoDecode(publicKey) }
        val bigR = a?.let { ristrettoDecode(rBytes) }
        if (s == null || a == null || bigR == null) return false
        val transcript = signingTranscript(context, message)
        transcript.appendMessage(LABEL_PROTO_NAME, PROTO_NAME)
        transcript.appendMessage(LABEL_PK, publicKey)
        transcript.appendMessage(LABEL_R, rBytes)
        val challenge = ByteArray(64)
        transcript.challengeBytes(LABEL_CHALLENGE, challenge)
        val k = reduceWide(challenge)
        // R' = s·B - k·A (vartime_double_scalar_mul_basepoint(k, -A, s))
        val sB = Edwards25519.scalarMult(s, Edwards25519.BASE)
        val kA = Edwards25519.scalarMult(k, a)
        val rPrime = Edwards25519.add(sB, negate(kA))
        return Edwards25519.ristrettoEncode(rPrime).contentEquals(rBytes)
    }

    /** `SigningContext::new(context).bytes(message)` as a fresh merlin transcript. */
    private fun signingTranscript(
        context: ByteArray,
        message: ByteArray,
    ): MerlinTranscript {
        val transcript = MerlinTranscript.new(SIGNING_TRANSCRIPT_LABEL)
        transcript.appendMessage(ByteArray(0), context)
        transcript.appendMessage(LABEL_SIGN_BYTES, message)
        return transcript
    }

    /** `Scalar::from_bytes_mod_order_wide`: reduces 64 little-endian bytes mod l. */
    private fun reduceWide(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray()).mod(Edwards25519.L)

    /** Canonical 32-byte little-endian encoding of a scalar (`Scalar::to_bytes`). */
    private fun le32(value: BigInteger): ByteArray {
        val out = ByteArray(32)
        var v = value
        for (i in 0 until 32) {
            out[i] = (v and BigInteger.valueOf(0xFF)).toInt().toByte()
            v = v.shiftRight(8)
        }
        return out
    }

    /** schnorrkel `check_scalar`: canonical mod-l scalar or null (succeed-fast path included). */
    private fun checkScalar(bytes: ByteArray): BigInteger? {
        val value = BigInteger(1, bytes.reversedArray())
        if (value >= Edwards25519.L) return null
        return if (le32(value).contentEquals(bytes)) value else null
    }

    /** Negates an extended Edwards point: (X:Y:Z:T) → (-X:Y:Z:-T). */
    private fun negate(p: Edwards25519.Point): Edwards25519.Point =
        Edwards25519.Point(
            p.x.negate().mod(Edwards25519.P),
            p.y,
            p.z,
            p.t.negate().mod(Edwards25519.P),
        )

    /** RFC 9496 ristretto255 decompression (dalek 2.1.0 `RistrettoPoint::decompress`). */
    private fun ristrettoDecode(bytes: ByteArray): Edwards25519.Point? {
        if (bytes.size != 32) return null
        val s = BigInteger(1, bytes.reversedArray())
        // 1.b canonical encoding, 1.c s must be nonnegative (even).
        if (s >= Edwards25519.P) return null
        if (s.testBit(0)) return null
        val one = BigInteger.ONE
        val ss = s.multiply(s).mod(Edwards25519.P)
        val u1 = one.subtract(ss).mod(Edwards25519.P) // 1 + as² = 1 - s²
        val u2 = one.add(ss).mod(Edwards25519.P) // 1 - as² = 1 + s²
        val u2Sqr = u2.multiply(u2).mod(Edwards25519.P)
        // v = ad(1+as²)² - (1-as²)², a = -1
        val v =
            D
                .negate()
                .multiply(u1.multiply(u1).mod(Edwards25519.P))
                .subtract(u2Sqr)
                .mod(Edwards25519.P)
        val (ok, i) = sqrtRatioI(one, v.multiply(u2Sqr).mod(Edwards25519.P))
        // The arithmetic below is pure, so it is safe to compute even when [ok]
        // is false; the `when` still yields null in exactly the original cases.
        val dx = i.multiply(u2).mod(Edwards25519.P)
        val dy = i.multiply(dx).multiply(v).mod(Edwards25519.P)
        var x = s.shiftLeft(1).multiply(dx).mod(Edwards25519.P)
        if (x.testBit(0)) x = Edwards25519.P.subtract(x)
        val y = u1.multiply(dy).mod(Edwards25519.P)
        val t = x.multiply(y).mod(Edwards25519.P)
        return when {
            !ok -> null
            y.signum() == 0 -> null
            t.testBit(0) -> null
            else -> Edwards25519.Point(x, y, one, t)
        }
    }

    /** The curve constant d = -121665/121666 mod p (private in [Edwards25519]; recomputed). */
    private val D: BigInteger by lazy {
        BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(Edwards25519.P)).mod(Edwards25519.P)
    }

    private val SQRT_M1: BigInteger by lazy {
        BigInteger.valueOf(2).modPow(Edwards25519.P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), Edwards25519.P)
    }

    /** RFC 9496 sqrt_ratio_i: (was_square, sqrt(u/v)) with the dalek sign convention. */
    private fun sqrtRatioI(
        u: BigInteger,
        v: BigInteger,
    ): Pair<Boolean, BigInteger> {
        val p = Edwards25519.P
        val v3 =
            v
                .multiply(v)
                .mod(p)
                .multiply(v)
                .mod(p)
        val v7 =
            v3
                .multiply(v3)
                .mod(p)
                .multiply(v)
                .mod(p)
        var r =
            u
                .multiply(v3)
                .mod(p)
                .multiply(u.multiply(v7).mod(p).modPow(p.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8)), p))
                .mod(p)
        val check =
            v
                .multiply(r)
                .mod(p)
                .multiply(r)
                .mod(p)
        val correct = check == u.mod(p)
        val flipped = check == p.subtract(u).mod(p)
        val flippedI = check == p.subtract(u).multiply(SQRT_M1).mod(p)
        if (flipped || flippedI) r = r.multiply(SQRT_M1).mod(p)
        return correct or flipped to if (r.testBit(0)) p.subtract(r) else r
    }
}
