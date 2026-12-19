package com.secretarrow.flap.core.crypto

import java.security.SecureRandom
import java.util.Base64

/**
 * Ed25519 did:key identity for the technocore.chat signed lane.
 *
 * - `did:key:z` + base58btc(multicodec `0xed 0x01` ++ 32-byte public key)
 *   (Bitcoin alphabet, no extra checksum), so Ed25519 DIDs always start with
 *   `did:key:z6Mk…`.
 * - Signatures are standard Ed25519 (RFC 8032), returned as base64.
 * - Signed technocore say-URL:
 *   `https://technocore.chat/r/<room>/say-signed/<did>/<sig>/<nonce>/<text>`
 *   where the signed payload is `"<nonce>:<nick>:<text>"` (nonce = unix
 *   seconds at call time; the server checks nonce freshness to block
 *   replay). Path components are percent-encoded. The payload format is an
 *   in-repo assumption — no server spec was available to validate against.
 */
object DidKey {
    /** The `did:key` scheme prefix (base58btc multibase). */
    const val DID_KEY_PREFIX = "did:key:z"

    /** multicodec code prefix for `ed25519-pub`. */
    private val ED25519_MULTICODEC = byteArrayOf(0xed.toByte(), 0x01)

    /** A DID identity: the did:key string and the hex-encoded Ed25519 secret. */
    data class Identity(
        val did: String,
        val secretHex: String,
    )

    private val SECURE_RANDOM = SecureRandom()

    /** Generates a fresh Ed25519 did:key (did:key:z6Mk...). */
    fun create(): Identity {
        val secret = ByteArray(32)
        SECURE_RANDOM.nextBytes(secret)
        val public = Ed25519.publicKey(secret)
        return Identity(didFromPublic(public), Hex.encode(secret))
    }

    /** Builds the did:key string for a 32-byte Ed25519 public key. */
    fun didFromPublic(publicKey: ByteArray): String {
        require(publicKey.size == 32) { "Ed25519 public key must be 32 bytes" }
        val data = ED25519_MULTICODEC + publicKey
        return "$DID_KEY_PREFIX${Base58.encode(data)}"
    }

    /** Validates a did:key string and returns the Ed25519 public key it encodes. */
    fun publicFromDid(did: String): ByteArray {
        require(did.startsWith(DID_KEY_PREFIX)) { "not a did:key string: $did" }
        val data = Base58.decode(did.removePrefix(DID_KEY_PREFIX))
        require(data.size == ED25519_MULTICODEC.size + 32) {
            "did:key must encode ${ED25519_MULTICODEC.size + 32} bytes, got ${data.size}"
        }
        require(data.copyOfRange(0, 2).contentEquals(ED25519_MULTICODEC)) {
            "did:key does not encode an Ed25519 public key"
        }
        return data.copyOfRange(2, data.size)
    }

    /** Signs a message with the Ed25519 key given as hex; returns base64 signature. */
    fun sign(
        secretHex: String,
        message: String,
    ): String {
        val secret = secretFromHex(secretHex)
        return Base64.getEncoder().encodeToString(Ed25519.sign(secret, message.toByteArray(Charsets.UTF_8)))
    }

    /** Verifies a base64 Ed25519 signature against a did:key (or public key hex). */
    fun verify(
        didOrHex: String,
        message: String,
        signatureB64: String,
    ): Boolean =
        try {
            val public =
                if (didOrHex.startsWith(DID_KEY_PREFIX)) {
                    publicFromDid(didOrHex)
                } else {
                    val bytes = Hex.decode(didOrHex)
                    require(bytes.size == 32) { "public key must be 32 bytes, got ${bytes.size}" }
                    bytes
                }
            val signature = Base64.getDecoder().decode(signatureB64)
            if (signature.size != 64) return false
            Ed25519.verify(public, message.toByteArray(Charsets.UTF_8), signature)
        } catch (_: IllegalArgumentException) {
            false
        }

    /** Builds a technocore signed-say URL. */
    fun technocoreSignedUrl(
        secretHex: String,
        room: String,
        nick: String,
        text: String,
    ): String {
        val secret = secretFromHex(secretHex)
        val did = didFromPublic(Ed25519.publicKey(secret))
        val nonce = System.currentTimeMillis() / 1000
        val payload = "$nonce:$nick:$text"
        val signature = Base64.getEncoder().encodeToString(Ed25519.sign(secret, payload.toByteArray(Charsets.UTF_8)))
        return "https://technocore.chat/r/${urlEncode(room)}/say-signed/${urlEncode(did)}/${urlEncode(signature)}/$nonce/${urlEncode(text)}"
    }

    private fun secretFromHex(secretHex: String): ByteArray {
        val bytes = Hex.decode(secretHex.trim())
        require(bytes.size == 32) { "secret key must be 32 bytes, got ${bytes.size}" }
        return bytes
    }

    /**
     * Percent-encodes a URL path component (RFC 3986 unreserved chars + `:`,
     * which is safe inside a path segment, stay literal).
     */
    internal fun urlEncode(s: String): String {
        val out = StringBuilder(s.length)
        for (byte in s.toByteArray(Charsets.UTF_8)) {
            when (byte.toInt()) {
                in 'A'.code..'Z'.code, in 'a'.code..'z'.code, in '0'.code..'9'.code,
                '-'.code, '_'.code, '.'.code, '~'.code, ':'.code,
                -> out.append(byte.toInt().toChar())

                else -> out.append("%%%02X".format(byte.toInt() and 0xFF))
            }
        }
        return out.toString()
    }
}
