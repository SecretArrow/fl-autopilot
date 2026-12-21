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

        /** Snapshot of the counters that are suspend-only (DAO aggregates). */
        private val stats = MutableStateFlow(DashboardStats())

        private val recentLog: StateFlow<List<DashboardLogRow>> =
            logDao.observeRecent(limit = 10).map { rows -> rows.map { it.toRow() } }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                emptyList(),
            )

        private data class Pane(
            val log: List<DashboardLogRow>,
            val stats: DashboardStats,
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
                Pane(emptyList(), DashboardStats(), false, null, null),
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
                    stats = pane.stats,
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
            // cadence. The loop lives on viewModelScope: leaving the tab
            // disposes the entry and cancels it, so nothing spins in the
            // background.
            viewModelScope.launch {
                var tick = 0L
                while (true) {
                    delay(10_000)
                    stats.value = runCatching { statsAggregator.snapshot() }.getOrDefault(stats.value)
                    if (tick % 3 == 0L) {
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
                stats.value = runCatching { statsAggregator.snapshot() }.getOrDefault(DashboardStats())
            }
            viewModelScope.launch {
                runCatching { minerSelector.selectPoolNow() }
            }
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
    }
