package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** SS58 encode/decode validated against the live-validated FLOP/Polkadot vectors. */
class Ss58Test {
    private val alicePub =
        Hex.decode("d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d")
    private val faucetPub =
        Hex.decode("18098fdc62cf4e1b65ec830307180bad84e10561e853183f9d48c24c088da625")

    @Test
    fun `encodes the validated Alice vector (format 42)`() {
        assertEquals(
            "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY",
            Ss58.encode(alicePub, 42),
        )
    }

    @Test
    fun `encodes the validated faucet signer vector (format 42)`() {
        assertEquals(
            "5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw",
            Ss58.encode(faucetPub, 42),
        )
    }

    @Test
    fun `checksum uses the first two bytes of a full blake2b-512 digest`() {
        // python3: blake2b(b"SS58PRE" + bytes([42]) + alicePub, digest_size=64)[:2]
        val body = byteArrayOf(42.toByte()) + alicePub
        val checksum = Blake2b.digest("SS58PRE".toByteArray() + body, 64).copyOfRange(0, 2)
        assertEquals("1d21", Hex.encode(checksum))
        val decoded = Base58.decode(Ss58.encode(alicePub, 42))
        assertArrayEquals(checksum, decoded.copyOfRange(decoded.size - 2, decoded.size))
    }

    @Test
    fun `decode round-trips the validated addresses`() {
        val (format42, alice) = Ss58.decode("5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY")
        assertEquals(42, format42)
        assertTrue(alice.contentEquals(alicePub))
        val (format42b, faucet) = Ss58.decode("5CcDr5BcVWGqdyk7EK3S43PPd4E1yTFHPMGjtjqvRLttgXtw")
        assertEquals(42, format42b)
        assertTrue(faucet.contentEquals(faucetPub))
    }

    @Test
    fun `two-byte formats round-trip`() {
        val encoded = Ss58.encode(alicePub, 1000)
        val (format, public) = Ss58.decode(encoded)
        assertEquals(1000, format)
        assertTrue(public.contentEquals(alicePub))
    }

    @Test
    fun `rejects tampered addresses`() {
        // Changing the final (checksum) character must fail verification.
        assertThrows(IllegalArgumentException::class.java) {
            Ss58.decode("5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQZ")
        }
        // Valid base58 but far too short.
        assertThrows(IllegalArgumentException::class.java) { Ss58.decode("111111111111") }
        // Not base58 at all.
        assertThrows(IllegalArgumentException::class.java) { Ss58.decode("not base58!!") }
    }

    @Test
    fun `isValid reports format mismatches`() {
        assertTrue(Ss58.isValid("5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY", 42))
        assertEquals(false, Ss58.isValid("5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY", 0))
        assertEquals(false, Ss58.isValid("garbage", 42))
    }
}
