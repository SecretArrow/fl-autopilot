package com.secretarrow.flap.core.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

// ---------------------------------------------------------------------------
// Faucet claim audit trail (signed agent claims, reconciliation support)
// ---------------------------------------------------------------------------

/**
 * One persisted claim attempt. `outcomeKind` stores a
 * [com.secretarrow.flap.core.data.model.ClaimOutcomeKind] name. Unknown
 * outcomes keep their nonce + signature so reconciliation can repeat the SAME
 * request later (never a fresh nonce); updates go through [FaucetClaimDao.update].
 */
@Entity(
    tableName = "faucet_claim",
    indices = [Index("accountId"), Index("requestedAtEpochMs"), Index("outcomeKind")],
)
data class FaucetClaimEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val address: String,
    val nonce: String,
    val signatureHex: String,
    val requestedAtEpochMs: Long,
    val outcomeKind: String,
    val amountFlop: Long? = null,
    val txHash: String? = null,
    val transferStatus: String? = null,
    val reason: String? = null,
    val action: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Long? = null,
    val nextEligibleAtEpochMs: Long? = null,
    val nextFreeAtEpochMs: Long? = null,
    val rewardGuidance: String? = null,
    val inferenceSpendUrl: String? = null,
    val reconciled: Boolean = false,
    /** Receipt of an asynchronous (202) claim; reconciliation polls the status lane with it. */
    val receipt: String? = null,
)

@Dao
interface FaucetClaimDao {
    @Insert
    suspend fun insert(claim: FaucetClaimEntity): Long

    @Query("SELECT * FROM faucet_claim WHERE id = :id")
    suspend fun get(id: Long): FaucetClaimEntity?

    @Query("SELECT * FROM faucet_claim WHERE accountId = :accountId ORDER BY requestedAtEpochMs DESC LIMIT 100")
    fun observeForAccount(accountId: String): Flow<List<FaucetClaimEntity>>

    @Query("SELECT * FROM faucet_claim ORDER BY requestedAtEpochMs DESC LIMIT 200")
    fun observeAll(): Flow<List<FaucetClaimEntity>>

    @Query(
        "SELECT * FROM faucet_claim WHERE accountId = :accountId AND outcomeKind = 'Unknown' " +
            "AND reconciled = 0 ORDER BY requestedAtEpochMs DESC LIMIT 1",
    )
    suspend fun latestUnreconciled(accountId: String): FaucetClaimEntity?

    @Query("SELECT * FROM faucet_claim WHERE outcomeKind = 'Unknown' AND reconciled = 0 ORDER BY requestedAtEpochMs ASC")
    suspend fun allUnreconciled(): List<FaucetClaimEntity>

    @Query("UPDATE faucet_claim SET reconciled = 1 WHERE id = :id")
    suspend fun markReconciled(id: Long)

    /** Whole-row update by primary key; reconciliation writes outcomes via `copy(...)`. */
    @Update
    suspend fun update(claim: FaucetClaimEntity)

    @Query("SELECT COUNT(*) FROM faucet_claim WHERE accountId = :accountId")
    suspend fun countForAccount(accountId: String): Int

    @Query("SELECT COUNT(*) FROM faucet_claim WHERE accountId = :accountId AND outcomeKind = 'Granted'")
    suspend fun grantedCountForAccount(accountId: String): Int

    @Query("SELECT COALESCE(SUM(amountFlop), 0) FROM faucet_claim WHERE accountId = :accountId AND outcomeKind = 'Granted'")
    suspend fun grantedFlopTotal(accountId: String): Long

    @Query("SELECT * FROM faucet_claim WHERE accountId = :accountId ORDER BY requestedAtEpochMs DESC LIMIT 1")
    suspend fun latestForAccount(accountId: String): FaucetClaimEntity?

    /** Removes every claim attempt of one account (wallet delete cascade). */
    @Query("DELETE FROM faucet_claim WHERE accountId = :accountId")
    suspend fun deleteForAccount(accountId: String)
}
