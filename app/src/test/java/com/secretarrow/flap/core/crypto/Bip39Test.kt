package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BIP39 mnemonic tests: canonical zero-entropy vector, checksum rejection,
 * generation round-trips.
 */
class Bip39Test {
    private val zeroEntropyPhrase =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test
    fun `the canonical zero-entropy phrase is valid`() {
        assertTrue(Bip39.verify(zeroEntropyPhrase))
        val entropy = Bip39.toEntropy(zeroEntropyPhrase)
        assertEquals(16, entropy.size)
        assertTrue(entropy.all { it.toInt() == 0 })
    }

    @Test
    fun `entropy to mnemonic reproduces the zero-entropy vector`() {
        assertEquals(zeroEntropyPhrase, Bip39.entropyToPhrase(ByteArray(16)))
    }

    @Test
    fun `twelve abandons fail the checksum`() {
        assertFalse(
            Bip39.verify(
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon",
            ),
        )
    }

    @Test
    fun `a wrong word count is rejected`() {
        // 13 words is not a legal BIP39 length.
        assertFalse(
            Bip39.verify(
                "$zeroEntropyPhrase ability",
            ),
        )
        assertFalse(Bip39.verify(""))
        assertFalse(Bip39.verify("not a mnemonic phrase at all"))
    }

    @Test
    fun `generate produces valid 12 and 24 word phrases`() {
        for (words in listOf(12, 24)) {
            val mnemonic = Bip39.generate(words)
            assertEquals(words, mnemonic.split(" ").size)
            assertTrue(Bip39.verify(mnemonic))
        }
    }

    @Test
    fun `generate rejects unsupported lengths`() {
        val error =
            assertThrows(IllegalArgumentException::class.java) { Bip39.generate(15) }
        assertEquals("mnemonic length must be 12 or 24 words, got 15", error.message)
        assertThrows(IllegalArgumentException::class.java) { Bip39.generate(0) }
    }

    @Test
    fun `whitespace normalization accepts extra spaces and newlines`() {
        assertTrue(Bip39.verify(zeroEntropyPhrase.replace(" ", "  \n")))
    }

    @Test
    fun `all 2048 words are unique and the list boundaries match the canonical file`() {
        assertEquals(2048, Bip39Wordlist.WORDS.size)
        assertEquals("abandon", Bip39Wordlist.WORDS.first())
        assertEquals("zoo", Bip39Wordlist.WORDS.last())
        assertEquals(2048, Bip39Wordlist.WORDS.toSet().size)
    }
}
