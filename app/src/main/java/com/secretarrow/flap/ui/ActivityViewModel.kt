package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.core.data.db.AutomationLogDao
import com.secretarrow.flap.core.data.db.AutomationLogEntity
import com.secretarrow.flap.core.data.db.TransactionDao
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.db.VoucherDao
import com.secretarrow.flap.core.data.db.VoucherEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The three Activity tabs. */
enum class ActivityTab { TRANSACTIONS, VOUCHERS, LOG }

/** Activity screen state. */
data class ActivityUiState(
    val loading: Boolean = true,
    val tab: ActivityTab = ActivityTab.TRANSACTIONS,
    val transactions: List<TransactionEntity> = emptyList(),
    val vouchers: List<VoucherEntity> = emptyList(),
    val confirmedVouchersFlop: Double = 0.0,
    val unconfirmedVouchersFlop: Double = 0.0,
    val log: List<AutomationLogEntity> = emptyList(),
    /** Level filter applied to the log tab (null = ALL). */
    val logFilter: UiFormatting.LogLevel? = null,
)

/**
 * Activity ViewModel: transactions, vouchers (with header totals) and the
 * automation log with level filtering. The default tab is decided by the
 * deep link that opened the screen (flap://transactions / flap://vouchers).
 */
@HiltViewModel
class ActivityViewModel
    @Inject
    constructor(
        private val transactionDao: TransactionDao,
        private val voucherDao: VoucherDao,
        private val logDao: AutomationLogDao,
    ) : ViewModel() {
        private val tab = MutableStateFlow(ActivityTab.TRANSACTIONS)
        private val logFilter = MutableStateFlow<UiFormatting.LogLevel?>(null)
        private val confirmed = MutableStateFlow(0.0)
        private val unconfirmed = MutableStateFlow(0.0)

        private val transactions =
            transactionDao
                .observeRecent(limit = 100)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        private val vouchers =
            voucherDao
                .observeAll()
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        private val rawLog =
            logDao
                .observeRecent(limit = 200)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

        val uiState: StateFlow<ActivityUiState> =
            combine(
                tab,
                transactions,
                vouchers,
                rawLog,
                combine(logFilter, confirmed, unconfirmed) { f, c, u -> Triple(f, c, u) },
            ) { tab, txs, vouchers, rawLog, extra ->
                val (filter, confirmedTotal, unconfirmedTotal) = extra
                val log =
                    when (filter) {
                        null -> rawLog
                        else -> rawLog.filter { UiFormatting.levelOf(it.level) == filter }
                    }
                ActivityUiState(
                    loading = false,
                    tab = tab,
                    transactions = txs,
                    vouchers = vouchers,
                    confirmedVouchersFlop = confirmedTotal,
                    unconfirmedVouchersFlop = unconfirmedTotal,
                    log = log,
                    logFilter = filter,
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ActivityUiState())

        init {
            refreshTotals()
        }

        /** Sets the active tab (from the bottom bar or a deep link). */
        fun setTab(newTab: ActivityTab) {
            tab.value = newTab
        }

        /** Sets the log level filter (null = ALL). */
        fun setLogFilter(level: UiFormatting.LogLevel?) {
            logFilter.value = level
        }

        /** Recomputes the voucher header totals (suspend DAO aggregates). */
        fun refreshTotals() {
            viewModelScope.launch {
                confirmed.value = runCatching { voucherDao.confirmedTotal() }.getOrDefault(0.0)
                unconfirmed.value = runCatching { voucherDao.unconfirmedTotal() }.getOrDefault(0.0)
            }
        }
    }
