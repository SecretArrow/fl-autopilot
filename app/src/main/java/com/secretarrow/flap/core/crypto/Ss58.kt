package com.secretarrow.flap.core.crypto

/**
 * SS58 encoding for Substrate addresses (FLOP testnet uses format 42).
 *
 * Algorithm (live-validated 2026-12-07 against the FLOP testnet):
 * - `body      = [format byte(s)] ++ pubkey(32)`
 * - `checksum  = blake2b-512("SS58PRE" ++ body)[0..2]` — the first two bytes
 *   of a **64-byte** digest, NOT a 2-byte blake2b digest (they differ!)
 * - `address   = base58btc(body ++ checksum)` (plain base58, no extra checksum)
 *
 * Validated vectors (format 42):
 * - `d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d`
 *   → `5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY` (Substrate //Alice)
 * - `18098fdc62cf4e1b65ec830307180bad84e10561e853183f9d48c24c088da625`
 *   → `5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw` (faucet signer)
 */
object Ss58 {
    /** SS58 prefix hashed before the body when computing the checksum. */
    private const val SS58_PRE = "SS58PRE"

    /** SS58 format of the FLOP testnet. */
    const val FLOP_FORMAT: Int = 42

    /** Encodes a 32-byte public key into an SS58 address with the given format. */
    fun encode(
        publicKey: ByteArray,
        format: Int = FLOP_FORMAT,
    ): String {
        require(publicKey.size == 32) { "SS58 expects a 32-byte public key" }
        val prefix = formatPrefix(format)
        val body = ByteArray(prefix.size + 32)
        prefix.copyInto(body)
        publicKey.copyInto(body, prefix.size)
        val checksum = checksum(body)
        val full = body + checksum
        return Base58.encode(full)
    }

    /**
     * Decodes an SS58 address into (format, 32-byte public key), verifying the
     * blake2b-512 checksum. Throws on bad base58, bad length, an unsupported
     * prefix or a checksum mismatch (tamper rejection).
     */
    fun decode(address: String): Pair<Int, ByteArray> {
        val decoded = Base58.decode(address.trim())
        require(decoded.size >= 5) { "SS58 address too short: ${decoded.size} bytes" }
        val prefixLen =
            prefixLen(decoded[0].toInt() and 0xFF)
                ?: throw IllegalArgumentException(
                    "unsupported SS58 prefix byte 0x%02x (reserved)".format(decoded[0]),
                )
        require(decoded.size == prefixLen + 34) {
            "unexpected SS58 address length: ${decoded.size} bytes (want ${prefixLen + 34})"
        }
        val format = decodeFormat(decoded.copyOfRange(0, prefixLen))
        val bodyEnd = prefixLen + 32
        val given = decoded.copyOfRange(bodyEnd, bodyEnd + 2)
        val expected = checksum(decoded.copyOfRange(0, bodyEnd))
        require(given.contentEquals(expected)) { "SS58 checksum mismatch" }
        return format to decoded.copyOfRange(prefixLen, bodyEnd)
    }

    /** True when [address] is a well-formed SS58 address for [format]. */
    fun isValid(
        address: String,
        format: Int = FLOP_FORMAT,
    ): Boolean =
        try {
            val (decodedFormat, _) = decode(address)
            decodedFormat == format
        } catch (_: IllegalArgumentException) {
            false
        }

    /** First two bytes of blake2b-512 over "SS58PRE" ++ body. */
    private fun checksum(body: ByteArray): ByteArray {
        val digest = Blake2b.digest(SS58_PRE.toByteArray(Charsets.US_ASCII) + body, 64)
        return byteArrayOf(digest[0], digest[1])
    }

    /** 1-byte prefix for formats 0..=63, 2-byte registry form for 64..=16383. */
    private fun formatPrefix(format: Int): ByteArray =
        if (format < 64) {
            byteArrayOf(format.toByte())
        } else {
            byteArrayOf(((format shr 8) or 0x40).toByte(), (format and 0xff).toByte())
        }

    /** Number of prefix bytes implied by the first address byte. */
    private fun prefixLen(first: Int): Int? =
        when (first) {
            in 0x00..0x3f -> 1
            in 0x40..0x7f -> 2
            else -> null // reserved for future multi-byte prefixes
        }

    /** Recovers the format value from the prefix bytes. */
    private fun decodeFormat(prefix: ByteArray): Int =
        if (prefix.size == 1) {
            prefix[0].toInt() and 0xFF
        } else {
            ((prefix[0].toInt() and 0x3f) shl 8) or (prefix[1].toInt() and 0xFF)
        }
}
