package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.model.NetworkHealth
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.engine.MinerSelector
import com.secretarrow.flap.engine.NetworkMonitor
import com.secretarrow.flap.engine.RecoveryCenter
import com.secretarrow.flap.service.AutopilotService
import com.secretarrow.flap.service.BatteryStatusMonitor
import com.secretarrow.flap.service.ServiceController
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** One row of the "Recent activity" list on the Dashboard. */
data class DashboardLogRow(
    val level: String,
    val taskId: String?,
    val message: String,
    val atEpochMs: Long,
)

/** One ranked miner of the live pool (best first — rank 1 is the buy target). */
data class MinerPoolRow(
    val rank: Int,
    val minerAddress: String,
    val offerId: String,
    val score: Double,
    val minEscrowFlop: Double,
    val model: String,
)

/** Aggregated quick stats shown as tiles on the Dashboard. */
data class DashboardStats(
    /** Faucet claims attempted within the rolling 24 h window. */
    val claims24h: Int = 0,
    /** Sessions currently PENDING or RUNNING. */
    val activeSessions: Int = 0,
    /** Confirmed on-chain voucher total (FLOP). */
    val confirmedVouchersFlop: Double = 0.0,
)

/** Everything the Dashboard screen renders. */
data class DashboardUiState(
    val loading: Boolean = true,
    val serviceState: AutopilotService.State = AutopilotService.State.STOPPED,
    val pulse: AutopilotService.Pulse = AutopilotService.Pulse(),
    val batteryExempt: Boolean = true,
    val masterEnabled: Boolean = true,
    val wallet: WalletAccount? = null,
    val network: NetworkHealth = NetworkHealth(),
    val stats: DashboardStats = DashboardStats(),
    /** Wall clock of the last successful stats re-aggregation (0 = never); drives the "Updated Xs ago" caption. */
    val lastStatsRefreshEpochMs: Long = 0L,
    val recentLog: List<DashboardLogRow> = emptyList(),
    val pendingRecovery: Int = 0,
    val refreshingBalance: Boolean = false,
    /** The ranked live miner pool — one entry per usable miner (live data). */
    val minerPool: List<MinerPoolRow> = emptyList(),
    /** Transient inline feedback (banner); null when clean. */
    val message: String? = null,
    /** Error text for the whole-screen error state; null when healthy. */
    val error: String? = null,
)

/**
 * Dashboard (home screen) ViewModel: service control card, wallet summary,
 * network health strip, quick stats, recent activity and the recovery badge.
 * Every value comes from a real flow or an explicit user action.
 */
@HiltViewModel
class DashboardViewModel
    @Inject
    constructor(
        private val serviceController: ServiceController,
        private val walletRepository: WalletRepository,
        private val statsAggregator: DashboardStatsAggregator,
        private val logDao: AutomationLogDao,
        private val recoveryCenter: RecoveryCenter,
        private val networkMonitor: NetworkMonitor,
        private val configStore: TaskConfigStore,
        private val batteryStatus: BatteryStatusMonitor,
        private val minerSelector: MinerSelector,
    ) : ViewModel() {
        private val refreshingBalance = MutableStateFlow(false)
        private val message = MutableStateFlow<String?>(null)
        private val error = MutableStateFlow<String?>(null)

        /** Whether the Dashboard is visible (screen resumed). While false the
         *  auto-refresh loop idles — no DAO aggregates, no network. */
        private val active = MutableStateFlow(true)

        /** One aggregate pass: the counters + the wall clock they were taken at. */
        private data class StatsSnapshot(
            val stats: DashboardStats = DashboardStats(),
            val refreshedAtEpochMs: Long = 0L,
        )

        /** Latest counters (suspend-only DAO aggregates) + their freshness stamp. */
        private val stats = MutableStateFlow(StatsSnapshot())

        private val recentLog: StateFlow<List<DashboardLogRow>> =
            logDao.observeRecent(limit = 10).map { rows -> rows.map { it.toRow() } }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                emptyList(),
            )

        private data class Pane(
            val log: List<DashboardLogRow>,
            val stats: StatsSnapshot,
            val refreshingBalance: Boolean,
            val message: String?,
            val error: String?,
        )

        /** The ranked live miner pool, mapped to display rows as it lands. */
        private val minerPool: StateFlow<List<MinerPoolRow>> =
            minerSelector.pool
                .map { pool ->
                    pool.mapIndexed { index, selection ->
                        MinerPoolRow(
                            rank = index + 1,
                            minerAddress = selection.minerAddress,
                            offerId = selection.offerId,
                            score = selection.score,
                            minEscrowFlop = selection.minEscrowFlop,
                            model = selection.model,
                        )
                    }
                }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        private val pane: StateFlow<Pane> =
            combine(recentLog, stats, refreshingBalance, message, error) { log, stats, refreshing, message, error ->
                Pane(log, stats, refreshing, message, error)
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                Pane(emptyList(), StatsSnapshot(), false, null, null),
            )

        private data class Core(
            val serviceState: AutopilotService.State,
            val wallet: WalletAccount?,
            val network: NetworkHealth,
            val pending: List<RecoveryCenter.RecoveryItem>,
            val master: Boolean,
            val pulse: AutopilotService.Pulse,
            val batteryExempt: Boolean,
        )

        /** True while Android still "optimizes" the app — the #1 cause of the
         *  service dying overnight (Doze suspends WorkManager for hours). */
        private val batteryExempt: StateFlow<Boolean> =
            batteryStatus.exempt.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

        private val core: StateFlow<Core> =
            combine(
                AutopilotService.state,
                walletRepository.activeAccount,
                networkMonitor.health,
                recoveryCenter.pendingItems,
                combine(configStore.masterEnabled, AutopilotService.pulse, batteryExempt) { master, pulse, exempt ->
                    Triple(master, pulse, exempt)
                },
            ) { serviceState, wallet, network, pending, extras ->
                Core(serviceState, wallet, network, pending, extras.first, extras.second, extras.third)
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                Core(AutopilotService.State.STOPPED, null, NetworkHealth(), emptyList(), true, AutopilotService.Pulse(), true),
            )

        val uiState: StateFlow<DashboardUiState> =
            combine(core, pane, minerPool) { core, pane, minerPool ->
                DashboardUiState(
                    loading = false,
                    serviceState = core.serviceState,
                    pulse = core.pulse,
                    batteryExempt = core.batteryExempt,
                    wallet = core.wallet,
                    network = core.network,
                    pendingRecovery = core.pending.size,
                    masterEnabled = core.master,
                    recentLog = pane.log,
                    stats = pane.stats.stats,
                    lastStatsRefreshEpochMs = pane.stats.refreshedAtEpochMs,
                    refreshingBalance = pane.refreshingBalance,
                    minerPool = minerPool,
                    message = pane.message,
                    error = pane.error,
                )
            }.catch { e ->
                emit(DashboardUiState(loading = false, error = e.message ?: "Failed to load dashboard"))
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

        init {
            refreshStats()
            viewModelScope.launch {
                runCatching { recoveryCenter.refresh() }
            }
            // AUTO-REFRESH: the stat tiles must always show the CURRENT
            // numbers, not whatever was true when the screen was opened.
            // While the Dashboard is visible, re-aggregate the suspend-only
            // counters every 10 s (matching the automation cadence) and
            // re-rank the live miner pool + recovery queue on a slower 30 s
            // cadence. LIFECYCLE-AWARE: the screen reports its visibility via
            // [setActive]; while inactive the loop keeps ticking on a cheap
            // 1 s poll but skips ALL work, so a backgrounded app runs no DB
            // queries and no network calls until it returns to the foreground.
            // Leaving the tab disposes the entry and cancels viewModelScope —
            // and with it this loop.
            viewModelScope.launch {
                var tick = 0L
                while (true) {
                    delay(if (active.value) STATS_REFRESH_INTERVAL_MS else IDLE_POLL_INTERVAL_MS)
                    if (!active.value) continue // idle: no aggregates, no network
                    snapshotStatsNow()
                    if (tick % 3L == 0L) {
                        runCatching { minerSelector.selectPoolNow() }
                        runCatching { recoveryCenter.refresh() }
                    }
                    tick++
                }
            }
        }

        /** Recomputes the suspend-only counters (24 h claims, sessions, vouchers)
         *  and re-ranks the miner pool from the LIVE flopmesh offer list. */
        fun refreshStats() {
            viewModelScope.launch {
                snapshotStatsNow()
            }
            viewModelScope.launch {
                runCatching { minerSelector.selectPoolNow() }
            }
        }

        /** One stats pass: DAO aggregates + the freshness stamp (kept on a
         *  failure — the caption must show the LAST successful aggregate). */
        private suspend fun snapshotStatsNow(nowEpochMs: Long = System.currentTimeMillis()) {
            stats.value = runCatching { StatsSnapshot(statsAggregator.snapshot(), nowEpochMs) }.getOrDefault(stats.value)
        }

        /**
         * Visibility switch driven by the screen's lifecycle: true while the
         * Dashboard is resumed, false when paused/stopped or the screen is
         * left. The auto-refresh loop consults it every iteration and idles
         * (skips all DB + network work) while false.
         */
        fun setActive(isActive: Boolean) {
            active.value = isActive
        }

        /** Starts the autopilot foreground service. */
        fun startService() {
            runAction {
                serviceController.start()
                "Automation started"
            }
        }

        /** Pauses the running service (keeps the process alive). */
        fun pauseService() {
            runAction {
                serviceController.pause()
                "Automation paused"
            }
        }

        /** Resumes a paused service. */
        fun resumeService() {
            runAction {
                serviceController.resume()
                "Automation resumed"
            }
        }

        /**
         * Full stop. Called only after the dashboard's master-switch
         * confirmation; also flips the scheduler master switch off so no
         * WorkManager backstop keeps running tasks.
         */
        fun stopServiceConfirmed() {
            viewModelScope.launch {
                runCatching { configStore.setMasterEnabled(false) }
                runAction {
                    serviceController.stop()
                    "Automation stopped"
                }
            }
        }

        /** Refreshes the active wallet balance on-chain. */
        fun refreshBalance() {
            val wallet = uiState.value.wallet ?: return
            if (refreshingBalance.value) return
            refreshingBalance.value = true
            viewModelScope.launch {
                try {
                    walletRepository.refreshBalance(wallet.id)
                    message.value = "Balance refreshed"
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = "Balance refresh failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    refreshingBalance.value = false
                    refreshStats()
                }
            }
        }

        /** Clears the transient inline message. */
        fun consumeMessage() {
            message.value = null
        }

        private fun runAction(block: () -> String) {
            message.value =
                try {
                    block()
                } catch (e: Exception) {
                    "Action failed: ${e.message ?: e.javaClass.simpleName}"
                }
        }

        private fun AutomationLogEntity.toRow() =
            DashboardLogRow(
                level = level,
                taskId = taskId,
                message = message,
                atEpochMs = atEpochMs,
            )

        private companion object {
            /** Stats re-aggregation cadence while the Dashboard is visible. */
            const val STATS_REFRESH_INTERVAL_MS = 10_000L

            /** Cheap re-check interval while the screen is hidden — no work runs. */
            const val IDLE_POLL_INTERVAL_MS = 1_000L
        }
    }
