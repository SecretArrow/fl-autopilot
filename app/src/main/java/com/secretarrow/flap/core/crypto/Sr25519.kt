package com.secretarrow.flap.core.crypto

import java.math.BigInteger

/**
 * Pure-Kotlin sr25519 public-key derivation, polkadot.js / Substrate compatible.
 *
 * Pipeline (validated against sp-core sr25519 test vectors and the live FLOP
 * testnet, 2026-12-07):
 * 1. `h = SHA512(miniSecret)`;
 * 2. `scalar = clamp(h[0..32])` (ed25519-style clamping, schnorrkel
 *    `ExpansionMode::Ed25519`);
 * 3. `s = scalar // 8` (clean cofactor representation);
 * 4. `public = ristretto255(s · B)`.
 */
internal object Sr25519 {
    fun publicKeyFromMiniSecret(miniSecret: ByteArray): ByteArray {
        require(miniSecret.size == 32) { "mini secret must be 32 bytes" }
        val (scalar, _) = Edwards25519.expandSecret(miniSecret)
        val s = scalar.divide(BigInteger.valueOf(8))
        return Edwards25519.ristrettoEncode(Edwards25519.scalarMult(s, Edwards25519.BASE))
    }
}
