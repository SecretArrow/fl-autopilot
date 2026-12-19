package com.secretarrow.flap.prompt

import com.secretarrow.flap.core.data.db.PromptDao
import com.secretarrow.flap.core.data.db.PromptEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** In-memory [PromptDao] for the prompt-package tests (no Room, no Android). */
class FakePromptDao : PromptDao {
    val rows = MutableStateFlow<List<PromptEntity>>(emptyList())
    private var nextId = 1L
    private var clock = 0L

    /** Advances the fake clock (newest-ness ordering for prune). */
    fun tick() {
        clock++
    }

    override suspend fun insert(record: PromptEntity): Long {
        val id = if (record.id == 0L) nextId++ else record.id
        rows.value = rows.value + record.copy(id = id)
        return id
    }

    override suspend fun findByHash(hash: String): PromptEntity? = rows.value.firstOrNull { it.promptHash == hash }

    override suspend fun countBySignature(signature: String): Int = rows.value.count { it.structuralSignature == signature }

    override suspend fun newest(limit: Int): List<PromptEntity> =
        rows.value.sortedByDescending { it.firstSentAtEpochMs }.take(limit)

    override suspend fun count(): Int = rows.value.size

    override suspend fun pruneOldest(keep: Int) {
        val keepIds =
            rows.value
                .sortedByDescending { it.firstSentAtEpochMs }
                .take(keep)
                .map { it.id }
                .toSet()
        rows.value = rows.value.filter { it.id in keepIds }
    }

    override suspend fun totalSent(): Int = rows.value.size
}

/** Scriptable [AiTextVerifier] fake: queues verdicts (null = gate skip). */
class FakeAiTextVerifier : com.secretarrow.flap.engine.prompt.AiTextVerifier {
    val calls = mutableListOf<Pair<String, String>>()
    val queue = ArrayDeque<com.secretarrow.flap.engine.prompt.SimilarityVerdict?>()
    var default: com.secretarrow.flap.engine.prompt.SimilarityVerdict? = null

    override suspend fun assessSimilarity(
        a: String,
        b: String,
    ): com.secretarrow.flap.engine.prompt.SimilarityVerdict? {
        calls += a to b
        return queue.removeFirstOrNull() ?: default
    }
}
