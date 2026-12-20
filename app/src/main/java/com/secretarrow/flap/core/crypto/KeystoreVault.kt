package com.secretarrow.flap.core.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Envelope encryption for anything sensitive (seed phrases, AI API keys).
 *
 * A random AES-256-GCM data key is generated per blob and sealed by an
 * AndroidKeyStore hardware-backed master key, so ciphertext on disk never
 * depends on the Keystore being available for bulk decryption.
 *
 * The data key is sealed with the master key in plain ENCRYPT/DECRYPT mode —
 * deliberately NOT `Cipher.WRAP_MODE`/`UNWRAP_MODE`: key wrapping requires
 * `PURPOSE_WRAP_KEY`, which has been deprecated since API 31 and is
 * unreliable across OEM keystore implementations (some throw
 * `InvalidKeyException`/`KeyStoreException` on `wrap()` of a locally
 * generated key — the historical cause of "wallet creation failed" on real
 * devices while unit tests stayed green).
 *
 * Output formats:
 *  - v2 (current), magic `0x47` `'G'`:
 *    `[magic(1)][keyIv(12)][sealedDataKey(48)][iv(12)][ciphertext]`
 *    where the 48-byte sealed key is `AES/GCM(master, keyIv)` over the raw
 *    32-byte data key (32 bytes key + 16-byte tag).
 *  - v1 (legacy, magic `0x46` `'F'`): key wrapped via the (deprecated) wrap
 *    path by v0.1.0 — which never stored the wrap cipher's IV, so those
 *    blobs are irrecoverable; [decrypt] surfaces them as
 *    [LegacyVaultBlobException] with actionable guidance instead of a raw
 *    crypto error.
 */
interface CryptoVault {
    fun encrypt(plain: ByteArray): ByteArray

    fun decrypt(blob: ByteArray): ByteArray

    /**
     * True when [blob] was written by the legacy v0.1.0 wrap-mode writer
     * (magic `'F'`). Those blobs may be unreadable — see
     * [LegacyVaultBlobException] — so callers use this to warn the user
     * without attempting a decrypt first.
     */
    fun isLegacyBlob(blob: ByteArray): Boolean = false
}

/**
 * A legacy (`'F'`-magic) vault blob could not be opened.
 *
 * Historical context: v0.1.0 sealed the per-blob data key with
 * `Cipher.WRAP_MODE` but stored the PAYLOAD cipher's IV, never the wrap
 * cipher's IV, and AndroidKeyStore cannot unwrap without an explicit IV
 * ("IV required when decrypting"). The wrap IV is therefore lost — blobs
 * written by v0.1.0 are irrecoverable by any app version. The exception
 * carries the actionable guidance so UI and engines surface it verbatim
 * instead of a raw `AEADBadTagException`.
 */
class LegacyVaultBlobException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

@Singleton
class KeystoreVault
    @Inject
    constructor() : CryptoVault {
        override fun encrypt(plain: ByteArray): ByteArray = encryptWith(masterKey(), plain)

        override fun decrypt(blob: ByteArray): ByteArray =
            when (blob.firstOrNull()) {
                MAGIC_V2 -> decryptWith(masterKey(), blob)
                MAGIC_V1 -> decryptLegacyWrapped(masterKey(), blob)
                else -> throw IllegalArgumentException("Unknown vault blob")
            }

        override fun isLegacyBlob(blob: ByteArray): Boolean = blob.firstOrNull() == MAGIC_V1

        // ------------------------------------------------------------------
        // v2 format — plain GCM sealing (works on every Keystore)
        // ------------------------------------------------------------------

        /** Seals [plain] under [master]; deterministic-free, random per call. */
        internal fun encryptWith(
            master: SecretKey,
            plain: ByteArray,
        ): ByteArray {
            val dataKey = randomAesKey()
            // Seal the data key with the master key (ENCRYPT mode, no wrap).
            val keySeal = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, master) }
            val sealedKey = keySeal.doFinal(dataKey.encoded)
            // Encrypt the payload with the fresh data key.
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, dataKey) }
            val cipherText = cipher.doFinal(plain)
            return byteArrayOf(MAGIC_V2) + keySeal.iv + sealedKey + cipher.iv + cipherText
        }

        /** Opens a v2 blob sealed by [encryptWith]. */
        internal fun decryptWith(
            master: SecretKey,
            blob: ByteArray,
        ): ByteArray {
            require(blob.firstOrNull() == MAGIC_V2) { "Not a v2 vault blob" }
            var offset = 1
            val keyIv = blob.copyOfRange(offset, offset + IV_LEN).also { offset += IV_LEN }
            val sealedKey = blob.copyOfRange(offset, offset + SEALED_KEY_LEN).also { offset += SEALED_KEY_LEN }
            val iv = blob.copyOfRange(offset, offset + IV_LEN).also { offset += IV_LEN }
            val cipherText = blob.copyOfRange(offset, blob.size)
            val keyOpen = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(TAG_BITS, keyIv)) }
            val dataKeyBytes = keyOpen.doFinal(sealedKey)
            val dataKey =
                javax.crypto.spec.SecretKeySpec(dataKeyBytes, "AES")
            return Cipher
                .getInstance(TRANSFORMATION)
                .apply { init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(TAG_BITS, iv)) }
                .doFinal(cipherText)
        }

        // ------------------------------------------------------------------
        // v1 legacy format — wrapped key (kept only for reading old blobs)
        // ------------------------------------------------------------------

        /**
         * Opens a legacy wrapped blob.
         *
         * The unwrap used to be `init(Cipher.UNWRAP_MODE, master)` WITHOUT an
         * IV spec — which AndroidKeyStore always rejects for non-encrypting
         * inits ("IV required when decrypting. Use IvParameterSpec or
         * AlgorithmParameters to provide it."). It now decrypts the wrapped
         * key bytes with `DECRYPT_MODE` + the stored IV (the identical GCM
         * operation, supported by every Keystore): blobs whose wrap IV is the
         * stored one still open, and everything else fails into
         * [LegacyVaultBlobException] with actionable guidance instead of a
         * raw crypto error.
         */
        internal fun decryptLegacyWrapped(
            master: SecretKey,
            blob: ByteArray,
        ): ByteArray {
            require(blob.firstOrNull() == MAGIC_V1) { "Not a v1 vault blob" }
            var offset = 1
            val iv = blob.copyOfRange(offset, offset + IV_LEN).also { offset += IV_LEN }
            val wrappedKey = blob.copyOfRange(offset, offset + WRAPPED_KEY_LEN).also { offset += WRAPPED_KEY_LEN }
            val cipherText = blob.copyOfRange(offset, blob.size)
            val dataKeyBytes =
                try {
                    Cipher
                        .getInstance(TRANSFORMATION)
                        .apply { init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(TAG_BITS, iv)) }
                        .doFinal(wrappedKey)
                } catch (e: Exception) {
                    throw LegacyVaultBlobException(LEGACY_UNREADABLE_MESSAGE, e)
                }
            val dataKey = javax.crypto.spec.SecretKeySpec(dataKeyBytes, "AES")
            return try {
                Cipher
                    .getInstance(TRANSFORMATION)
                    .apply { init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(TAG_BITS, iv)) }
                    .doFinal(cipherText)
            } catch (e: Exception) {
                throw LegacyVaultBlobException(LEGACY_UNREADABLE_MESSAGE, e)
            }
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
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                generator.generateKey()
            }

        private fun randomAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

        companion object {
            private const val PROVIDER = "AndroidKeyStore"
            private const val MASTER_ALIAS = "flap_master_key"
            private const val TRANSFORMATION = "AES/GCM/NoPadding"
            private const val MAGIC_V1: Byte = 0x46 // 'F' — wrapped-key legacy blobs
            private const val MAGIC_V2: Byte = 0x47 // 'G' — sealed-key (no wrap) blobs
            private const val IV_LEN = 12
            private const val SEALED_KEY_LEN = 48 // 32-byte AES-256 key + 16-byte GCM tag
            private const val WRAPPED_KEY_LEN = 48
            private const val TAG_BITS = 128

            /** Shared, actionable failure text for every dead legacy blob. */
            internal const val LEGACY_UNREADABLE_MESSAGE =
                "This wallet's recovery phrase cannot be decrypted: it was stored by an obsolete app " +
                    "build (v0.1.0) whose encryption format is irrecoverably incomplete, so no app version " +
                    "can read it again. Your on-chain funds are NOT affected — the address and balances " +
                    "still work — but signing (faucet claim, miner purchase) and backups are impossible " +
                    "with this wallet. To keep automating: delete this wallet (Danger zone on the Wallet " +
                    "page or Security Center) and create or import a new one."
        }
    }
