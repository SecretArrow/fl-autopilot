package com.secretarrow.flap.core.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.secretarrow.flap.automation.model.Direction
import com.secretarrow.flap.automation.model.InferenceSession
import com.secretarrow.flap.automation.model.MinerEntry
import com.secretarrow.flap.automation.model.SessionStatus
import com.secretarrow.flap.automation.model.TransactionRecord
import com.secretarrow.flap.automation.model.TxKind
import com.secretarrow.flap.automation.model.VoucherRecord
import com.secretarrow.flap.automation.model.VoucherStatus
import kotlinx.coroutines.flow.Flow

// ---------------------------------------------------------------------------
// Task runtime state (scheduler persistence)
// ---------------------------------------------------------------------------

@Entity(tableName = "automation_state")
data class AutomationStateEntity(
    @PrimaryKey val taskId: String,
    val json: String,
)

@Dao
interface AutomationStateDao {
    @Query("SELECT * FROM automation_state")
    fun observeAll(): Flow<List<AutomationStateEntity>>

    @Query("SELECT * FROM automation_state WHERE taskId = :taskId")
    suspend fun get(taskId: String): AutomationStateEntity?

    @Upsert
    suspend fun upsert(entity: AutomationStateEntity)

    @Query("DELETE FROM automation_state")
    suspend fun clear()
}

// ---------------------------------------------------------------------------
// Miners
// ---------------------------------------------------------------------------

@Entity(tableName = "miners")
data class MinerEntity(
    @PrimaryKey val address: String,
    val name: String,
    val operator: String?,
    val endpoint: String?,
    val model: String?,
    val modelHash: String?,
    val ready: Boolean,
    val gasPaused: Boolean,
    val waiting: Int,
    val inProgress: Int,
    val capacityFreeSlots: Int?,
    val latencyMs: Long?,
    val minEscrowFlop: Double?,
    val recommendedEscrowFlop: Double?,
    val maxTurns: Int?,
    val maxDurationSeconds: Int?,
    val firstSeenEpochMs: Long,
    val lastSeenEpochMs: Long,
    /** Reliability history: sessions settled / sessions attempted (live-computed). */
    val settledSessions: Int = 0,
    val failedSessions: Int = 0,
)

fun MinerEntity.toModel() =
    MinerEntry(
        name,
        operator,
        address,
        endpoint,
        model,
        modelHash,
        ready,
        gasPaused,
        waiting,
        inProgress,
        capacityFreeSlots,
        latencyMs,
        minEscrowFlop,
        recommendedEscrowFlop,
        maxTurns,
        maxDurationSeconds,
        firstSeenEpochMs,
        lastSeenEpochMs,
    )

fun MinerEntry.toEntity(
    firstSeen: Long,
    lastSeen: Long,
    settled: Int,
    failed: Int,
) = MinerEntity(
    address,
    name,
    operator,
    endpoint,
    model,
    modelHash,
    ready,
    gasPaused,
    waiting,
    inProgress,
    capacityFreeSlots,
    latencyMs,
    minEscrowFlop,
    recommendedEscrowFlop,
    maxTurns,
    maxDurationSeconds,
    firstSeen,
    lastSeen,
    settled,
    failed,
)

@Dao
interface MinerDao {
    @Query("SELECT * FROM miners ORDER BY ready DESC, name")
    fun observeAll(): Flow<List<MinerEntity>>

    @Query("SELECT * FROM miners WHERE address = :address")
    suspend fun get(address: String): MinerEntity?

    @Upsert
    suspend fun upsertAll(miners: List<MinerEntity>)

    @Query("DELETE FROM miners WHERE lastSeenEpochMs < :cutoff")
    suspend fun prune(cutoff: Long)

    @Query("DELETE FROM miners")
    suspend fun clear()
}

// ---------------------------------------------------------------------------
// Sessions
// ---------------------------------------------------------------------------

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val offerId: String,
    val minerAddress: String,
    val model: String,
    val promptChars: Int,
    val maxTokens: Int,
    val escrowFlop: Double,
    val status: String,
    val boughtAtEpochMs: Long,
    val settledAtEpochMs: Long?,
    val voucherDeltaFlop: Double?,
    val verified: Boolean,
    val responsePreview: String?,
)

fun SessionEntity.toModel() =
    InferenceSession(
        id,
        offerId,
        minerAddress,
        model,
        promptChars,
        maxTokens,
        escrowFlop,
        SessionStatus.valueOf(status),
        boughtAtEpochMs,
        settledAtEpochMs,
        voucherDeltaFlop,
        verified,
        responsePreview,
    )

fun InferenceSession.toEntity() =
    SessionEntity(
        id,
        offerId,
        minerAddress,
        model,
        promptChars,
        maxTokens,
        escrowFlop,
        status.name,
        boughtAtEpochMs,
        settledAtEpochMs,
        voucherDeltaFlop,
        verified,
        responsePreview,
    )

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY boughtAtEpochMs DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE status IN ('PENDING','RUNNING')")
    suspend fun active(): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun get(id: Long): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: SessionEntity): Long

    @Upsert
    suspend fun upsert(session: SessionEntity)

    @Query("SELECT COUNT(*) FROM sessions WHERE boughtAtEpochMs >= :since")
    suspend fun countSince(since: Long): Int

    @Query("SELECT COALESCE(SUM(escrowFlop), 0) FROM sessions WHERE boughtAtEpochMs >= :since")
    suspend fun spendSince(since: Long): Double

    /** Settled compute spend since [since] — the faucet refill requirement. */
    @Query("SELECT COALESCE(SUM(escrowFlop), 0) FROM sessions WHERE status = 'SETTLED' AND boughtAtEpochMs >= :since")
    suspend fun settledSpendSince(since: Long): Double

    @Query("SELECT COUNT(*) FROM sessions WHERE minerAddress = :miner AND status = 'SETTLED'")
    suspend fun settledFor(miner: String): Int

    @Query("SELECT COUNT(*) FROM sessions WHERE minerAddress = :miner AND status IN ('FAILED','EXPIRED')")
    suspend fun failedFor(miner: String): Int
}

// ---------------------------------------------------------------------------
// Transactions
// ---------------------------------------------------------------------------

@Entity(tableName = "transactions")
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val direction: String,
    val address: String,
    val counterparty: String?,
    val amountFlop: Double,
    val feeFlop: Double?,
    val txHash: String?,
    val chainStatus: String?,
    val submittedAtEpochMs: Long,
    val finalizedAtEpochMs: Long?,
    val note: String?,
)

fun TransactionEntity.toModel() =
    TransactionRecord(
        id,
        TxKind.valueOf(kind),
        Direction.valueOf(direction),
        address,
        counterparty,
        amountFlop,
        feeFlop,
        txHash,
        chainStatus,
        submittedAtEpochMs,
        finalizedAtEpochMs,
        note,
    )

fun TransactionRecord.toEntity() =
    TransactionEntity(
        id,
        kind.name,
        direction.name,
        address,
        counterparty,
        amountFlop,
        feeFlop,
        txHash,
        chainStatus,
        submittedAtEpochMs,
        finalizedAtEpochMs,
        note,
    )

@Dao
interface TransactionDao {
    @Query("SELECT * FROM transactions ORDER BY submittedAtEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE id = :id")
    suspend fun get(id: Long): TransactionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(tx: TransactionEntity): Long

    @Upsert
    suspend fun upsert(tx: TransactionEntity)

    @Query("SELECT COALESCE(SUM(amountFlop), 0) FROM transactions WHERE direction = 'OUTBOUND' AND submittedAtEpochMs >= :since")
    suspend fun spentSince(since: Long): Double

    @Query("SELECT COALESCE(SUM(amountFlop), 0) FROM transactions WHERE direction = 'INBOUND' AND submittedAtEpochMs >= :since")
    suspend fun receivedSince(since: Long): Double

    @Query("SELECT * FROM transactions WHERE kind = 'FAUCET_GRANT' AND chainStatus IS NOT 'Finalized' AND finalizedAtEpochMs IS NULL ORDER BY submittedAtEpochMs DESC")
    suspend fun unfinalizedGrants(): List<TransactionEntity>
}

// ---------------------------------------------------------------------------
// Vouchers
// ---------------------------------------------------------------------------

@Entity(tableName = "vouchers")
data class VoucherEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val address: String,
    val status: String,
    val amountFlop: Double,
    val sessionId: Long?,
    val seenAtEpochMs: Long,
    val confirmedAtEpochMs: Long?,
    val note: String?,
)

fun VoucherEntity.toModel() =
    VoucherRecord(
        id,
        address,
        VoucherStatus.valueOf(status),
        amountFlop,
        sessionId,
        seenAtEpochMs,
        confirmedAtEpochMs,
        note,
    )

fun VoucherRecord.toEntity() =
    VoucherEntity(
        id,
        address,
        status.name,
        amountFlop,
        sessionId,
        seenAtEpochMs,
        confirmedAtEpochMs,
        note,
    )

@Dao
interface VoucherDao {
    @Query("SELECT * FROM vouchers ORDER BY seenAtEpochMs DESC")
    fun observeAll(): Flow<List<VoucherEntity>>

    @Query("SELECT * FROM vouchers WHERE address = :address ORDER BY seenAtEpochMs DESC")
    fun observeFor(address: String): Flow<List<VoucherEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(voucher: VoucherEntity): Long

    @Upsert
    suspend fun upsert(voucher: VoucherEntity)

    @Query("SELECT COALESCE(SUM(amountFlop), 0) FROM vouchers WHERE status = 'CONFIRMED'")
    suspend fun confirmedTotal(): Double

    @Query("SELECT COALESCE(SUM(amountFlop), 0) FROM vouchers WHERE status IN ('PENDING','ESTIMATED','ELIGIBLE')")
    suspend fun unconfirmedTotal(): Double

    /** Last synced on-chain voucher total for one address (null = never synced). */
    @Query("SELECT amountFlop FROM vouchers WHERE address = :address AND status = 'CONFIRMED' ORDER BY seenAtEpochMs DESC LIMIT 1")
    suspend fun lastConfirmedTotal(address: String): Double?
}

// ---------------------------------------------------------------------------
// Network health history
// ---------------------------------------------------------------------------

@Entity(tableName = "network_health")
data class NetworkHealthEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val json: String,
    val checkedAtEpochMs: Long,
)

@Dao
interface NetworkHealthDao {
    @Query("SELECT * FROM network_health ORDER BY checkedAtEpochMs DESC LIMIT 1")
    fun observeLatest(): Flow<NetworkHealthEntity?>

    @Query("SELECT * FROM network_health ORDER BY checkedAtEpochMs DESC LIMIT 1")
    suspend fun latest(): NetworkHealthEntity?

    @Insert
    suspend fun insert(entry: NetworkHealthEntity)

    @Query("DELETE FROM network_health WHERE checkedAtEpochMs < :cutoff")
    suspend fun prune(cutoff: Long)
}

// ---------------------------------------------------------------------------
// Notification history (Notification Center)
// ---------------------------------------------------------------------------

@Entity(tableName = "notification_history")
data class NotificationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val category: String,
    val title: String,
    val body: String,
    val postedAtEpochMs: Long,
    val read: Boolean = false,
    /** Deep link (flap://…) opened when the entry is tapped. */
    val deeplink: String? = null,
)

@Dao
interface NotificationHistoryDao {
    @Query("SELECT * FROM notification_history ORDER BY postedAtEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<NotificationHistoryEntity>>

    @Query("SELECT * FROM notification_history ORDER BY postedAtEpochMs DESC LIMIT :limit")
    suspend fun recent(limit: Int = 200): List<NotificationHistoryEntity>

    @Insert
    suspend fun insert(entry: NotificationHistoryEntity): Long

    @Query("UPDATE notification_history SET read = 1 WHERE id = :id")
    suspend fun markRead(id: Long)

    @Query("UPDATE notification_history SET read = 1")
    suspend fun markAllRead()

    @Query("SELECT COUNT(*) FROM notification_history WHERE read = 0")
    fun unreadCount(): Flow<Int>

    @Query("DELETE FROM notification_history WHERE postedAtEpochMs < :cutoff")
    suspend fun prune(cutoff: Long)

    /** Deletes the whole history ("Clear all" in the Notification Center). */
    @Query("DELETE FROM notification_history")
    suspend fun clear()

    /** Keeps only the newest [keep] rows (bounded history; called occasionally by the notifier). */
    @Query(
        "DELETE FROM notification_history WHERE id NOT IN " +
            "(SELECT id FROM notification_history ORDER BY postedAtEpochMs DESC, id DESC LIMIT :keep)",
    )
    suspend fun pruneKeeping(keep: Int)
}

// ---------------------------------------------------------------------------
// Automation log (Scheduler Monitor / Activity Analytics)
// ---------------------------------------------------------------------------

@Entity(tableName = "automation_log")
data class AutomationLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: String?,
    val level: String, // INFO | WARN | ERROR | OK
    val message: String,
    val atEpochMs: Long,
)

@Dao
interface AutomationLogDao {
    @Query("SELECT * FROM automation_log ORDER BY atEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 300): Flow<List<AutomationLogEntity>>

    @Insert
    suspend fun insert(entry: AutomationLogEntity): Long

    @Query("DELETE FROM automation_log WHERE atEpochMs < :cutoff")
    suspend fun prune(cutoff: Long)

    @Query("SELECT COUNT(*) FROM automation_log WHERE level = 'ERROR' AND atEpochMs >= :since")
    suspend fun errorsSince(since: Long): Int

    @Query("SELECT COUNT(*) FROM automation_log WHERE level = 'OK' AND atEpochMs >= :since")
    suspend fun oksSince(since: Long): Int

    /** Per-task history (newest first) — feeds RecoveryCenter's history view. */
    @Query("SELECT * FROM automation_log WHERE taskId = :taskId ORDER BY atEpochMs DESC LIMIT :limit")
    fun observeForTask(
        taskId: String,
        limit: Int = 50,
    ): Flow<List<AutomationLogEntity>>
}

// ---------------------------------------------------------------------------
// Backup registry (versioned, integrity-checked)
// ---------------------------------------------------------------------------

@Entity(tableName = "backup_registry")
data class BackupRegistryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val createdAtEpochMs: Long,
    val kind: String, // MANUAL | SCHEDULED | PRE_MIGRATION
    val fileName: String,
    val sha256: String,
    val verified: Boolean,
)

@Dao
interface BackupRegistryDao {
    @Query("SELECT * FROM backup_registry ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<BackupRegistryEntity>>

    @Insert
    suspend fun insert(entry: BackupRegistryEntity): Long

    @Query("SELECT * FROM backup_registry ORDER BY createdAtEpochMs DESC LIMIT 1")
    suspend fun latest(): BackupRegistryEntity?
}
