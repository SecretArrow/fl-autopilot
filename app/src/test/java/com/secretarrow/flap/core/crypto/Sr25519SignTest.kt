package com.secretarrow.flap.core.crypto

import com.secretarrow.flap.core.chain.FlConstants
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * sr25519 signing/verification against the faucet claim vectors in
 * `src/test/resources/claim-vectors.json` (polkadot.js-compatible, SigningContext
 * "substrate").
 *
 * What each vector kind asserts and why:
 * - `fixedSet[6]` — edge-case mini secrets with faucet-shaped messages. The
 *   signatures must reproduce **byte-exactly**: sr25519 signing is deterministic
 *   under schnorrkel's `attach_test_vector_rng` convention (the transcript RNG's
 *   external randomness is 32 zero bytes), which is the convention
 *   [Sr25519Signing.signSeed] implements. The vector signatures were captured
 *   from `@scure/sr25519` 0.2.0 (the signer inside @polkadot/util-crypto 14.0.3)
 *   with the external randomness zeroed, so they are independent ground truth —
 *   a byte-exact match proves the Merlin/STROBE/schnorrkel port is faithful.
 *   (The ORIGINAL captures were taken from a randomized signer and could not be
 *   reproduced by any deterministic implementation; they were re-captured
 *   deterministically — see the QA report of 2026-12-08.)
 * - `live` / `liveSuccess` — real wallet phrases and real server-accepted
 *   signatures. Those signatures were produced with a RANDOM transcript nonce,
 *   so byte-exact reproduction is impossible by construction; here we assert the
 *   properties the faucet actually depends on: the phrase derives the recorded
 *   address/mini-secret, and the server-accepted signature verifies.
 */
class Sr25519SignTest {
    // ------------------------------------------------------------------
    // Vector loading
    // ------------------------------------------------------------------

    @Serializable
    private data class FixedVector(
        val miniSecretHex: String,
        val publicKeyHex: String,
        val address: String,
        val message: String,
        val signatureHex: String,
    )

    @Serializable
    private data class LiveVector(
        val mnemonic: String,
        val miniSecretHex: String,
        val address: String,
        val nonce: String,
        val message: String,
        val signature: String,
    )

    @Serializable
    private data class LiveSuccessVector(
        val nonce: String,
        val message: String,
        val signature: String,
    )

    @Serializable
    private data class ClaimVectors(
        val fixedSet: List<FixedVector> = emptyList(),
        val live: LiveVector? = null,
        val liveSuccess: LiveSuccessVector? = null,
    )

    private fun loadVectors(): ClaimVectors {
        val stream =
            javaClass.classLoader?.getResourceAsStream(VECTORS_RESOURCE)
                ?: error("missing test resource: $VECTORS_RESOURCE")
        val text = stream.readBytes().decodeToString()
        return json.decodeFromString<ClaimVectors>(text)
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val vectors by lazy { loadVectors() }

    // ------------------------------------------------------------------
    // fixedSet — deterministic byte-exact signing
    // ------------------------------------------------------------------

    @Test
    fun `fixedSet contains the six edge-case vectors`() {
        assertEquals(6, vectors.fixedSet.size)
    }

    @Test
    fun `signSeed reproduces every fixedSet vector byte-exactly`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            val signature = Sr25519Signing.signSeed(vector.miniSecretHex, vector.message)
            assertEquals(
                "fixedSet[$index] signature mismatch for ${vector.miniSecretHex}",
                vector.signatureHex,
                signature,
            )
        }
    }

    @Test
    fun `signSeed output has the sr25519 wire format`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            val signature = Sr25519Signing.signSeed(vector.miniSecretHex, vector.message)
            assertTrue("fixedSet[$index] must start with 0x", signature.startsWith("0x"))
            assertEquals("fixedSet[$index] must be 64 bytes of hex", 130, signature.length)
            assertEquals(
                "fixedSet[$index] hex must be lowercase",
                signature.lowercase(),
                signature,
            )
        }
    }

    @Test
    fun `signSeed is deterministic for the same seed and message`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            val first = Sr25519Signing.signSeed(vector.miniSecretHex, vector.message)
            val second = Sr25519Signing.signSeed(vector.miniSecretHex, vector.message)
            assertEquals("fixedSet[$index] signing must be deterministic", first, second)
        }
    }

    @Test
    fun `fixedSet mini secrets derive the recorded public keys and addresses`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            val keys = WalletKeys.keysFromSeed(Hex.decode(vector.miniSecretHex.removePrefix("0x")))
            assertEquals(
                "fixedSet[$index] public key mismatch",
                // The vector stores the key 0x-prefixed; WalletKeys exposes bare hex.
                vector.publicKeyHex.removePrefix("0x").lowercase(),
                keys.publicKeyHex,
            )
            assertEquals("fixedSet[$index] address mismatch", vector.address, keys.address)
        }
    }

    @Test
    fun `every captured fixedSet signature verifies against its public key`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            assertTrue(
                "fixedSet[$index] captured signature must verify",
                Sr25519Signing.verify(vector.signatureHex, vector.message, vector.publicKeyHex),
            )
        }
    }

    @Test
    fun `every self-signed fixedSet signature round-trips through verify`() {
        vectors.fixedSet.forEachIndexed { index, vector ->
            val signature = Sr25519Signing.signSeed(vector.miniSecretHex, vector.message)
            assertTrue(
                "fixedSet[$index] own signature must verify",
                Sr25519Signing.verify(signature, vector.message, vector.publicKeyHex),
            )
        }
    }

    @Test
    fun `signSeed tolerates uppercase and missing 0x prefix`() {
        val vector = vectors.fixedSet.first()
        val unprefixed = vector.miniSecretHex.removePrefix("0x")
        assertEquals(
            Sr25519Signing.signSeed(vector.miniSecretHex, vector.message),
            Sr25519Signing.signSeed(unprefixed, vector.message),
        )
        assertEquals(
            Sr25519Signing.signSeed(vector.miniSecretHex, vector.message),
            Sr25519Signing.signSeed(unprefixed.uppercase(), vector.message),
        )
    }

    @Test
    fun `signSeed rejects a wrong-length mini secret`() {
        assertThrows(IllegalArgumentException::class.java) {
            Sr25519Signing.signSeed("00".repeat(16), "short")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Sr25519Signing.signSeed("zz", "short")
        }
    }

    // ------------------------------------------------------------------
    // verify() — negative cases
    // ------------------------------------------------------------------

    @Test
    fun `verify rejects a signature with one flipped byte in R`() {
        val vector = vectors.fixedSet.first()
        val mutated = flipHexByte(vector.signatureHex, byteIndex = 7)
        assertFalse(Sr25519Signing.verify(mutated, vector.message, vector.publicKeyHex))
    }

    @Test
    fun `verify rejects a signature with one flipped byte in s`() {
        val vector = vectors.fixedSet.first()
        val mutated = flipHexByte(vector.signatureHex, byteIndex = 40)
        assertFalse(Sr25519Signing.verify(mutated, vector.message, vector.publicKeyHex))
    }

    @Test
    fun `verify rejects a modified message`() {
        val vector = vectors.fixedSet.first()
        assertFalse(
            Sr25519Signing.verify(
                vector.signatureHex,
                vector.message + " tampered",
                vector.publicKeyHex,
            ),
        )
    }

    @Test
    fun `verify rejects a signature under a different public key`() {
        val vector = vectors.fixedSet.first()
        val otherKey = vectors.fixedSet[1].publicKeyHex
        assertFalse(Sr25519Signing.verify(vector.signatureHex, vector.message, otherKey))
    }

    @Test
    fun `verify rejects malformed signature hex`() {
        val vector = vectors.fixedSet.first()
        // Non-hex characters.
        assertFalse(Sr25519Signing.verify("0x" + "zz".repeat(32), vector.message, vector.publicKeyHex))
        // Wrong length (62 bytes).
        assertFalse(Sr25519Signing.verify("0x" + "ab".repeat(31), vector.message, vector.publicKeyHex))
        // Empty input.
        assertFalse(Sr25519Signing.verify("", vector.message, vector.publicKeyHex))
    }

    @Test
    fun `verify rejects malformed public key hex`() {
        val vector = vectors.fixedSet.first()
        assertFalse(Sr25519Signing.verify(vector.signatureHex, vector.message, "0x" + "qq".repeat(32)))
        assertFalse(Sr25519Signing.verify(vector.signatureHex, vector.message, "0xab"))
    }

    @Test
    fun `verify rejects a signature without the schnorrkel marker bit`() {
        val vector = vectors.fixedSet.first()
        // Byte 63 carries the schnorrkel/ed25519 marker in its top bit.
        val markerless = clearTopBitOfLastByte(vector.signatureHex)
        assertFalse(Sr25519Signing.verify(markerless, vector.message, vector.publicKeyHex))
    }

    // ------------------------------------------------------------------
    // signMnemonic — the WalletKeys path the faucet pipeline uses
    // ------------------------------------------------------------------

    @Test
    fun `signMnemonic signs the faucet-shaped message for the known test phrase`() {
        val keys = WalletKeys.importWallet(KNOWN_TEST_PHRASE)
        // The phrase is the live-validated deterministic wallet from WalletKeysTest.
        assertEquals("5EPCUjPxiHAcNooYipQFWr9NmmXJKpNG5RhcntXwbtUySrgH", keys.address)
        val message = faucetMessage(keys.address, nonce = "1796699656234")
        val signature = Sr25519Signing.signMnemonic(KNOWN_TEST_PHRASE, message)

        assertTrue(signature.startsWith("0x"))
        assertEquals(64, Hex.decode(signature.removePrefix("0x")).size)
        assertEquals(128, signature.removePrefix("0x").length)
        assertEquals(signature.lowercase(), signature)
        assertTrue(Sr25519Signing.verify(signature, message, keys.publicKeyHex))
        // Deterministic: the same phrase and message always produce the same signature.
        assertEquals(signature, Sr25519Signing.signMnemonic(KNOWN_TEST_PHRASE, message))
    }

    @Test
    fun `signMnemonic and signSeed agree on the same underlying key`() {
        val entropy = Bip39.toEntropy(KNOWN_TEST_PHRASE)
        val seed = WalletKeys.substrateSeed(entropy, "")
        val message = faucetMessage(WalletKeys.keysFromSeed(seed).address, nonce = "42")
        assertEquals(
            Sr25519Signing.signSeed(Hex.encode(seed), message),
            Sr25519Signing.signMnemonic(KNOWN_TEST_PHRASE, message),
        )
    }

    @Test
    fun `signMnemonic rejects invalid phrases`() {
        assertThrows(IllegalArgumentException::class.java) {
            Sr25519Signing.signMnemonic("not a real mnemonic", faucetMessage(TEST_ADDRESS_PLACEHOLDER, nonce = "1"))
        }
    }

    // ------------------------------------------------------------------
    // live vectors — real wallet, real server-accepted signatures
    // ------------------------------------------------------------------

    @Test
    fun `live mnemonic derives the recorded mini secret and address`() {
        val live = requireNotNull(vectors.live)
        val entropy = Bip39.toEntropy(live.mnemonic)
        val seed = WalletKeys.substrateSeed(entropy, "")
        assertEquals(
            "live mnemonic must derive the recorded mini secret",
            live.miniSecretHex.lowercase(),
            "0x" + Hex.encode(seed),
        )
        val keys = WalletKeys.keysFromSeed(seed)
        assertEquals("live mnemonic must derive the recorded address", live.address, keys.address)
    }

    @Test
    fun `live wallet signs the live claim message and verifies`() {
        val live = requireNotNull(vectors.live)
        val keys = WalletKeys.keysFromSeed(Hex.decode(live.miniSecretHex.removePrefix("0x")))
        // The recorded live message is the canonical faucet claim format for the
        // recorded nonce — the same shape the repository pipeline builds.
        assertEquals(
            live.message,
            listOf(FAUCET_MESSAGE_PREFIX, FlConstants.D10_GENESIS_HASH, live.address, live.nonce).joinToString("|"),
        )
        val own = Sr25519Signing.signSeed(live.miniSecretHex, live.message)
        assertTrue("own live-signature must verify", Sr25519Signing.verify(own, live.message, keys.publicKeyHex))
    }

    @Test
    fun `liveSuccess server-accepted signature verifies against the live wallet key`() {
        val live = requireNotNull(vectors.live)
        val liveSuccess = requireNotNull(vectors.liveSuccess)
        val keys = WalletKeys.keysFromSeed(Hex.decode(live.miniSecretHex.removePrefix("0x")))
        assertTrue(
            "the faucet-accepted signature must verify against the live wallet public key",
            Sr25519Signing.verify(liveSuccess.signature, liveSuccess.message, keys.publicKeyHex),
        )
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Flips one bit of the decoded signature bytes and re-encodes as `0x` hex. */
    private fun flipHexByte(
        signatureHex: String,
        byteIndex: Int,
    ): String {
        val bytes = Hex.decode(signatureHex.removePrefix("0x"))
        bytes[byteIndex] = (bytes[byteIndex].toInt() xor 0x01).toByte()
        return "0x" + Hex.encode(bytes)
    }

    /** Clears the schnorrkel marker bit (top bit of signature byte 63). */
    private fun clearTopBitOfLastByte(signatureHex: String): String {
        val bytes = Hex.decode(signatureHex.removePrefix("0x"))
        bytes[63] = (bytes[63].toInt() and 0x7F).toByte()
        return "0x" + Hex.encode(bytes)
    }

    /** The exact claim message format the faucet pipeline signs. */
    private fun faucetMessage(
        address: String,
        nonce: String,
    ): String = listOf(FAUCET_MESSAGE_PREFIX, FlConstants.D10_GENESIS_HASH, address, nonce).joinToString("|")

    private companion object {
        const val VECTORS_RESOURCE = "claim-vectors.json"
        const val FAUCET_MESSAGE_PREFIX = "flop-faucet-agent/v1"
        const val TEST_ADDRESS_PLACEHOLDER = "5D4TqhthesfEA2MyWnMCP7Sapjk8FQJmJDaB9RxWH5CPiPvs"

        /** The fixed, live-validated 12-word phrase from WalletKeysTest. */
        const val KNOWN_TEST_PHRASE =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    }
}
