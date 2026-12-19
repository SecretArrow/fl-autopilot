package com.secretarrow.flap.ui

import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.repo.FaucetRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Builds the Dashboard's quick-stat tiles (24 h claims, active sessions,
 * confirmed voucher total) from the repositories so the ViewModel stays
 * constructor-parameter lean.
 */
@Singleton
class DashboardStatsAggregator
    @Inject
    constructor(
        private val faucetRepository: FaucetRepository,
        private val sessionDao: SessionDao,
        private val voucherDao: VoucherDao,
    ) {
        /** One suspend snapshot of every quick-stat tile. */
        suspend fun snapshot(): DashboardStats {
            val since = System.currentTimeMillis() - 24 * 3_600_000L
            val claims =
                runCatching {
                    faucetRepository.recentClaims().first().count { it.requestedAtEpochMs >= since }
                }.getOrDefault(0)
            val sessions = runCatching { sessionDao.active().size }.getOrDefault(0)
            val vouchers = runCatching { voucherDao.confirmedTotal() }.getOrDefault(0.0)
            return DashboardStats(
                claims24h = claims,
                activeSessions = sessions,
                confirmedVouchersFlop = vouchers,
            )
        }
    }
