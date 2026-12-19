package com.secretarrow.flap.core.data.repo

import com.secretarrow.flap.core.data.db.ActivityEventDao
import com.secretarrow.flap.core.data.db.ActivityEventEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow

/**
 * Room-backed [ActivityRepository]: the offline wallet activity log powering
 * the participation statistics and the account activity panels.
 */
@Singleton
class ActivityRepositoryImpl
    @Inject
    constructor(
        private val dao: ActivityEventDao,
    ) : ActivityRepository {
        override val recent: Flow<List<ActivityEventEntity>> = dao.observeRecent()

        override fun forAccount(accountId: String): Flow<List<ActivityEventEntity>> = dao.observeForAccount(accountId)

        override suspend fun record(
            accountId: String,
            address: String,
            kind: String,
            detail: String,
            freeFlop: String?,
            nonce: Long?,
        ) {
            dao.insert(
                ActivityEventEntity(
                    accountId = accountId,
                    address = address,
                    kind = kind,
                    detail = detail,
                    freeFlop = freeFlop,
                    nonce = nonce,
                    occurredAt = System.currentTimeMillis(),
                ),
            )
        }

        override suspend fun faucetClaimCount(accountId: String): Int = dao.faucetClaimCount(accountId)

        override suspend fun clear(accountId: String) {
            dao.clearForAccount(accountId)
        }
    }
