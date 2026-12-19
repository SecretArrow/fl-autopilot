package com.secretarrow.flap.core.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

// ---------------------------------------------------------------------------
// Entities
// ---------------------------------------------------------------------------

/**
 * On-chain wallet activity detected by balance polling (nonce / balance
 * deltas). Full transaction history lives on the explorer; this table gives
 * the app an offline activity log and powers the participation statistics.
 */
@Entity(
    tableName = "activity_event",
    indices = [Index("accountId"), Index("occurredAt")],
)
data class ActivityEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val address: String,
    val kind: String,
    val detail: String,
    val freeFlop: String?,
    val nonce: Long?,
    val occurredAt: Long,
)

// ---------------------------------------------------------------------------
// DAOs
// ---------------------------------------------------------------------------

@Dao
interface ActivityEventDao {
    @Query("SELECT * FROM activity_event ORDER BY occurredAt DESC LIMIT 500")
    fun observeRecent(): Flow<List<ActivityEventEntity>>

    @Query("SELECT * FROM activity_event WHERE accountId = :accountId ORDER BY occurredAt DESC LIMIT 100")
    fun observeForAccount(accountId: String): Flow<List<ActivityEventEntity>>

    @Query("SELECT * FROM activity_event WHERE accountId = :accountId ORDER BY occurredAt DESC LIMIT 1")
    suspend fun latestForAccount(accountId: String): ActivityEventEntity?

    @Insert
    suspend fun insert(event: ActivityEventEntity): Long

    @Query("DELETE FROM activity_event WHERE accountId = :accountId")
    suspend fun clearForAccount(accountId: String)

    @Query("SELECT COUNT(*) FROM activity_event WHERE accountId = :accountId AND kind = 'FAUCET_CLAIM'")
    suspend fun faucetClaimCount(accountId: String): Int
}

// ---------------------------------------------------------------------------
// Database
// ---------------------------------------------------------------------------

@Database(
    entities = [
        ActivityEventEntity::class,
        WalletAccountEntity::class,
        WalletSecretEntity::class,
        FaucetClaimEntity::class,
        AutomationStateEntity::class,
        MinerEntity::class,
        SessionEntity::class,
        TransactionEntity::class,
        VoucherEntity::class,
        NetworkHealthEntity::class,
        NotificationHistoryEntity::class,
        AutomationLogEntity::class,
        BackupRegistryEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class FlDatabase : RoomDatabase() {
    abstract fun activityEventDao(): ActivityEventDao

    abstract fun walletDao(): WalletDao

    abstract fun faucetClaimDao(): FaucetClaimDao

    abstract fun automationStateDao(): AutomationStateDao

    abstract fun minerDao(): MinerDao

    abstract fun sessionDao(): SessionDao

    abstract fun transactionDao(): TransactionDao

    abstract fun voucherDao(): VoucherDao

    abstract fun networkHealthDao(): NetworkHealthDao

    abstract fun notificationHistoryDao(): NotificationHistoryDao

    abstract fun automationLogDao(): AutomationLogDao

    abstract fun backupRegistryDao(): BackupRegistryDao

    companion object {
        const val NAME = "fl_autopilot.db"
    }
}
