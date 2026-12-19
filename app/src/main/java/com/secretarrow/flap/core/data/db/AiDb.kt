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

/*
 * Separate Room database for the OpenRouter AI integration (keys, request
 * history). Kept apart from [FlDatabase] so the AI subsystem can evolve its
 * schema without touching the wallet/automation migration path. The DI
 * binding (di/AiModule.kt) uses the same migration policy as FlDatabase:
 * destructive fallback on downgrade only.
 */

/**
 * One OpenRouter API key. [encryptedKeyBlob] is CryptoVault ciphertext
 * (byte array stored as BLOB); the plaintext key never touches this table.
 */
@Entity(tableName = "ai_keys", indices = [Index("priority")])
data class AiKeyEntity(
    @PrimaryKey val id: String,
    val label: String,
    val encryptedKeyBlob: ByteArray,
    val enabled: Boolean,
    /** Lower value = tried first. */
    val priority: Int,
    val preferred: Boolean,
    /** KeyStatus.name — UNKNOWN/VALID/INVALID/RATE_LIMITED/NO_CREDITS/ERROR. */
    val status: String,
    val lastCheckedEpochMs: Long?,
    val cooldownUntilEpochMs: Long?,
    /** KeyUsage serialized as JSON (requests/tokens/cost/lastUsed). */
    val usageJson: String,
    val createdAtEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is AiKeyEntity &&
            other.id == id &&
            other.label == label &&
            other.encryptedKeyBlob.contentEquals(encryptedKeyBlob) &&
            other.enabled == enabled &&
            other.priority == priority &&
            other.preferred == preferred &&
            other.status == status &&
            other.lastCheckedEpochMs == lastCheckedEpochMs &&
            other.cooldownUntilEpochMs == cooldownUntilEpochMs &&
            other.usageJson == usageJson &&
            other.createdAtEpochMs == createdAtEpochMs

    override fun hashCode(): Int = id.hashCode() * 31 + encryptedKeyBlob.contentHashCode()
}

/** One AI request record (success or failure), newest first in queries. */
@Entity(
    tableName = "ai_requests",
    indices = [Index("atEpochMs"), Index("keyId")],
)
data class AiRequestEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val success: Boolean,
    val model: String,
    val keyId: String?,
    val tokensIn: Long,
    val tokensOut: Long,
    val costUsd: Double,
    /** Key material redacted BEFORE storage — this column must never hold a raw key. */
    val errorRedacted: String?,
    val durationMs: Long,
    val atEpochMs: Long,
)

/** Conversation memory row: one stored chat session (last N turns kept). */
@Entity(tableName = "ai_sessions", indices = [Index("updatedAtEpochMs")])
data class AiSessionEntity(
    @PrimaryKey val sessionId: String,
    /** AiChatMessage list serialized as JSON (ordered oldest → newest). */
    val messagesJson: String,
    val updatedAtEpochMs: Long,
)

@Dao
interface AiKeyDao {
    @Query("SELECT * FROM ai_keys ORDER BY preferred DESC, priority ASC, createdAtEpochMs ASC")
    fun observeAll(): Flow<List<AiKeyEntity>>

    @Query("SELECT * FROM ai_keys ORDER BY preferred DESC, priority ASC, createdAtEpochMs ASC")
    suspend fun all(): List<AiKeyEntity>

    @Query("SELECT * FROM ai_keys WHERE id = :id")
    suspend fun get(id: String): AiKeyEntity?

    @Upsert
    suspend fun upsert(key: AiKeyEntity)

    @Query("DELETE FROM ai_keys WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM ai_keys")
    suspend fun clear()
}

@Dao
interface AiRequestDao {
    @Query("SELECT * FROM ai_requests ORDER BY atEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<AiRequestEntity>>

    @Query("SELECT * FROM ai_requests ORDER BY atEpochMs DESC")
    suspend fun all(): List<AiRequestEntity>

    @Insert
    suspend fun insert(request: AiRequestEntity): Long

    /** Keeps only the newest [keep] rows — bounded history. */
    @Query(
        "DELETE FROM ai_requests WHERE id NOT IN " +
            "(SELECT id FROM ai_requests ORDER BY atEpochMs DESC, id DESC LIMIT :keep)",
    )
    suspend fun pruneKeeping(keep: Int)

    @Query("DELETE FROM ai_requests")
    suspend fun clear()
}

@Dao
interface AiSessionDao {
    @Query("SELECT * FROM ai_sessions WHERE sessionId = :sessionId")
    suspend fun get(sessionId: String): AiSessionEntity?

    @Upsert
    suspend fun upsert(session: AiSessionEntity)

    @Query("DELETE FROM ai_sessions WHERE sessionId = :sessionId")
    suspend fun delete(sessionId: String)

    @Query("DELETE FROM ai_sessions")
    suspend fun clear()
}

@Database(
    entities = [AiKeyEntity::class, AiRequestEntity::class, AiSessionEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class AiDb : RoomDatabase() {
    abstract fun aiKeyDao(): AiKeyDao

    abstract fun aiRequestDao(): AiRequestDao

    abstract fun aiSessionDao(): AiSessionDao

    companion object {
        const val NAME = "fl_ai.db"
    }
}
