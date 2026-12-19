package com.secretarrow.flap.ai

import com.secretarrow.flap.core.data.db.AiRequestDao
import com.secretarrow.flap.core.data.db.AiRequestEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Aggregates AI request records (Room `ai_requests`) into the live usage
 * summary the AI settings screen shows: totals, success rate, token counts,
 * estimated cost, per-model and per-day counts. Also provides the bounded
 * request history and the "clear all AI data" action.
 */
@Singleton
class AiUsageTracker
    @Inject
    constructor(
        private val requestDao: AiRequestDao,
    ) {
        /** Aggregated summary over ALL recorded requests (recomputed per emission). */
        val summary: Flow<AiUsageSummary> =
            requestDao.observeRecent(limit = Int.MAX_VALUE).map { rows -> aggregate(rows.map { it.toDomain() }) }

        /** Last [limit] request records, newest first (bounded history). */
        fun history(limit: Int = 100): Flow<List<AiRequestRecord>> =
            requestDao.observeRecent(limit = limit).map { rows -> rows.map { it.toDomain() } }

        /** Deletes every recorded request (privacy: clear all AI data). */
        suspend fun clearAll() = requestDao.clear()

        /** Keeps only the newest [keep] rows — called after inserts to bound the table. */
        suspend fun prune(keep: Int = MAX_HISTORY) = requestDao.pruneKeeping(keep)

        companion object {
            /** Bounded history: the request table never grows unbounded. */
            const val MAX_HISTORY: Int = 1000

            /** Aggregation is pure — unit tested without Room. */
            fun aggregate(records: List<AiRequestRecord>): AiUsageSummary {
                val successes = records.count { it.success }
                val byModel =
                    records
                        .filter { it.success }
                        .groupingBy { it.model }
                        .eachCount()
                        .mapValues { it.value.toLong() }
                val byDay =
                    records
                        .filter { it.success }
                        .groupingBy { it.atEpochMs / DAY_MS }
                        .eachCount()
                        .mapValues { it.value.toLong() }
                return AiUsageSummary(
                    totalRequests = records.size.toLong(),
                    successRate = if (records.isEmpty()) 0.0 else successes.toDouble() / records.size,
                    tokensIn = records.sumOf { it.tokensIn },
                    tokensOut = records.sumOf { it.tokensOut },
                    costUsd = records.sumOf { it.costUsd },
                    byModel = byModel,
                    byDay = byDay,
                )
            }

            private const val DAY_MS: Long = 24L * 60 * 60 * 1000
        }
    }

/** Room row → domain record. */
fun AiRequestEntity.toDomain(): AiRequestRecord =
    AiRequestRecord(
        id = id,
        success = success,
        model = model,
        keyId = keyId,
        tokensIn = tokensIn,
        tokensOut = tokensOut,
        costUsd = costUsd,
        errorRedacted = errorRedacted,
        durationMs = durationMs,
        atEpochMs = atEpochMs,
    )

/** Domain record → Room row. */
fun AiRequestRecord.toEntity(): AiRequestEntity =
    AiRequestEntity(
        id = id,
        success = success,
        model = model,
        keyId = keyId,
        tokensIn = tokensIn,
        tokensOut = tokensOut,
        costUsd = costUsd,
        errorRedacted = errorRedacted,
        durationMs = durationMs,
        atEpochMs = atEpochMs,
    )
