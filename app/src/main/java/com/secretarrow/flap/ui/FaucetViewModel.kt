package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.core.data.model.ClaimEligibility
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.data.model.FaucetStatusSnapshot
import com.secretarrow.flap.core.data.model.WalletAccount
import com.secretarrow.flap.core.data.repo.FaucetRepository
import com.secretarrow.flap.core.data.repo.WalletRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Result banner of the last explicit claim attempt. */
data class ClaimFeedback(
    val kind: ClaimOutcomeKind,
    val text: String,
)

/** Faucet screen state. */
data class FaucetUiState(
    val loading: Boolean = true,
    val wallet: WalletAccount? = null,
    val status: FaucetStatusSnapshot? = null,
    val eligibility: ClaimEligibility? = null,
    val history: List<ClaimRecord> = emptyList(),
    val claiming: Boolean = false,
    val refreshing: Boolean = false,
    val feedback: ClaimFeedback? = null,
    val error: String? = null,
)

/**
 * Faucet ViewModel: status snapshot, local eligibility estimate, explicit
 * claim and per-wallet claim history.
 */
@HiltViewModel
class FaucetViewModel
    @Inject
    constructor(
        private val faucetRepository: FaucetRepository,
        private val walletRepository: WalletRepository,
    ) : ViewModel() {
        private val eligibility = MutableStateFlow<ClaimEligibility?>(null)
        private val claiming = MutableStateFlow(false)
        private val refreshing = MutableStateFlow(false)
        private val feedback = MutableStateFlow<ClaimFeedback?>(null)
        private val error = MutableStateFlow<String?>(null)

        @kotlinx.coroutines.ExperimentalCoroutinesApi
        private val history =
            walletRepository.activeAccount
                .flatMapLatest { account ->
                    if (account == null) flowOf(emptyList()) else faucetRepository.claimsFor(account.id)
                }

        private data class Pane(
            val eligibility: ClaimEligibility?,
            val claiming: Boolean,
            val refreshing: Boolean,
            val feedback: ClaimFeedback?,
            val error: String?,
        )

        private val pane: StateFlow<Pane> =
            combine(
                eligibility,
                claiming,
                refreshing,
                feedback,
                error,
            ) { eligibility, claiming, refreshing, feedback, error ->
                Pane(eligibility, claiming, refreshing, feedback, error)
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                Pane(null, false, false, null, null),
            )

        @kotlinx.coroutines.ExperimentalCoroutinesApi
        val uiState: StateFlow<FaucetUiState> =
            combine(
                walletRepository.activeAccount,
                faucetRepository.status,
                history,
                pane,
            ) { wallet, status, history, pane ->
                FaucetUiState(
                    loading = false,
                    wallet = wallet,
                    status = status,
                    eligibility = pane.eligibility,
                    history = history,
                    claiming = pane.claiming,
                    refreshing = pane.refreshing,
                    feedback = pane.feedback,
                    error = pane.error,
                )
            }.catch { e ->
                emit(FaucetUiState(loading = false, error = e.message ?: "Failed to load faucet"))
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FaucetUiState())

        init {
            refreshStatus()
        }

        /** Refreshes the /limits snapshot and the local eligibility estimate. */
        fun refreshStatus() {
            if (refreshing.value) return
            refreshing.value = true
            viewModelScope.launch {
                try {
                    faucetRepository.refreshStatus()
                    refreshEligibility()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error.value = "Faucet status unavailable: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    refreshing.value = false
                }
            }
        }

        /** Explicit user claim — shows the honest typed outcome. */
        fun claim() {
            val wallet = uiState.value.wallet ?: return
            if (claiming.value) return
            claiming.value = true
            feedback.value = null
            viewModelScope.launch {
                try {
                    val record = faucetRepository.claim(wallet.id, autoTriggered = false)
                    feedback.value =
                        when (record.kind) {
                            ClaimOutcomeKind.Granted ->
                                ClaimFeedback(
                                    kind = record.kind,
                                    text =
                                        "Granted ${record.amountFlop ?: 0} FLOP" +
                                            (record.txHash?.let { " — tx ${UiFormatting.shortenHash(it)}" } ?: ""),
                                )
                            ClaimOutcomeKind.Refused ->
                                ClaimFeedback(
                                    kind = record.kind,
                                    text = "Refused: ${record.reason ?: record.message ?: "not eligible"}",
                                )
                            ClaimOutcomeKind.RequiresWeb ->
                                ClaimFeedback(
                                    kind = record.kind,
                                    text =
                                        "This pool requires the official web faucet (captcha). " +
                                            (record.message ?: "Complete the flow in your browser, then retry here."),
                                )
                            ClaimOutcomeKind.Unknown ->
                                ClaimFeedback(
                                    kind = record.kind,
                                    text =
                                        "Outcome unknown (pending receipt) — reconciliation will settle it. " +
                                            (record.message ?: "No further action needed."),
                                )
                        }
                    refreshEligibility()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    feedback.value =
                        ClaimFeedback(ClaimOutcomeKind.Refused, "Claim failed: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    claiming.value = false
                }
            }
        }

        /** Dismisses the result banner. */
        fun consumeFeedback() {
            feedback.value = null
        }

        private fun refreshEligibility() {
            val wallet = uiState.value.wallet ?: return
            viewModelScope.launch {
                eligibility.value = runCatching { faucetRepository.claimEligibility(wallet.id) }.getOrNull()
            }
        }
    }
