package com.secretarrow.flap.core.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

// ---------------------------------------------------------------------------
// Multi-wallet storage (up to 1000 wallets, each with its own seed phrase)
// ---------------------------------------------------------------------------

/**
 * One stored wallet. Balances and the cached faucet claim state live on the row
 * so per-wallet updates never rewrite the whole list. The seed phrase itself
 * is NOT here — it lives in [WalletSecretEntity], vault-encrypted.
 */
@Entity(
    tableName = "wallet_account",
    indices = [Index(value = ["address"], unique = true), Index("orderIndex")],
)
data class WalletAccountEntity(
    @PrimaryKey val id: String,
    val name: String,
    val address: String,
    val publicKeyHex: String,
    val mnemonicWordCount: Int,
    val createdAt: Long,
    val orderIndex: Int,
    val balanceFreeFlop: String? = null,
    val balanceReservedFlop: String? = null,
    val balanceNonce: Long? = null,
    val balanceUpdatedAt: Long? = null,
    val claimStateJson: String? = null,
)

/** Vault-encrypted secrets of one wallet (seed phrase blob + optional DID blob). */
@Entity(tableName = "wallet_secret")
data class WalletSecretEntity(
    @PrimaryKey val accountId: String,
    val seedBlob: ByteArray,
    val didBlob: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = other is WalletSecretEntity && other.accountId == accountId && other.seedBlob.contentEquals(seedBlob) && other.didBlob.contentEquals(didBlob)

    override fun hashCode(): Int = accountId.hashCode() * 31 + seedBlob.contentHashCode()
}

@Dao
interface WalletDao {
    @Query("SELECT * FROM wallet_account ORDER BY orderIndex ASC, createdAt ASC")
    fun observeAll(): Flow<List<WalletAccountEntity>>

    @Query("SELECT * FROM wallet_account WHERE id = :id")
    fun observe(id: String): Flow<WalletAccountEntity?>

    @Query("SELECT * FROM wallet_account WHERE id = :id")
    suspend fun get(id: String): WalletAccountEntity?

    @Query("SELECT * FROM wallet_account WHERE address = :address LIMIT 1")
    suspend fun getByAddress(address: String): WalletAccountEntity?

    @Query("SELECT * FROM wallet_account ORDER BY orderIndex ASC, createdAt ASC")
    suspend fun getAll(): List<WalletAccountEntity>

    @Query("SELECT COUNT(*) FROM wallet_account")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM wallet_account")
    fun observeCount(): Flow<Int>

    @Query("SELECT COALESCE(MAX(orderIndex), -1) + 1 FROM wallet_account")
    suspend fun nextOrderIndex(): Int

    @Upsert
    suspend fun upsert(account: WalletAccountEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAccounts(accounts: List<WalletAccountEntity>)

    @Upsert
    suspend fun upsertSecrets(secrets: List<WalletSecretEntity>)

    @Query("UPDATE wallet_account SET name = :name WHERE id = :id")
    suspend fun rename(
        id: String,
        name: String,
    )

    @Query("DELETE FROM wallet_account WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM wallet_secret WHERE accountId = :id")
    suspend fun deleteSecret(id: String)

    /**
     * Vault-encrypted secret row of one wallet (seed + optional DID blob).
     * Module C read access for revealMnemonic / did — the stored blobs are
     * opaque ciphertext, never plain text.
     */
    @Query("SELECT * FROM wallet_secret WHERE accountId = :id")
    suspend fun getSecret(id: String): WalletSecretEntity?

    /** Stores only the DID blob of one wallet; the seed blob is untouched. */
    @Query("UPDATE wallet_secret SET didBlob = :didBlob WHERE accountId = :id")
    suspend fun updateDidBlob(
        id: String,
        didBlob: ByteArray,
    )

    /** Replaces the seed blob of one wallet (legacy → v2 in-place upgrade). */
    @Query("UPDATE wallet_secret SET seedBlob = :seedBlob WHERE accountId = :id")
    suspend fun updateSeedBlob(
        id: String,
        seedBlob: ByteArray,
    )

    @Query(
        "UPDATE wallet_account SET balanceFreeFlop = :freeFlop, balanceReservedFlop = :reservedFlop, " +
            "balanceNonce = :nonce, balanceUpdatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun updateBalance(
        id: String,
        freeFlop: String,
        reservedFlop: String,
        nonce: Long,
        updatedAt: Long,
    )

    @Query("UPDATE wallet_account SET claimStateJson = :claimStateJson WHERE id = :id")
    suspend fun updateClaimState(
        id: String,
        claimStateJson: String,
    )

    /** Atomic wallet + secret insert (batch creation chunks call this). */
    @Transaction
    suspend fun insertWalletWithSecret(
        account: WalletAccountEntity,
        secret: WalletSecretEntity,
    ) {
        insertAccounts(listOf(account))
        upsertSecrets(listOf(secret))
    }
}
