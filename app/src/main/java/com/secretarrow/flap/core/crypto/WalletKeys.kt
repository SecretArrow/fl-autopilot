package com.secretarrow.flap.core.crypto

/**
 * BIP39 mnemonic → sr25519 (Substrate) wallet derivation, polkadot.js-compatible.
 *
 * Derivation (validated against the FLOP testnet and the sp-core sr25519 test
 * vectors, 2026-12-07):
 * `seed = PBKDF2-HMAC-SHA512(password = entropy, salt = "mnemonic" + password,
 * 2048 rounds)[0..32]` — the **entropy** is the PBKDF2 password (this is the
 * Substrate variant, NOT the BIP39 phrase-based seed) — then
 * `sr25519 MiniSecretKey(seed).expand_to_keypair(ExpansionMode::Ed25519)` and
 * SS58 encoding (format 42).
 */
object WalletKeys {
    /** SS58 prefix of the FLOP testnet. */
    const val FLOP_SS58_FORMAT: Int = Ss58.FLOP_FORMAT

    /** The wallet derivation result: SS58 address + public key hex. */
    data class Keys(
        val address: String,
        val publicKeyHex: String,
    )

    /** Generates a BIP39 mnemonic with 12 or 24 words (English wordlist). */
    fun generateMnemonic(words: Int): String = Bip39.generate(words)

    /** Returns true when the mnemonic is a valid BIP39 phrase. */
    fun verifyMnemonic(mnemonic: String): Boolean = Bip39.verify(mnemonic)

    /**
     * Derives the sr25519 SS58 address (format 42) from a BIP39 mnemonic.
     * Throws [IllegalArgumentException] on an invalid phrase.
     */
    fun importWallet(mnemonic: String): Keys {
        val entropy = Bip39.toEntropy(mnemonic)
        return walletFromEntropy(entropy, "")
    }

    /** entropy + password → PBKDF2 seed → sr25519 keypair → (SS58 address, public key). */
    private fun walletFromEntropy(
        entropy: ByteArray,
        password: String,
    ): Keys = keysFromSeed(substrateSeed(entropy, password))

    /**
     * Substrate seed derivation: PBKDF2-HMAC-SHA512 over the *entropy* (not the
     * phrase) with salt `"mnemonic" + password`, 2048 rounds, first 32 bytes.
     * Mirrors the `substrate-bip39` crate / polkadot.js `mnemonicToMiniSecret`.
     */
    fun substrateSeed(
        entropy: ByteArray,
        password: String = "",
    ): ByteArray {
        val salt = ("mnemonic" + password).toByteArray(Charsets.UTF_8)
        return Pbkdf2.hmacSha512(entropy, 2048, 64, salt).copyOfRange(0, 32)
    }

    /**
     * Mini secret (32-byte substrate seed) → sr25519 public key via the Ed25519
     * expansion mode → SS58 address format 42. Validated against Substrate
     * sp-core's sr25519 test vectors (see WalletKeysTest).
     */
    fun keysFromSeed(seed: ByteArray): Keys {
        require(seed.size == 32) { "invalid sr25519 seed: want 32 bytes, got ${seed.size}" }
        val public = Sr25519.publicKeyFromMiniSecret(seed)
        return Keys(Ss58.encode(public, FLOP_SS58_FORMAT), Hex.encode(public))
    }
}
