package com.secretarrow.flap.engine

import com.secretarrow.flap.automation.AutomationTask
import com.secretarrow.flap.automation.TaskContext
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.data.db.MinerDao
import com.secretarrow.flap.core.data.db.toEntity
import com.secretarrow.flap.core.notifications.NotifCategory
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.NotifIds
import com.secretarrow.flap.core.notifications.Notifier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * TaskId.MINER_DISCOVERY — the COMPUTE pipeline's entry point.
 *
 * Fetches the full miner list from flopmesh `/api/miners` and upserts it into
 * `MinerDao`:
 *  - existing rows keep their `firstSeenEpochMs` and reliability counters
 *    (`settledSessions`/`failedSessions`) — the discovery pass never rewrites
 *    history, only presence/telemetry fields;
 *  - rows unseen for 48 h are pruned (dead miners must not linger in the
 *    Miner Manager list);
 *  - a COMPUTE_MINERS notification is posted ONLY when a NEW ready miner
 *    appears (old vs new address diff) — a routine re-discovery of the same
 *    set stays silent.
 *
 * flopmesh being unreachable is a normal, non-terminal condition (the task
 * retries on its schedule): the outcome is `Error` with a short reason, and
 * the cached miner table is left untouched.
 */
@Singleton
class MinerDiscoveryTask
    @Inject
    constructor(
        private val meshApi: MeshApi,
        private val minerDao: MinerDao,
        private val notifier: Notifier,
    ) : AutomationTask {
        override val taskId: TaskId = TaskId.MINER_DISCOVERY

        override suspend fun execute(ctx: TaskContext): TaskOutcome =
            try {
                val now = ctx.now()
                val discovered = meshApi.miners()
                val previous = minerDao.observeAll().first()
                val previousByAddress = previous.associateBy { it.address }

                val entities =
                    discovered.map { entry ->
                        val existing = previousByAddress[entry.address]
                        entry.toEntity(
                            firstSeen = existing?.firstSeenEpochMs ?: now,
                            lastSeen = now,
                            settled = existing?.settledSessions ?: 0,
                            failed = existing?.failedSessions ?: 0,
                        )
                    }
                if (entities.isNotEmpty()) minerDao.upsertAll(entities)
                minerDao.prune(cutoff = now - UNSEEN_PRUNE_MS)

                // New READY miner detection — notify once per newly-ready address.
                val oldReadyAddresses = previous.filter { it.ready }.map { it.address }.toSet()
                val newReady = discovered.filter { it.ready && it.address !in oldReadyAddresses }
                if (newReady.isNotEmpty()) {
                    val miner = newReady.first()
                    notifier.post(
                        category = NotifCategory.COMPUTE_MINERS,
                        id = NotifIds.eventId(NotifCategory.COMPUTE_MINERS, NEW_MINER_SEQ),
                        title = "New miner ready",
                        text =
                            "${miner.name} is accepting sessions" +
                                (newReady.size.takeIf { it > 1 }?.let { " (+${it - 1} more)" } ?: ""),
                        deeplink = NotifDeeplinks.DASHBOARD,
                    )
                }

                TaskOutcome.Ok(
                    message = "${discovered.size} miners (${discovered.count { it.ready }} ready)",
                    mutated = entities.isNotEmpty(),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                TaskOutcome.Error("flopmesh unreachable: ${e.message ?: e.javaClass.simpleName}")
            }

        private companion object {
            /** Rows unseen for 48 h are pruned. */
            const val UNSEEN_PRUNE_MS = 48 * 3600 * 1000L

            /** Stable notification slot for "new ready miner" events. */
            const val NEW_MINER_SEQ = 1
        }
    }
