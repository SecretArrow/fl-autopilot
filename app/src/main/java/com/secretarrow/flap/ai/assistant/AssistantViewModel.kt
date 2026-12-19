package com.secretarrow.flap.ai.assistant

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.core.data.repo.WalletRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Immutable UI state consumed by [com.secretarrow.flap.ai.ui.AssistantSheet]. */
data class AssistantUiState(
    val messages: List<AssistantEngine.AssistantMessage> = emptyList(),
    val busy: Boolean = false,
    val isConfigured: Boolean = true,
    val pendingConfirmations: List<AssistantEngine.PendingToolCall> = emptyList(),
    /** Transient error hint (e.g. "send failed") — null when clean. */
    val errorHint: String? = null,
)

/**
 * Assistant ViewModel: owns the chat history, runs [AssistantEngine] turns
 * and exposes navigation events for the NavigateTool.
 *
 * The UI calls [send]/[confirm]/[reject]/[clear]; route events flow out via
 * [navigateEvents] (values are NotifDeeplinks whitelist routes).
 */
@HiltViewModel
class AssistantViewModel
    @Inject
    constructor(
        private val engine: AssistantEngine,
        private val historyStore: AssistantHistoryStore,
        private val walletRepository: WalletRepository,
        private val serviceController: AssistantServiceController,
        private val provider: AiProvider,
    ) : ViewModel() {
        private val _state = MutableStateFlow(AssistantUiState())
        val state: StateFlow<AssistantUiState> = _state.asStateFlow()

        private val _navigateEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val navigateEvents: SharedFlow<String> = _navigateEvents.asSharedFlow()

        init {
            // Restore persisted history + refresh the AI-key availability flag.
            viewModelScope.launch {
                historyStore.observe.collect { persisted ->
                    if (!_state.value.busy) {
                        _state.update { it.copy(messages = persisted) }
                    }
                }
            }
            refreshConfigured()
        }

        /** Sends [text] as a user turn; [currentRoute] feeds the session context. */
        fun send(
            text: String,
            currentRoute: String?,
        ) {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || _state.value.busy) return
            val userMessage = AssistantEngine.AssistantMessage(role = "user", content = trimmed)
            _state.update { it.copy(busy = true, errorHint = null, messages = it.messages + userMessage) }
            viewModelScope.launch {
                try {
                    val context = buildContext(currentRoute)
                    val turn = engine.chat(history = _state.value.messages.dropLast(1), userText = trimmed, context = context)
                    turn.route?.let { route -> _navigateEvents.tryEmit(route) }
                    _state.update { current ->
                        current.copy(
                            busy = false,
                            messages = current.messages + turn.reply,
                            pendingConfirmations = current.pendingConfirmations + turn.pendingConfirmations,
                        )
                    }
                    historyStore.append(userMessage, turn.reply)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            busy = false,
                            errorHint = "Assistant turn failed: ${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
            }
        }

        /** Confirms the pending tool with [id]. */
        fun confirm(id: String) {
            resolvePending(id)?.let { pending -> runConfirmation(pending, confirmed = true) }
        }

        /** Rejects the pending tool with [id]. */
        fun reject(id: String) {
            resolvePending(id)?.let { pending -> runConfirmation(pending, confirmed = false) }
        }

        /** Clears the chat history (persists the wipe). */
        fun clear() {
            _state.update { it.copy(messages = emptyList(), pendingConfirmations = emptyList(), errorHint = null) }
            viewModelScope.launch { historyStore.clear() }
        }

        private fun resolvePending(id: String): AssistantEngine.PendingToolCall? = _state.value.pendingConfirmations.firstOrNull { it.id == id }

        private fun runConfirmation(
            pending: AssistantEngine.PendingToolCall,
            confirmed: Boolean,
        ) {
            if (_state.value.busy) return
            _state.update { it.copy(busy = true, errorHint = null) }
            viewModelScope.launch {
                try {
                    val context = buildContext(null)
                    val turn =
                        if (confirmed) {
                            engine.confirm(pending, history = _state.value.messages, context = context)
                        } else {
                            engine.reject(pending, history = _state.value.messages, context = context)
                        }
                    _state.update { current ->
                        current.copy(
                            busy = false,
                            messages = current.messages + turn.reply,
                            pendingConfirmations = current.pendingConfirmations.filterNot { it.id == pending.id } + turn.pendingConfirmations,
                        )
                    }
                    historyStore.append(turn.reply)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            busy = false,
                            errorHint = "Confirmation failed: ${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                }
            }
        }

        private suspend fun buildContext(currentRoute: String?): AssistantSessionContext =
            AssistantSessionContext(
                walletAddress = walletRepository.activeAccount.first()?.address,
                serviceState = serviceController.state,
                currentRoute = currentRoute,
                atEpochMs = System.currentTimeMillis(),
            )

        private fun refreshConfigured() {
            viewModelScope.launch {
                val configured =
                    runCatching { provider.isConfigured() }.getOrDefault(false)
                _state.update { it.copy(isConfigured = configured) }
            }
        }
    }
