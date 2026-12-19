package com.secretarrow.flap.core.crypto

/**
 * sr25519 (schnorrkel) message signing and verification, polkadot.js-compatible
 * (SigningContext "substrate" — the context @polkadot/wasm-crypto uses, and the
 * one the FLOP faucet verifies against).
 *
 * Signatures are 64 raw bytes — the ristretto255-compressed nonce point `R`
 * followed by the little-endian scalar `s`, with schnorrkel's marker bit set
 * in the top bit of byte 63 — returned as `0x` + 128 lowercase hex characters.
 * Signing is deterministic (transcript-derived nonces, schnorrkel's
 * `attach_test_vector_rng` convention), so the polkadot.js vectors in
 * `src/test/resources/claim-vectors.json` reproduce byte-exactly.
 */
object Sr25519Signing {
    /** Signs [message] with the sr25519 key derived from a valid BIP39 [mnemonic]; 0x-hex 64 bytes. */
    fun signMnemonic(
        mnemonic: String,
        message: String,
    ): String {
        val entropy = Bip39.toEntropy(mnemonic)
        val miniSecret = WalletKeys.substrateSeed(entropy, "")
        return signSeedBytes(miniSecret, message.toByteArray(Charsets.UTF_8))
    }

    /** Signs [message] with a raw 32-byte mini secret (hex, optional 0x, any case). */
    fun signSeed(
        miniSecretHex: String,
        message: String,
    ): String = signSeedBytes(decodeHex32(miniSecretHex), message.toByteArray(Charsets.UTF_8))

    /** Verifies a 0x-hex sr25519 signature against the given 0x-hex public key. */
    fun verify(
        signatureHex: String,
        message: String,
        publicKeyHex: String,
    ): Boolean {
        val signature = decodeHexOrNull(signatureHex) ?: return false
        val publicKey = decodeHexOrNull(publicKeyHex) ?: return false
        return Sr25519Sign.verify(publicKey, message.toByteArray(Charsets.UTF_8), signature)
    }

    private fun signSeedBytes(
        miniSecret: ByteArray,
        message: ByteArray,
    ): String = "0x" + Hex.encode(Sr25519Sign.sign(miniSecret, message))

    /** Decodes hex, tolerating an optional `0x`/`0X` prefix and any letter case. */
    private fun decodeHexOrNull(hex: String): ByteArray? =
        try {
            Hex.decode(strip0x(hex))
        } catch (_: IllegalArgumentException) {
            null
        }

    /** Decodes hex (optional `0x`/`0X` prefix) and requires exactly 32 bytes. */
    private fun decodeHex32(hex: String): ByteArray {
        val bytes = Hex.decode(strip0x(hex))
        require(bytes.size == 32) { "mini secret must be 32 bytes, got ${bytes.size}" }
        return bytes
    }

    /** True when [hex] starts with an ASCII `0x`/`0X` prefix (either letter case). */
    private fun hasHexPrefix(hex: String): Boolean = hex.length >= 2 && hex[0] == '0' && (hex[1] == 'x' || hex[1] == 'X')

    private fun strip0x(hex: String): String = if (hasHexPrefix(hex)) hex.substring(2) else hex
}
