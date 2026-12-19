package com.secretarrow.flap.engine.prompt

import com.secretarrow.flap.core.data.db.PromptDao
import com.secretarrow.flap.core.data.db.PromptEntity
import com.secretarrow.flap.di.IoDispatcher
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** What the ledger decided about one forged prompt. */
sealed interface UniquenessResult {
    /** Never seen before — recorded, safe to send. */
    data object FirstSeen : UniquenessResult

    /** Exact same text was already sent (SHA-256 hit) — regenerate. */
    data class Duplicate(
        val firstSeenAtEpochMs: Long,
    ) : UniquenessResult

    /**
     * Different text but the same structural signature was already used
     * [occurrences] times — accepted (the nonce makes the text unique), the
     * caller may regenerate to diversify structure.
     */
    data class StructuralNearMatch(
        val signature: String,
        val occurrences: Int,
    ) : UniquenessResult
}

/** Ledger statistics snapshot. */
data class PromptLedgerStats(
    /** Prompts currently retained in the ledger (post-prune). */
    val totalSent: Int,
    /** Same as [totalSent] — every retained row has a unique hash by construction. */
    val uniqueHashes: Int,
    /** The corpus structural combination space (≈ 1.9 × 10^9). */
    val structuralSpaceEstimate: Long,
)

/**
 * The durable half of the "every prompt unique" guarantee: every accepted
 * prompt's SHA-256 is recorded in the `fl_prompts.db` Room database; a hash
 * lookup that HITS means the exact text was already sent and the caller must
 * regenerate.
 *
 * Layering (honest):
 *  - SHA-256 hash = the deterministic exact-text guarantee (persisted);
 *  - structural signature counting = a cheap near-match signal (persisted);
 *  - the last [RECENT_TEXT_RING] full texts are kept IN MEMORY ONLY for the
 *    optional AI semantic verifier — never persisted (privacy: prompt text is
 *    work material, hashes are enough for uniqueness).
 *
 * Retention: the table is pruned to [PRUNE_KEEP_NEWEST] newest rows every
 * [PRUNE_INTERVAL] inserts (the hash space makes collisions across a pruned
 * history statistically impossible to hit by accident: 10,000 recorded
 * 256-bit hashes vs 1.9 × 10^9 structural combinations).
 */
@Singleton
class PromptUniquenessLedger
    @Inject
    constructor(
        private val dao: PromptDao,
        @IoDispatcher private val io: CoroutineDispatcher,
    ) {
        /** In-memory ring of recent full texts for the AI verifier (never persisted). */
        private val recentTexts = ArrayDeque<String>()

        private var insertCount = 0L

        /**
         * Verifies one forged prompt and, when it is a [UniquenessResult.FirstSeen],
         * records it.
         */
        suspend fun verifyAndRecord(forged: ForgedPrompt): UniquenessResult =
            withContext(io) {
                val hash = sha256Hex(forged.text)
                dao.findByHash(hash)?.let {
                    return@withContext UniquenessResult.Duplicate(it.firstSentAtEpochMs)
                }

                val occurrences = dao.countBySignature(forged.structuralSignature)
                // FirstSeen when the signature is new; StructuralNearMatch when the
                // same structure was already used (accepted — text differs by nonce).
                val result =
                    if (occurrences == 0) {
                        UniquenessResult.FirstSeen
                    } else {
                        UniquenessResult.StructuralNearMatch(forged.structuralSignature, occurrences)
                    }

                dao.insert(
                    PromptEntity(
                        promptHash = hash,
                        structuralSignature = forged.structuralSignature,
                        purpose = SINGLE_SESSION_PURPOSE,
                        estimatedTokens = forged.estimatedTokens,
                        firstSentAtEpochMs = System.currentTimeMillis(),
                    ),
                )
                recordRecentText(forged.text)
                maybePrune()
                result
            }

        /**
         * The most recent full prompt texts (for the AI verifier); oldest first.
         * Memory-only — never written to disk.
         */
        fun recentTextsForAi(): List<String> = recentTexts.toList()

        /** Current ledger statistics. */
        suspend fun stats(): PromptLedgerStats =
            withContext(io) {
                val count = dao.count()
                PromptLedgerStats(
                    totalSent = count,
                    uniqueHashes = count,
                    structuralSpaceEstimate = PromptCorpus.estimatedCombinationSpace(),
                )
            }

        private fun recordRecentText(text: String) {
            if (recentTexts.size >= RECENT_TEXT_RING) {
                recentTexts.removeFirst()
            }
            recentTexts.addLast(text)
        }

        private suspend fun maybePrune() {
            insertCount++
            if (insertCount % PRUNE_INTERVAL == 0L) {
                dao.pruneOldest(PRUNE_KEEP_NEWEST)
            }
        }

        private companion object {
            const val RECENT_TEXT_RING = 20

            const val PRUNE_INTERVAL = 256L

            const val PRUNE_KEEP_NEWEST = 10_000
        }
    }

/** SHA-256 of [text] as lowercase hex. */
internal fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Ledger rows are recorded with a purpose tag; single sessions use this constant. */
internal const val SINGLE_SESSION_PURPOSE = "SINGLE_SESSION"
