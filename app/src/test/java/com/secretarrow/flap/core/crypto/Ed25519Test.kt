package com.secretarrow.flap.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ed25519 (RFC 8032 §7.1) byte-exact test vectors + did:key behavior. */
class Ed25519Test {
    // RFC 8032 TEST 1 (empty message)
    private val t1Secret = Hex.decode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    private val t1Public = Hex.decode("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
    private val t1Signature =
        Hex.decode(
            "e5564300c360ac729086e2cc806e828a" +
                "84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46b" +
                "d25bf5f0595bbe24655141438e7a100b",
        )

    // RFC 8032 TEST 2 (single byte 0x72)
    private val t2Secret = Hex.decode("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
    private val t2Public = Hex.decode("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
    private val t2Message = byteArrayOf(0x72)
    private val t2Signature =
        Hex.decode(
            "92a009a9f0d4cab8720e820b5f642540" +
                "a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c" +
                "387b2eaeb4302aeeb00d291612bb0c00",
        )

    @Test
    fun `RFC 8032 TEST 1 public key and signature are reproduced byte-exactly`() {
        assertArrayEquals(t1Public, Ed25519.publicKey(t1Secret))
        assertArrayEquals(t1Signature, Ed25519.sign(t1Secret, ByteArray(0)))
        assertTrue(Ed25519.verify(t1Public, ByteArray(0), t1Signature))
    }

    @Test
    fun `RFC 8032 TEST 2 public key and signature are reproduced byte-exactly`() {
        assertArrayEquals(t2Public, Ed25519.publicKey(t2Secret))
        assertArrayEquals(t2Signature, Ed25519.sign(t2Secret, t2Message))
        assertTrue(Ed25519.verify(t2Public, t2Message, t2Signature))
    }

    @Test
    fun `verification rejects tampered messages and signatures`() {
        assertFalse(Ed25519.verify(t2Public, "other".toByteArray(), t2Signature))
        val tampered = t2Signature.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(Ed25519.verify(t2Public, t2Message, tampered))
        assertFalse(Ed25519.verify(t1Public, ByteArray(0), t2Signature))
    }

    @Test
    fun `verification rejects malformed inputs`() {
        assertFalse(Ed25519.verify(ByteArray(31), ByteArray(0), t1Signature))
        assertFalse(Ed25519.verify(t1Public, ByteArray(0), ByteArray(63)))
    }

    @Test
    fun `signing is deterministic`() {
        assertArrayEquals(Ed25519.sign(t1Secret, ByteArray(0)), Ed25519.sign(t1Secret, ByteArray(0)))
    }
}

/** did:key (ed25519-pub multicodec, base58btc) vectors and behaviors. */
class DidKeyTest {
    @Test
    fun `did key strings match the reference vectors`() {
        // Reference values computed with the validated pure-python pipeline
        // (scripts/gen_vectors.py) from the RFC 8032 public keys.
        assertEquals(
            "did:key:z6MktwupdmLXVVqTzCw4i46r4uGyosGXRnR3XjN4Zq7oMMsw",
            DidKey.didFromPublic(Hex.decode("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")),
        )
        assertEquals(
            "did:key:z6MkiaMbhXHNA4eJVCCj8dbzKzTgYDKf6crKgHVHid1F1WCT",
            DidKey.didFromPublic(Hex.decode("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")),
        )
    }

    @Test
    fun `created identities start with z6Mk and round-trip`() {
        val identity = DidKey.create()
        assertTrue(identity.did.startsWith("did:key:z6Mk"))
        assertEquals(64, identity.secretHex.length)
        val public = DidKey.publicFromDid(identity.did)
        assertArrayEquals(Ed25519.publicKey(Hex.decode(identity.secretHex)), public)
    }

    @Test
    fun `sign and verify round-trip and reject tampering`() {
        val identity = DidKey.create()
        val signature = DidKey.sign(identity.secretHex, "gm FLOP holders")
        assertTrue(DidKey.verify(identity.did, "gm FLOP holders", signature))
        assertFalse(DidKey.verify(identity.did, "gm FLOP holders!", signature))
        assertFalse(DidKey.verify("did:key:z6MktwupdmLXVVqTzCw4i46r4uGyosGXRnR3XjN4Zq7oMMsw", "gm FLOP holders", signature))
    }

    @Test
    fun `verify accepts hex public keys and rejects garbage`() {
        val identity = DidKey.create()
        val message = "hello"
        val signature = DidKey.sign(identity.secretHex, message)
        val publicHex = Hex.encode(DidKey.publicFromDid(identity.did))
        assertTrue(DidKey.verify(publicHex, message, signature))
        assertFalse(DidKey.verify("zzzz", message, signature))
        assertFalse(DidKey.verify(publicHex, message, "not-base64!!"))
    }

    @Test
    fun `technocore signed URL follows the documented shape`() {
        val identity = DidKey.create()
        val url = DidKey.technocoreSignedUrl(identity.secretHex, "flop", "anon", "gm FLOP holders")
        assertTrue(url.startsWith("https://technocore.chat/r/flop/say-signed/"))
        // <did>/<sig base64>/<nonce>/<text percent-encoded>
        val parts = url.removePrefix("https://technocore.chat/r/flop/say-signed/").split("/")
        assertEquals(4, parts.size)
        assertEquals(identity.did, parts[0])
        val nonce = parts[2].toLong()
        assertTrue(nonce > 1_700_000_000L)
        assertEquals("gm%20FLOP%20holders", parts[3])
        // The embedded signature verifies over "<nonce>:<nick>:<text>".
        val payload = "$nonce:anon:gm FLOP holders"
        val signatureB64 = java.net.URLDecoder.decode(parts[1], "UTF-8")
        assertTrue(DidKey.verify(identity.did, payload, signatureB64))
    }

    @Test
    fun `urlEncode keeps unreserved characters and percent-encodes the rest`() {
        assertEquals("aA1-_.~:%20", DidKey.urlEncode("aA1-_.~: "))
        assertEquals("%C3%A9", DidKey.urlEncode("é"))
    }
}
