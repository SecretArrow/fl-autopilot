package com.secretarrow.flap.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.ai.AiApiKey
import com.secretarrow.flap.ai.AiKeyManager
import com.secretarrow.flap.ai.AiSettings
import com.secretarrow.flap.ai.AiSettingsStore
import com.secretarrow.flap.ai.AiUsageSummary
import com.secretarrow.flap.ai.AiUsageTracker
import com.secretarrow.flap.core.data.model.AppSettings
import com.secretarrow.flap.core.data.model.ThemeMode
import com.secretarrow.flap.core.data.repo.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Settings screen state (app settings + AI settings + key manager). */
data class SettingsUiState(
    val loading: Boolean = true,
    val settings: AppSettings = AppSettings(),
    val aiSettings: AiSettings = AiSettings(),
    val keys: List<AiApiKey> = emptyList(),
    val usage: AiUsageSummary? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val messageSeverity: UiSeverity = UiSeverity.Info,
)

/**
 * Settings ViewModel: General (theme, app lock), Spending, Inference,
 * AI Assistant (settings + API key manager + usage) and About.
 */
@HiltViewModel
class SettingsViewModel
    @Inject
    constructor(
        private val settingsRepository: SettingsRepository,
        private val aiSettingsStore: AiSettingsStore,
        private val aiKeyManager: AiKeyManager,
        private val aiUsageTracker: AiUsageTracker,
    ) : ViewModel() {
        private val busy = MutableStateFlow(false)
        private val message = MutableStateFlow<Pair<String, UiSeverity>?>(null)
        private val usage = MutableStateFlow<AiUsageSummary?>(null)

        val uiState: StateFlow<SettingsUiState> =
            combine(
                settingsRepository.settings,
                aiSettingsStore.settings,
                aiKeyManager.keys,
                combine(busy, message, usage) { b, m, u -> Triple(b, m, u) },
            ) { app, ai, keys, extra ->
                val (busy, message, usage) = extra
                SettingsUiState(
                    loading = false,
                    settings = app,
                    aiSettings = ai,
                    keys = keys,
                    usage = usage,
                    busy = busy,
                    message = message?.first,
                    messageSeverity = message?.second ?: UiSeverity.Info,
                )
            }.catch { e ->
                emit(
                    SettingsUiState(
                        loading = false,
                        message = "Failed to load settings: ${e.message ?: e.javaClass.simpleName}",
                        messageSeverity = UiSeverity.Error,
                    ),
                )
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

        init {
            viewModelScope.launch {
                aiUsageTracker.summary.collect { usage.value = it }
            }
        }

        // ------------------------------------------------------------------
        // General
        // ------------------------------------------------------------------

        /** Cycles the theme System -> Light -> Dark -> System. */
        fun cycleTheme() {
            updateSettings {
                val next =
                    when (it.themeMode) {
                        ThemeMode.System -> ThemeMode.Light
                        ThemeMode.Light -> ThemeMode.Dark
                        ThemeMode.Dark -> ThemeMode.System
                    }
                it.copy(themeMode = next)
            }
        }

        fun setAppLockEnabled(enabled: Boolean) {
            updateSettings { it.copy(appLockEnabled = enabled) }
        }

        // ------------------------------------------------------------------
        // Spending
        // ------------------------------------------------------------------

        fun setDailySpendBudget(value: Double) = updateSettings { it.copy(dailySpendBudgetFlop = value) }

        fun setLowBalanceThreshold(value: Double) = updateSettings { it.copy(lowBalanceThresholdFlop = value) }

        fun setRefillTarget(value: Double) = updateSettings { it.copy(refillTargetFlop = value) }

        fun setMaxDailyRefills(value: Int) = updateSettings { it.copy(maxDailyRefills = value.coerceAtLeast(0)) }

        fun setMaxSessionEscrow(value: Double) = updateSettings { it.copy(maxSessionEscrowFlop = value) }

        fun setPreferredMinerAddress(address: String) {
            updateSettings { it.copy(preferredMinerAddress = address.trim().ifEmpty { null }) }
        }

        fun setCustomRpcUrl(url: String) {
            updateSettings { it.copy(customRpcUrl = url.trim().ifEmpty { null }) }
        }

        // ------------------------------------------------------------------
        // Inference
        // ------------------------------------------------------------------

        fun setInferenceModel(model: String) {
            updateSettings { it.copy(inferenceModel = model.trim().ifEmpty { null }) }
        }

        fun setInferenceMaxTokens(tokens: Int) = updateSettings { it.copy(inferenceMaxTokens = tokens.coerceIn(256, 8192)) }

        fun setInferencePromptMode(mode: String) = updateSettings { it.copy(inferencePromptMode = mode) }

        fun setInferenceFixedPrompt(prompt: String) = updateSettings { it.copy(inferenceFixedPrompt = prompt) }

        // ------------------------------------------------------------------
        // AI Assistant
        // ------------------------------------------------------------------

        fun setAi(transform: (AiSettings) -> AiSettings) {
            viewModelScope.launch {
                runCatching { aiSettingsStore.update(transform) }
                    .onFailure { message.value = ("AI settings update failed: ${it.message}") to UiSeverity.Error }
            }
        }

        fun setFreeModeOnly(enabled: Boolean) = setAi { it.copy(freeModeOnly = enabled) }

        fun setDefaultModel(model: String) = setAi { it.copy(defaultModelId = model.trim().ifEmpty { null }) }

        fun setTemperature(value: Double) = setAi { it.copy(temperature = value.coerceIn(0.0, 2.0)) }

        fun setAiMaxTokens(tokens: Int) = setAi { it.copy(maxTokens = tokens.coerceIn(64, 32_768)) }

        fun setMemoryTurns(turns: Int) = setAi { it.copy(memoryTurns = turns.coerceIn(1, 50)) }

        fun setAutoFailover(enabled: Boolean) = setAi { it.copy(autoFailover = enabled) }

        fun setCollectUsageStats(enabled: Boolean) = setAi { it.copy(collectUsageStats = enabled) }

        // ------------------------------------------------------------------
        // API key manager
        // ------------------------------------------------------------------

        /** Adds an OpenRouter key (validates first; shows the typed failure). */
        fun addKey(
            label: String,
            plaintext: String,
        ) {
            if (busy.value) return
            busy.value = true
            viewModelScope.launch {
                try {
                    aiKeyManager.addKey(label = label.trim(), plaintextKey = plaintext.trim(), validate = true)
                    message.value = "Key added and validated" to UiSeverity.Success
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message.value = ("Key rejected: ${e.message ?: e.javaClass.simpleName}") to UiSeverity.Error
                } finally {
                    busy.value = false
                }
            }
        }

        /** Removes one stored key. */
        fun removeKey(id: String) {
            viewModelScope.launch {
                runCatching { aiKeyManager.deleteKey(id) }
                    .onSuccess { message.value = "Key removed" to UiSeverity.Info }
                    .onFailure { message.value = ("Remove failed: ${it.message}") to UiSeverity.Error }
            }
        }

        /** Clears the inline message. */
        fun consumeMessage() {
            message.value = null
        }

        private fun updateSettings(transform: (AppSettings) -> AppSettings) {
            viewModelScope.launch {
                runCatching { settingsRepository.update(transform) }
                    .onFailure { message.value = ("Settings update failed: ${it.message}") to UiSeverity.Error }
            }
        }
    }
