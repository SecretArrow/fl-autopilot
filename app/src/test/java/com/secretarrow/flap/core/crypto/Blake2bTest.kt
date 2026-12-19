package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** BLAKE2b validated against hashlib.blake2b reference digests and SS58 usage. */
class Blake2bTest {
    private val faucetPub = Hex.decode("18098fdc62cf4e1b65ec830307180bad84e10561e853183f9d48c24c088da625")
    private val alicePub = Hex.decode("d43593c715fdd31c61141abd04a99fd6822c8558854ccde39a5684e7a56da27d")

    @Test
    fun `blake2b-512 of the empty string matches the canonical vector`() {
        val expected =
            "786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419" +
                "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce"
        assertEquals(expected, Hex.encode(Blake2b.digest(ByteArray(0), 64)))
    }

    @Test
    fun `blake2b-512 of abc matches the canonical vector`() {
        val expected =
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1" +
                "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923"
        assertEquals(expected, Hex.encode(Blake2b.digest("abc".toByteArray(), 64)))
    }

    @Test
    fun `blake2b-512 of SS58PRE matches the reference digest`() {
        val expected =
            "31096211b4b51ab5a777183b0bbc689179cdd211a41b00271170bf18e752981c" +
                "8ada16d1b710cff12524203751f0306fee6659c20412faefc6c7b76e00ce3190"
        assertEquals(expected, Hex.encode(Blake2b.digest("SS58PRE".toByteArray(), 64)))
    }

    @Test
    fun `blake2_128 digests match the reference vectors`() {
        assertEquals("1c8b50ff941008b0d046b07c7ab62379", Hex.encode(Blake2b.digest(faucetPub, 16)))
        assertEquals("de1e86a9a8c739864cf3cc5ec2bea59f", Hex.encode(Blake2b.digest(alicePub, 16)))
        assertEquals("cf4ab791c62b8d2b2109c90275287816", Hex.encode(Blake2b.digest("abc".toByteArray(), 16)))
    }

    @Test
    fun `digest sizes other than 64 produce the right output length`() {
        assertEquals(32, Blake2b.digest("x".toByteArray(), 32).size)
        assertEquals(16, Blake2b.digest("x".toByteArray(), 16).size)
        assertFalse(
            Hex.encode(Blake2b.digest("a".toByteArray(), 32)) ==
                Hex.encode(Blake2b.digest("b".toByteArray(), 32)),
        )
    }

    @Test
    fun `long input spanning many blocks hashes correctly`() {
        // 1000 bytes of 0x61 — reference computed with python hashlib.blake2b.
        val input = ByteArray(1000) { 0x61 }
        val expected =
            "d6a69459fe93fc6b9537ed4336e5099e0dcca3e97290a412500ed7a0daffb03" +
                "d80cf3650a20e0591f748e10c3c534945ee83d5f2c9722f1a68d98b8c01af23fd"
        assertEquals(expected, Hex.encode(Blake2b.digest(input, 64)))
    }
}
