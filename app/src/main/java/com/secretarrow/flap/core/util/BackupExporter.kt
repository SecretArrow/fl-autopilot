package com.secretarrow.flap.core.util

import android.content.Context
import com.secretarrow.flap.core.crypto.CryptoVault
import com.secretarrow.flap.core.crypto.Pbkdf2
import com.secretarrow.flap.core.data.repo.WalletRepository
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Encrypted wallet backups.
 *
 * Two formats live here:
 *
 * - **v2 (multi-wallet, binary)** — [export] collects EVERY stored wallet
 *   (name, address, public key, word count and the decrypted recovery phrase
 *   via [WalletRepository.revealM[mnemonic]) into one JSON document and seals it
 *   with AES-256-GCM under a key derived from the user's backup passphrase
 *   with PBKDF2-HMAC-SHA512 (210 000 iterations). Import via the `importBackup`
 *   function validates the container and returns typed results — a wrong
 *   passphrase or a tampered file yields [ImportResult.error], never an
 *   exception. Export is always an explicit user action; the passphrase only
 *   ever lives in memory for the duration of the call.
 *
 *   Wire format:
 *   ```
 *   [0..4]    magic "FLBK2" (ASCII)
 *   [5..20]   salt        16 bytes, fresh per backup (SecureRandom)
 *   [21..32]  IV          12 bytes, fresh per backup (SecureRandom)
 *   [33..]    AES-256-GCM ciphertext + 128-bit tag over the UTF-8 JSON:
 *             {"version":2,"createdAt":<epochMs>,"wallets":[{name,address,
 *              publicKeyHex,mnemonicWordCount,mnemonic},...]}
 *   key = PBKDF2-HMAC-SHA512(passphrase UTF-8, salt, 210 000 iters, dkLen 32)
 *   ```
 *
 * - **v1-auto (single-wallet, line-oriented)** — [sealAutopilotBackup] seals
 *   the ONE automation wallet of FLOP AutoPilot under the
 *   `FLOP-AUTOPILOT-BACKUP-V1` header. Same AES-256-GCM + PBKDF2 (210k)
 *   sealing as v1, but the payload is a JSON document (kind, creation time,
 *   expected address, phrase) so restores can be verified end-to-end, plus an
 *   optional device-local Keystore-vault copy that lets the owning device
 *   re-verify the file without asking for the passphrase again.
 *
 * - **v1 (single-wallet, line-oriented)** — kept for the per-account share
 *   flow. The recovery phrase is sealed with AES-256-GCM under a PBKDF2
 *   (HMAC-SHA256, 210k iterations) key, so a leaked backup file alone reveals
 *   nothing. Format:
 *   ```
 *   FLOP-BACKUP-V1
 *   salt:<base64>            (16 bytes, per-backup)
 *   iv:<base64>              (12 bytes, per-backup)
 *   payload:<base64>         (AES-GCM ciphertext+tag)
 *   ```
 *
 * No secrets are ever logged — only non-sensitive metadata such as the
 * exported wallet count.
 */
object BackupExporter {
    private const val HEADER = "FLOP-BACKUP-V1"
    private const val PBKDF2_ITERATIONS = 210_000
    private const val KEY_BITS = 256

    // -------------------------------------------------------------------
    // v2 — multi-wallet encrypted backup
    // -------------------------------------------------------------------

    /** Binary magic prefix of a v2 backup file. */
    private const val V2_MAGIC = "FLBK2"
    private const val V2_MAGIC_LEN = 5

    private val V2_MAGIC_BYTES = V2_MAGIC.toByteArray(Charsets.US_ASCII)
    private val V2_JSON = Json { ignoreUnknownKeys = true }
    private val V2_RANDOM = SecureRandom()
    private val V2_WORD_COUNTS = setOf(12, 15, 18, 21, 24)
    private val WHITESPACE = Regex("\\s+")

    private const val V2_VERSION = 2
    private const val V2_ITERATIONS = 210_000
    private const val V2_KEY_BYTES = 32
    private const val V2_SALT_LEN = 16
    private const val V2_IV_LEN = 12
    private const val V2_TAG_BITS = 128
    private const val V2_HEADER_LEN = V2_MAGIC_LEN + V2_SALT_LEN + V2_IV_LEN

    /** Typed import error: the payload does not carry the v2 magic. */
    const val ERROR_NOT_A_BACKUP = "Not a FL GO encrypted backup"

    /** Typed import error: the payload is shorter than a valid v2 container. */
    const val ERROR_TRUNCATED = "Backup file is incomplete"

    /** Typed import error: the document claims an unknown format version. */
    const val ERROR_UNSUPPORTED_VERSION = "Unsupported backup version"

    /** Typed import error: wrong passphrase or a tampered/corrupted payload. */
    const val ERROR_WRONG_PASSPHRASE = "Wrong passphrase or corrupted backup"

    /** Typed import error: decrypted JSON does not match the v2 schema. */
    const val ERROR_MALFORMED = "Backup contents are invalid"

    /**
     * One wallet entry of a v2 backup document. The mnemonic is the only
     * secret; everything else is convenience metadata the caller can show
     * while the user decides which entries to import.
     */
    @Serializable
    data class BackupWallet(
        val name: String,
        val address: String,
        val publicKeyHex: String,
        val mnemonicWordCount: Int,
        val mnemonic: String,
    )

    /**
     * The v2 backup document: version, creation time and the wallet entries.
     * Only [BackupWallet.m[mnemonic] is secret; the document is always sealed
     * by [export] before it touches disk.
     */
    @Serializable
    data class BackupDocument(
        val version: Int,
        val createdAt: Long,
        val wallets: List<BackupWallet>,
    )

    /**
     * Outcome of decoding a v2 backup. On success [imported] lists the wallet
     * entries the caller may persist via `WalletRepository.importWallet`
     * (per entry, in order); [skippedDuplicates] counts entries whose address
     * was already present in the backup or in [importBackup]'s `knownAddresses`.
     * On failure [error] carries one of the `ERROR_*` strings and no
     * exception is ever thrown.
     */
    data class ImportResult(
        val imported: List<BackupWallet>,
        val skippedDuplicates: Int,
        val error: String? = null,
    )

    /** Internal carrier for typed validation failures. */
    private class BackupFormatException(
        message: String,
    ) : Exception(message)

    /** Container parts of a v2 payload (after the magic check). */
    private class V2Container(
        val salt: ByteArray,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    /**
     * Builds an encrypted v2 backup of **all** wallets in [repository].
     * Each seed phrase is decrypted just-in-time through the repository's
     * vault-backed [WalletRepository.revealM[mnemonic]; the passphrase is used
     * only to derive the AES key and never leaves memory. The resulting
     * bytes are safe to store anywhere; nothing about their contents is
     * ever logged.
     */
    suspend fun export(
        repository: WalletRepository,
        passphrase: String,
    ): ByteArray {
        val accounts = repository.accounts.first()
        val wallets =
            accounts.map { account ->
                BackupWallet(
                    name = account.name,
                    address = account.address,
                    publicKeyHex = account.publicKeyHex,
                    mnemonicWordCount = account.mnemonicWordCount,
                    mnemonic = repository.revealMnemonic(account.id),
                )
            }
        val document =
            BackupDocument(
                version = V2_VERSION,
                createdAt = System.currentTimeMillis(),
                wallets = wallets,
            )
        val json = V2_JSON.encodeToString(BackupDocument.serializer(), document)
        // Intentionally no logging here: plain unit tests run without a mocked
        // android.util.Log, and the caller (backup UI) already reports the
        // outcome inline. Only in-memory metadata would ever be logged anyway.
        return seal(json.toByteArray(Charsets.UTF_8), passphrase)
    }

    /**
     * Decodes and validates a v2 backup produced by [export]. Never throws:
     * a wrong passphrase (GCM tag failure), a tampered payload, a foreign
     * file or a malformed document all come back as [ImportResult.error].
     *
     * @param payload raw backup bytes.
     * @param passphrase the backup passphrase.
     * @param knownAddresses addresses already stored on this device; entries
     *   matching one of them (or an earlier entry of the same backup) are
     *   counted in [ImportResult.skippedDuplicates] instead of [ImportResult.imported].
     */
    fun importBackup(
        payload: ByteArray,
        passphrase: String,
        knownAddresses: Set<String> = emptySet(),
    ): ImportResult =
        runCatching { decodeDocument(decryptContainer(splitContainer(payload), passphrase)) }
            .fold(
                onSuccess = { document -> partition(document.wallets, knownAddresses) },
                onFailure = { failure -> ImportResult(emptyList(), 0, typedError(failure)) },
            )

    /** Seals [plain] into the v2 container: magic + salt + IV + GCM ciphertext. */
    private fun seal(
        plain: ByteArray,
        passphrase: String,
    ): ByteArray {
        val salt = ByteArray(V2_SALT_LEN).also(V2_RANDOM::nextBytes)
        val iv = ByteArray(V2_IV_LEN).also(V2_RANDOM::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveBackupKey(passphrase, salt), GCMParameterSpec(V2_TAG_BITS, iv))
        return V2_MAGIC_BYTES + salt + iv + cipher.doFinal(plain)
    }

    /** Splits a raw payload into its container parts after checking magic and length. */
    private fun splitContainer(payload: ByteArray): V2Container {
        if (payload.size < V2_HEADER_LEN) throw BackupFormatException(ERROR_TRUNCATED)
        if (!payload.copyOfRange(0, V2_MAGIC_LEN).contentEquals(V2_MAGIC_BYTES)) {
            throw BackupFormatException(ERROR_NOT_A_BACKUP)
        }
        var offset = V2_MAGIC_LEN
        val salt = payload.copyOfRange(offset, offset + V2_SALT_LEN).also { offset += V2_SALT_LEN }
        val iv = payload.copyOfRange(offset, offset + V2_IV_LEN).also { offset += V2_IV_LEN }
        return V2Container(salt = salt, iv = iv, ciphertext = payload.copyOfRange(offset, payload.size))
    }

    /** Decrypts the container body; the JCE GCM tag failure surfaces here. */
    private fun decryptContainer(
        container: V2Container,
        passphrase: String,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveBackupKey(passphrase, container.salt), GCMParameterSpec(V2_TAG_BITS, container.iv))
        // AEADBadTagException on wrong passphrase or tampering — mapped later.
        return cipher.doFinal(container.ciphertext)
    }

    /** Decodes the JSON document and enforces version + per-entry schema. */
    private fun decodeDocument(plain: ByteArray): BackupDocument {
        val document = V2_JSON.decodeFromString(BackupDocument.serializer(), String(plain, Charsets.UTF_8))
        if (document.version != V2_VERSION) throw BackupFormatException(ERROR_UNSUPPORTED_VERSION)
        if (document.wallets.any { !it.hasValidShape() }) throw BackupFormatException(ERROR_MALFORMED)
        return document
    }

    /** Entry-level schema check: non-blank address/mnemonic, word count sane and honest. */
    private fun BackupWallet.hasValidShape(): Boolean =
        address.isNotBlank() &&
            mnemonic.isNotBlank() &&
            mnemonicWordCount in V2_WORD_COUNTS &&
            mnemonic.trim().split(WHITESPACE).size == mnemonicWordCount

    /** Splits valid entries from duplicates (by address) and counts the latter. */
    private fun partition(
        wallets: List<BackupWallet>,
        knownAddresses: Set<String>,
    ): ImportResult {
        val seen = knownAddresses.toMutableSet()
        val imported = mutableListOf<BackupWallet>()
        var skippedDuplicates = 0
        for (wallet in wallets) {
            if (seen.add(wallet.address)) {
                imported += wallet
            } else {
                skippedDuplicates++
            }
        }
        return ImportResult(imported = imported, skippedDuplicates = skippedDuplicates)
    }

    /** Maps an unexpected decode failure to one of the stable error strings. */
    private fun typedError(failure: Throwable): String =
        when (failure) {
            is BackupFormatException -> failure.message ?: ERROR_MALFORMED
            is SerializationException -> ERROR_MALFORMED
            else -> ERROR_WRONG_PASSPHRASE
        }

    /** v2 key derivation: PBKDF2-HMAC-SHA512 over the UTF-8 passphrase. */
    private fun deriveBackupKey(
        passphrase: String,
        salt: ByteArray,
    ): SecretKeySpec =
        SecretKeySpec(
            Pbkdf2.hmacSha512(passphrase.toByteArray(Charsets.UTF_8), V2_ITERATIONS, V2_KEY_BYTES, salt),
            "AES",
        )

    // -------------------------------------------------------------------
    // v1 — single-wallet share flow (per-account export)
    // -------------------------------------------------------------------

    /** Derives the AES key from passphrase + salt using PBKDF2-HMAC-SHA256. */
    fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
    ): SecretKeySpec {
        val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec =
            javax.crypto.spec.PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        val key = factory.generateSecret(spec)
        return SecretKeySpec(key.encoded, "AES")
    }

    /** Encrypts the recovery phrase into the V1 backup file body. */
    fun encrypt(
        phrase: String,
        passphrase: CharArray,
        random: SecureRandom = SecureRandom(),
    ): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        val payload = cipher.doFinal(phrase.toByteArray(Charsets.UTF_8))
        return buildString {
            append(HEADER)
            append('\n')
            append("salt:").append(android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP))
            append('\n')
            append("iv:").append(android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP))
            append('\n')
            append("payload:").append(android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP))
            append('\n')
        }
    }

    /** Decrypts a V1 backup produced by [encrypt]; throws on wrong passphrase or corruption. */
    fun decrypt(
        body: String,
        passphrase: CharArray,
    ): String {
        val lines = body.trim().lines()
        require(lines.isNotEmpty() && lines[0] == HEADER) { "not a FLOP backup file" }
        val salt =
            android.util.Base64.decode(
                lines.firstOrNull { it.startsWith("salt:") }?.removePrefix("salt:")
                    ?: error("missing salt"),
                android.util.Base64.NO_WRAP,
            )
        val iv =
            android.util.Base64.decode(
                lines.firstOrNull { it.startsWith("iv:") }?.removePrefix("iv:")
                    ?: error("missing iv"),
                android.util.Base64.NO_WRAP,
            )
        val payload =
            android.util.Base64.decode(
                lines.firstOrNull { it.startsWith("payload:") }?.removePrefix("payload:")
                    ?: error("missing payload"),
                android.util.Base64.NO_WRAP,
            )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(payload), Charsets.UTF_8)
    }

    // -------------------------------------------------------------------
    // v1-auto — FLOP AutoPilot single-wallet backup (BackupManager)
    // -------------------------------------------------------------------

    /** Header of the v1-auto backup file written by [sealAutopilotBackup]. */
    const val AUTOPILOT_HEADER = "FLOP-AUTOPILOT-BACKUP-V1"

    /** Typed error: the payload does not carry the v1-auto header. */
    const val AUTOPILOT_ERROR_NOT_A_BACKUP = "Not a FLOP AutoPilot backup file"

    /** Typed error: wrong passphrase or a tampered/corrupted payload. */
    const val AUTOPILOT_ERROR_WRONG_PASSPHRASE = "Wrong passphrase or corrupted backup"

    /** Typed error: decrypted JSON does not match the v1-auto schema. */
    const val AUTOPILOT_ERROR_MALFORMED = "Backup contents are invalid"

    /**
     * The sealed v1-auto document. [phrase] is the only secret; [address] is
     * the SS58 address the phrase derives to (used by restores to detect
     * "this backup belongs to a different wallet than the one on this
     * device"), [kind] is the caller's registry kind (MANUAL / SCHEDULED /
     * PRE_MIGRATION) and [createdAtEpochMs] the seal time.
     */
    @Serializable
    data class AutopilotBackupDocument(
        val kind: String,
        val createdAtEpochMs: Long,
        val address: String,
        val phrase: String,
    )

    /** Container parts of a v1-auto file (header already checked). */
    private class AutopilotContainer(
        val salt: ByteArray,
        val iv: ByteArray,
        val payload: ByteArray,
        val vaultCopy: ByteArray?,
    )

    private val AUTOPILOT_JSON = Json { ignoreUnknownKeys = true }

    /** Decodes one base64 `name:` line of the envelope; null when absent. */
    private fun base64Line(
        lines: List<String>,
        name: String,
    ): ByteArray? =
        lines.firstOrNull { it.startsWith("$name:") }?.removePrefix("$name:")?.let {
            android.util.Base64.decode(it, android.util.Base64.NO_WRAP)
        }

    /**
     * Seals [document] into a v1-auto backup file body: the JSON document is
     * AES-256-GCM encrypted under a PBKDF2-HMAC-SHA256 (210k) key derived
     * from [passphrase], and — when [vault] is provided — a second copy of
     * the same plaintext sealed with the device-local Keystore vault is
     * appended so the owning device can re-verify the file without asking
     * for the passphrase again. The passphrase and the phrase only ever
     * exist in memory for the duration of the call; nothing is logged.
     */
    fun sealAutopilotBackup(
        document: AutopilotBackupDocument,
        passphrase: CharArray,
        vault: CryptoVault? = null,
    ): String {
        val plain = AUTOPILOT_JSON.encodeToString(AutopilotBackupDocument.serializer(), document).toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
        val payload = cipher.doFinal(plain)
        return buildString {
            append(AUTOPILOT_HEADER).append('\n')
            append("salt:").append(android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP)).append('\n')
            append("iv:").append(android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP)).append('\n')
            append("payload:").append(android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP)).append('\n')
            if (vault != null) {
                append("vault:").append(android.util.Base64.encodeToString(vault.encrypt(plain), android.util.Base64.NO_WRAP)).append('\n')
            }
        }
    }

    /**
     * Opens a v1-auto backup with [passphrase] and returns the decoded
     * document; throws [IllegalArgumentException] with a stable message on a
     * foreign file, wrong passphrase or tampering (GCM tag failure). Callers
     * that prefer typed results wrap this in `runCatching`.
     */
    fun openAutopilotBackup(
        body: String,
        passphrase: CharArray,
    ): AutopilotBackupDocument {
        val lines = body.trim().lines()
        require(lines.isNotEmpty() && lines[0] == AUTOPILOT_HEADER) { AUTOPILOT_ERROR_NOT_A_BACKUP }
        val salt = base64Line(lines, "salt") ?: error(AUTOPILOT_ERROR_MALFORMED)
        val iv = base64Line(lines, "iv") ?: error(AUTOPILOT_ERROR_MALFORMED)
        val payload = base64Line(lines, "payload") ?: error(AUTOPILOT_ERROR_MALFORMED)
        val plain =
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(128, iv))
                cipher.doFinal(payload)
            } catch (_: Exception) {
                throw IllegalArgumentException(AUTOPILOT_ERROR_WRONG_PASSPHRASE)
            }
        val document =
            try {
                AUTOPILOT_JSON.decodeFromString(AutopilotBackupDocument.serializer(), String(plain, Charsets.UTF_8))
            } catch (_: SerializationException) {
                throw IllegalArgumentException(AUTOPILOT_ERROR_MALFORMED)
            }
        require(document.address.isNotBlank() && document.phrase.isNotBlank()) { AUTOPILOT_ERROR_MALFORMED }
        return document
    }

    /**
     * Opens a v1-auto backup through the device-local Keystore vault copy —
     * no passphrase needed, but only on the device that created the backup
     * (the `vault:` line is absent in files shared to other devices). Returns
     * null when the file has no vault copy or the vault cannot open it.
     */
    fun openAutopilotBackupVault(
        body: String,
        vault: CryptoVault,
    ): AutopilotBackupDocument? {
        val lines = body.trim().lines()
        if (lines.isEmpty() || lines[0] != AUTOPILOT_HEADER) return null
        val blob = base64Line(lines, "vault") ?: return null
        val plain =
            try {
                vault.decrypt(blob)
            } catch (_: Exception) {
                return null
            }
        return try {
            AUTOPILOT_JSON.decodeFromString(AutopilotBackupDocument.serializer(), String(plain, Charsets.UTF_8))
        } catch (_: SerializationException) {
            null
        }
    }

    /**
     * Encrypts the recovery phrase and copies the resulting ciphertext to the
     * clipboard — no share sheet, no external app (the app policy keeps every
     * flow native and in-app). The clipboard only ever holds AES-256-GCM
     * ciphertext, so a leaked clipboard value reveals nothing without the
     * passphrase. The PBKDF2 derivation runs on [Dispatchers.IO].
     *
     * Returns true when the ciphertext was placed on the clipboard.
     */
    suspend fun copyEncryptedBackup(
        context: Context,
        phrase: String,
        passphrase: CharArray,
    ): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { copyToClipboard(context, encrypt(phrase, passphrase)) }.isSuccess
        }
}
