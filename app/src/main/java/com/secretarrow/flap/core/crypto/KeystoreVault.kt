package com.secretarrow.flap.core.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Envelope encryption for anything sensitive (seed phrases, AI API keys).
 *
 * A random AES-256-GCM data key is generated per blob and wrapped by an
 * AndroidKeyStore hardware-backed master key, so ciphertext on disk never
 * depends on the Keystore being available for bulk decryption. Output
 * format: [magic(1)][iv(12)][wrappedKey blob][ciphertext].
 */
interface CryptoVault {
    fun encrypt(plain: ByteArray): ByteArray

    fun decrypt(blob: ByteArray): ByteArray
}

@Singleton
class KeystoreVault
    @Inject
    constructor() : CryptoVault {
        override fun encrypt(plain: ByteArray): ByteArray {
            val master = masterKey()
            val dataKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val cipher =
                Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.ENCRYPT_MODE, dataKey)
                }
            val cipherText = cipher.doFinal(plain)
            val wrapped =
                Cipher
                    .getInstance(TRANSFORMATION)
                    .apply {
                        init(Cipher.WRAP_MODE, master)
                    }.wrap(dataKey)
            return byteArrayOf(MAGIC) + cipher.iv + wrapped + cipherText
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            require(blob.firstOrNull() == MAGIC) { "Unknown vault blob" }
            var offset = 1
            val iv = blob.copyOfRange(offset, offset + IV_LEN).also { offset += IV_LEN }
            // Wrapped AES-256 key under GCM is always 32 bytes + 16-byte tag.
            val wrappedKey = blob.copyOfRange(offset, offset + WRAPPED_KEY_LEN).also { offset += WRAPPED_KEY_LEN }
            val cipherText = blob.copyOfRange(offset, blob.size)
            val master = masterKey()
            val dataKey =
                Cipher
                    .getInstance(TRANSFORMATION)
                    .apply {
                        init(Cipher.UNWRAP_MODE, master)
                    }.unwrap(wrappedKey, "AES", Cipher.SECRET_KEY) as SecretKey
            return Cipher
                .getInstance(TRANSFORMATION)
                .apply {
                    init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(TAG_BITS, iv))
                }.doFinal(cipherText)
        }

        /**
         * Returns the master key, generating it on first use. The lookup +
         * generation critical section is guarded by a lock on the singleton:
         * two concurrent first-use callers would both generate a key and
         * AndroidKeyStore would silently REPLACE the alias, leaving every blob
         * wrapped under the losing key permanently undecryptable (seed loss).
         * The section is a single Keystore lookup/generation, so a plain
         * `synchronized` block is fast enough and keeps the function
         * non-suspend (all callers are non-suspending).
         */
        private fun masterKey(): SecretKey =
            synchronized(this) {
                val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
                (ks.getKey(MASTER_ALIAS, null) as? SecretKey)?.let { return it }
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
                generator.init(
                    KeyGenParameterSpec
                        .Builder(
                            MASTER_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT or
                                KeyProperties.PURPOSE_WRAP_KEY,
                        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                generator.generateKey()
            }

        companion object {
            private const val PROVIDER = "AndroidKeyStore"
            private const val MASTER_ALIAS = "flap_master_key"
            private const val TRANSFORMATION = "AES/GCM/NoPadding"
            private const val MAGIC: Byte = 0x46 // 'F'
            private const val IV_LEN = 12
            private const val WRAPPED_KEY_LEN = 48 // 32-byte AES-256 key + 16-byte GCM tag
            private const val TAG_BITS = 128
        }
    }
