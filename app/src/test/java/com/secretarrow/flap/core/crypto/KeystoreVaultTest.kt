package com.secretarrow.flap.core.crypto

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v2 vault format tests over a SOFTWARE master key (the AndroidKeyStore itself
 * is only exercised on a device; these tests pin the on-disk format and the
 * plain ENCRYPT/DECRYPT sealing path that replaced the deprecated
 * `Cipher.WRAP_MODE` — the historical on-device wallet-creation failure).
 */
class KeystoreVaultTest {
    private val vault = KeystoreVault()
    private val master: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `v2 round trip returns the original plaintext`() {
        val secret = "abstract visa umbrella dragon moral kit taste prize ordinary hello tonight".toByteArray()
        val blob = vault.encryptWith(master, secret)
        assertEquals(0x47, blob[0].toInt() and 0xFF) // 'G' magic
        assertArrayEquals(secret, vault.decryptWith(master, blob))
    }

    @Test
    fun `every encryption uses a fresh data key and IV`() {
        val secret = "seed material".toByteArray()
        val first = vault.encryptWith(master, secret)
        val second = vault.encryptWith(master, secret)
        assertNotEquals(first.toList(), second.toList()) // whole blob differs
        assertArrayEquals(secret, vault.decryptWith(master, first))
        assertArrayEquals(secret, vault.decryptWith(master, second))
    }

    @Test
    fun `empty and large payloads round trip`() {
        val empty = ByteArray(0)
        assertArrayEquals(empty, vault.decryptWith(master, vault.encryptWith(master, empty)))
        val large = ByteArray(64 * 1024) { (it % 251).toByte() }
        assertArrayEquals(large, vault.decryptWith(master, vault.encryptWith(master, large)))
    }

    @Test
    fun `tampered ciphertext fails the GCM authentication`() {
        val blob = vault.encryptWith(master, "very secret seed".toByteArray())
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 0x01).toByte()
        try {
            vault.decryptWith(master, blob)
            fail("tampered blob must not decrypt")
        } catch (expected: Exception) {
            assertTrue(expected is javax.crypto.AEADBadTagException || expected.cause is javax.crypto.AEADBadTagException)
        }
    }

    @Test
    fun `a wrong master key cannot open the blob`() {
        val blob = vault.encryptWith(master, "secret".toByteArray())
        val otherMaster = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        try {
            vault.decryptWith(otherMaster, blob)
            fail("wrong master key must not open the blob")
        } catch (expected: Exception) {
            // AEADBadTagException or a GenericSecurityException wrapper — both fine.
        }
    }

    @Test
    fun `decrypt dispatches on the magic byte`() {
        val secret = "dispatch check".toByteArray()
        val v2 = vault.encryptWith(master, secret)
        val wrongMagic = v2.copyOf().also { it[0] = 0x00 }
        try {
            vault.decryptWith(master, wrongMagic)
            fail("unknown magic must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected: v2 decrypt requires the 'G' magic
        }
    }
}
