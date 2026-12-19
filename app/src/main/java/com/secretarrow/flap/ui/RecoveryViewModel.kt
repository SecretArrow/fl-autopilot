package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.engine.RecoveryCenter
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Recovery Center screen state. */
data class RecoveryUiState(
    val loading: Boolean = true,
    val items: List<RecoveryCenter.RecoveryItem> = emptyList(),
    val lastRecovery: TaskOutcome? = null,
    val running: Boolean = false,
    val error: String? = null,
)

/**
 * Recovery Center ViewModel: pending items across the three lanes (ambiguous
 * claims, stuck sessions, unfinalized grants) + on-demand recovery runs.
 */
@HiltViewModel
class RecoveryViewModel
    @Inject
    constructor(
        private val recoveryCenter: RecoveryCenter,
    ) : ViewModel() {
        private val running = MutableStateFlow(false)
        private val error = MutableStateFlow<String?>(null)

        val uiState: StateFlow<RecoveryUiState> =
            combine(
                recoveryCenter.pendingItems,
                recoveryCenter.lastRecovery,
                running,
                error,
            ) { items, last, running, error ->
                RecoveryUiState(loading = false, items = items, lastRecovery = last, running = running, error = error)
            }.catch { e ->
                emit(RecoveryUiState(loading = false, error = e.message ?: "Failed to load recovery items"))
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecoveryUiState())

        /** Rebuilds the pending list from the three lanes. Called on entry. */
        fun refresh() {
            viewModelScope.launch {
                runCatching { recoveryCenter.refresh() }
                    .onFailure { error.value = it.message ?: it.javaClass.simpleName }
            }
        }

        /** Runs one full recovery pass NOW and shows the honest outcome. */
        fun runRecoveryNow() {
            if (running.value) return
            running.value = true
            viewModelScope.launch {
                try {
                    recoveryCenter.runRecoveryNow()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error.value = "Recovery run failed: ${e.message ?: e.javaClass.simpleName}"
                } finally {
                    running.value = false
                }
            }
        }

        /** Clears the error banner. */
        fun consumeError() {
            error.value = null
        }
    }
