package com.secretarrow.flap.core.crypto

import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

    // -------------------------------------------------------------------
    // Legacy v1 ('F') blobs — the v0.1.0 wrap-mode writer
    // -------------------------------------------------------------------

    /**
     * Builds a v1 blob exactly like v0.1.0's `encrypt`: `wrappedKey =
     * AES/GCM(master, wrapIv)` over the data key, the PAYLOAD IV stored in
     * the 12-byte slot. The real writer never stored [wrapIv] — passing it
     * here only simulates a hypothetical corrected writer.
     */
    private fun legacyBlob(
        master: SecretKey,
        dataKey: javax.crypto.spec.SecretKeySpec,
        wrapIv: ByteArray,
        storedIv: ByteArray,
        plain: ByteArray,
    ): ByteArray {
        val wrap = Cipher.getInstance("AES/GCM/NoPadding")
        wrap.init(Cipher.ENCRYPT_MODE, master, GCMParameterSpec(128, wrapIv))
        val wrapped = wrap.doFinal(dataKey.encoded)
        val payload = Cipher.getInstance("AES/GCM/NoPadding")
        payload.init(Cipher.ENCRYPT_MODE, dataKey, GCMParameterSpec(128, storedIv))
        return byteArrayOf(0x46) + storedIv + wrapped + payload.doFinal(plain)
    }

    @Test
    fun `isLegacyBlob dispatches on the v1 magic`() {
        val v2 = vault.encryptWith(master, "current format".toByteArray())
        assertTrue(vault.isLegacyBlob(v2.copyOf().also { it[0] = 0x46 }))
        assertFalse(vault.isLegacyBlob(v2))
    }

    @Test
    fun `a legacy blob whose wrap IV is the stored one still opens`() {
        val secret = "recoverable legacy seed".toByteArray()
        val dataKey = javax.crypto.spec.SecretKeySpec("0123456789abcdef0123456789abcdef".toByteArray(), "AES")
        val iv = ByteArray(12) { (it + 1).toByte() }
        val blob = legacyBlob(master, dataKey, wrapIv = iv, storedIv = iv, plain = secret)
        assertArrayEquals(secret, vault.decryptLegacyWrapped(master, blob))
    }

    @Test
    fun `a true v0_1_0 blob (wrap IV never stored) fails into the typed legacy exception`() {
        val secret = "lost legacy seed".toByteArray()
        val dataKey = javax.crypto.spec.SecretKeySpec("0123456789abcdef0123456789abcdef".toByteArray(), "AES")
        val payloadIv = ByteArray(12) { (it + 3).toByte() }
        val lostWrapIv = ByteArray(12) { (it + 99).toByte() } // never stored by v0.1.0
        val blob = legacyBlob(master, dataKey, wrapIv = lostWrapIv, storedIv = payloadIv, plain = secret)
        try {
            vault.decryptLegacyWrapped(master, blob)
            fail("a blob whose wrap IV is lost must not decrypt")
        } catch (expected: com.secretarrow.flap.core.crypto.LegacyVaultBlobException) {
            assertTrue(
                "the message must carry the actionable guidance",
                expected.message.orEmpty().contains("cannot be decrypted"),
            )
            assertNotNull(expected.cause)
        }
    }

    @Test
    fun `a legacy blob sealed by another master key also fails into the typed exception`() {
        val dataKey = javax.crypto.spec.SecretKeySpec("0123456789abcdef0123456789abcdef".toByteArray(), "AES")
        val iv = ByteArray(12) { (it + 5).toByte() }
        val otherMaster = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val blob = legacyBlob(otherMaster, dataKey, wrapIv = iv, storedIv = iv, plain = "seed".toByteArray())
        try {
            vault.decryptLegacyWrapped(master, blob)
            fail("wrong master must not open a legacy blob")
        } catch (expected: com.secretarrow.flap.core.crypto.LegacyVaultBlobException) {
            // expected: typed failure with the guidance message
        }
    }
}
