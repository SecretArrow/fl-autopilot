package com.secretarrow.flap.core.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase

/**
 * PromptForge uniqueness ledger — a separate Room database (fl_prompts.db,
 * schema-isolated from [FlDatabase] and AiDb) that records the SHA-256 hash
 * of every prompt sent to miners.
 *
 * PURPOSE: the user requirement is "every prompt sent to miners must be
 * random + unique". The ledger is the durable half of that guarantee —
 * [com.secretarrow.flap.engine.prompt.PromptForge] forges, the ledger
 * remembers. Before a prompt is sent its hash is looked up here; a hit means
 * the exact text was already used and the forge regenerates.
 *
 * PRIVACY: only hashes, structural signatures and metadata are stored —
 * never the prompt text itself. Prompt content is potentially sensitive
 * work material and a SHA-256 is enough to prove uniqueness.
 */
@Entity(
    tableName = "prompt_record",
    indices = [
        Index(value = ["promptHash"], unique = true),
        Index(value = ["structuralSignature"]),
        Index(value = ["firstSentAtEpochMs"]),
    ],
)
data class PromptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** SHA-256 hex of the full prompt text (unique — the exact-match gate). */
    val promptHash: String,
    /** Compact layer tuple, e.g. "A12|B3|C7|D2|E11|F5|v3,v9" (near-match gate). */
    val structuralSignature: String,
    /** ForgePurpose name — SINGLE_SESSION or FARM_TURN. */
    val purpose: String,
    /** Chars-based token estimate at forge time (see PromptForge.estimateTokens). */
    val estimatedTokens: Int,
    /** Epoch ms when this prompt was first accepted and sent. */
    val firstSentAtEpochMs: Long,
)

@Dao
interface PromptDao {
    @Insert
    suspend fun insert(record: PromptEntity): Long

    @Query("SELECT * FROM prompt_record WHERE promptHash = :hash LIMIT 1")
    suspend fun findByHash(hash: String): PromptEntity?

    @Query("SELECT COUNT(*) FROM prompt_record WHERE structuralSignature = :signature")
    suspend fun countBySignature(signature: String): Int

    @Query("SELECT * FROM prompt_record ORDER BY firstSentAtEpochMs DESC, id DESC LIMIT :limit")
    suspend fun newest(limit: Int): List<PromptEntity>

    @Query("SELECT COUNT(*) FROM prompt_record")
    suspend fun count(): Int

    /** Retention: keeps only the newest [keep] rows (ids below the cutoff go). */
    @Query(
        "DELETE FROM prompt_record WHERE id NOT IN " +
            "(SELECT id FROM prompt_record ORDER BY firstSentAtEpochMs DESC, id DESC LIMIT :keep)",
    )
    suspend fun pruneOldest(keep: Int)

    /** Total prompts ever recorded (same as [count] — both retained for API clarity). */
    @Query("SELECT COUNT(*) FROM prompt_record")
    suspend fun totalSent(): Int
}

@Database(
    entities = [PromptEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class PromptDb : RoomDatabase() {
    abstract fun promptDao(): PromptDao

    companion object {
        const val NAME = "fl_prompts.db"
    }
}
