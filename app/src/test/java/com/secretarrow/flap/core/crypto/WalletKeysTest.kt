package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * sr25519 wallet derivation tests, validated against Substrate sp-core sr25519
 * test vectors and the live FLOP testnet (2026-12-07) — the same vectors the
 * Rust core asserted.
 */
class WalletKeysTest {
    private val zeroEntropyPhrase =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test
    fun `sr25519 expansion reproduces sp-core vector 1`() {
        val seed = Hex.decode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val keys = WalletKeys.keysFromSeed(seed)
        assertEquals("44a996beb1eef7bdcab976ab6d2ca26104834164ecf28fb375600576fcc6eb0f", keys.publicKeyHex)
        assertTrue(keys.address.startsWith("5"))
        assertEquals(42, Ss58.decode(keys.address).first)
    }

    @Test
    fun `sr25519 expansion reproduces sp-core vector 2`() {
        val seed = "12345678901234567890123456789012".toByteArray(Charsets.UTF_8)
        val keys = WalletKeys.keysFromSeed(seed)
        assertEquals("741c08a06f41c596608f6774259bd9043304adfa5d3eea62760bd9be97634d63", keys.publicKeyHex)
    }

    @Test
    fun `the 32-zero-byte mini secret expands to the validated key`() {
        // python3 reference (scripts/gen_vectors.py).
        val public = Sr25519.publicKeyFromMiniSecret(ByteArray(32))
        assertEquals("def12e42f3e487e9b14095aa8d5cc16a33491f1b50dadcf8811d1480f3fa8627", Hex.encode(public))
    }

    @Test
    fun `substrate seed matches the python PBKDF2 reference`() {
        val seed = WalletKeys.substrateSeed(ByteArray(16), "")
        assertEquals(
            "4ed8d4b17698ddeaa1f1559f152f87b5d472f725ca86d341bd0276f1b61197e2",
            Hex.encode(seed),
        )
    }

    @Test
    fun `substrate seed is deterministic and password sensitive`() {
        val entropy = ByteArray(16) { 7 }
        val a = WalletKeys.substrateSeed(entropy, "")
        val b = WalletKeys.substrateSeed(entropy, "")
        val c = WalletKeys.substrateSeed(entropy, "pw")
        assertTrue(a.contentEquals(b))
        assertFalse(a.contentEquals(c))
        // The seed equals the first 32 bytes of the full 64-byte PBKDF2 output.
        val full = Pbkdf2.hmacSha512(entropy, 2048, 64, "mnemonicpw".toByteArray(Charsets.UTF_8))
        assertTrue(c.contentEquals(full.copyOfRange(0, 32)))
    }

    @Test
    fun `zero entropy phrase imports the live-validated deterministic wallet`() {
        val keys = WalletKeys.importWallet(zeroEntropyPhrase)
        assertEquals("5EPCUjPxiHAcNooYipQFWr9NmmXJKpNG5RhcntXwbtUySrgH", keys.address)
        assertEquals("66933bd1f37070ef87bd1198af3dacceb095237f803f3d32b173e6b425ed7972", keys.publicKeyHex)
        val again = WalletKeys.importWallet(zeroEntropyPhrase)
        assertEquals(keys.address, again.address)
        assertEquals(keys.publicKeyHex, again.publicKeyHex)
    }

    @Test
    fun `generateMnemonic produces valid phrases of the requested length`() {
        for (words in listOf(12, 24)) {
            val mnemonic = WalletKeys.generateMnemonic(words)
            assertEquals(words, mnemonic.split(" ").size)
            assertTrue(WalletKeys.verifyMnemonic(mnemonic))
        }
        assertThrows(IllegalArgumentException::class.java) { WalletKeys.generateMnemonic(15) }
    }

    @Test
    fun `importWallet rejects invalid phrases`() {
        assertThrows(IllegalArgumentException::class.java) {
            WalletKeys.importWallet("definitely not a valid mnemonic")
        }
        assertFalse(WalletKeys.verifyMnemonic(""))
    }
}
