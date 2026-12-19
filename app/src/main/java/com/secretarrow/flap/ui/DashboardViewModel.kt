package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.automation.TaskConfigStore
import com.secretarrow.flap.automation.model.NetworkHealth
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.SessionDao
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import com.secretarrow.flap.engine.NetworkMonitor
import com.secretarrow.flap.engine.RecoveryCenter
import com.secretarrow.flap.service.AutopilotService
import com.secretarrow.flap.service.ServiceController
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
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
    val masterEnabled: Boolean = true,
    val wallet: WalletAccount? = null,
    val network: NetworkHealth = NetworkHealth(),
    val stats: DashboardStats = DashboardStats(),
    val recentLog: List<DashboardLogRow> = emptyList(),
    val pendingRecovery: Int = 0,
    val refreshingBalance: Boolean = false,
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
        private val faucetRepository: FaucetRepository,
        private val sessionDao: SessionDao,
        private val voucherDao: VoucherDao,
        private val logDao: AutomationLogDao,
        private val recoveryCenter: RecoveryCenter,
        private val networkMonitor: NetworkMonitor,
        private val configStore: TaskConfigStore,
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
        )

        private val core: StateFlow<Core> =
            combine(
                AutopilotService.state,
                walletRepository.activeAccount,
                networkMonitor.health,
                recoveryCenter.pendingItems,
                configStore.masterEnabled,
            ) { serviceState, wallet, network, pending, master ->
                Core(serviceState, wallet, network, pending, master)
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                Core(AutopilotService.State.STOPPED, null, NetworkHealth(), emptyList(), true),
            )

        val uiState: StateFlow<DashboardUiState> =
            combine(core, pane) { core, pane ->
                DashboardUiState(
                    loading = false,
                    serviceState = core.serviceState,
                    wallet = core.wallet,
                    network = core.network,
                    pendingRecovery = core.pending.size,
                    masterEnabled = core.master,
                    recentLog = pane.log,
                    stats = pane.stats,
                    refreshingBalance = pane.refreshingBalance,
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
        }

        /** Recomputes the suspend-only counters (24 h claims, sessions, vouchers). */
        fun refreshStats() {
            viewModelScope.launch {
                val since = System.currentTimeMillis() - 24 * 3_600_000L
                val claims =
                    runCatching {
                        faucetRepository.recentClaims().first().count { it.requestedAtEpochMs >= since }
                    }.getOrDefault(0)
                val sessions = runCatching { sessionDao.active().size }.getOrDefault(0)
                val vouchers = runCatching { voucherDao.confirmedTotal() }.getOrDefault(0.0)
                stats.value =
                    DashboardStats(
                        claims24h = claims,
                        activeSessions = sessions,
                        confirmedVouchersFlop = vouchers,
                    )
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
