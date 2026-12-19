package com.secretarrow.flap.core.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA512 (PKCS #5 v2.1) accepting **binary** passwords.
 *
 * javax.crypto's SecretKeyFactory/PBEKeySpec converts char[] passwords via
 * UTF-8, which would corrupt binary keys — and Substrate's seed derivation
 * (polkadot.js `mnemonicToMiniSecret` / the substrate-bip39 crate) uses the
 * raw BIP39 *entropy bytes* as the password. This implementation feeds the
 * entropy straight into HMAC-SHA512 as a raw key. Validated against the
 * python3 hashlib.pbkdf2_hmac reference vector (see WalletKeysTest).
 */
object Pbkdf2 {
    private const val HLEN = 64 // SHA-512

    fun hmacSha512(
        password: ByteArray,
        iterations: Int,
        dkLen: Int,
        salt: ByteArray,
    ): ByteArray {
        require(iterations >= 1) { "iterations must be >= 1" }
        require(dkLen >= 1) { "derived key length must be >= 1" }
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(0) else password, "HmacSHA512"))

        val blocks = (dkLen + HLEN - 1) / HLEN
        val out = ByteArray(dkLen)
        for (block in 1..blocks) {
            // U1 = PRF(password, salt || INT_32_BE(block))
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    ((block ushr 24) and 0xFF).toByte(),
                    ((block ushr 16) and 0xFF).toByte(),
                    ((block ushr 8) and 0xFF).toByte(),
                    (block and 0xFF).toByte(),
                ),
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                mac.update(u)
                u = mac.doFinal()
                for (i in t.indices) {
                    t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
            }
            val offset = (block - 1) * HLEN
            val count = minOf(HLEN, dkLen - offset)
            t.copyInto(out, offset, 0, count)
        }
        return out
    }
}
