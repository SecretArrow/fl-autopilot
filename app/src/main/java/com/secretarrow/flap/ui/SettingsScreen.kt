package com.secretarrow.flap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.BuildConfig
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.core.data.model.ThemeMode
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader
import java.util.Locale

/** Settings screen: General / Spending / Inference / AI Assistant / About. */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onCycleTheme: () -> Unit,
    onSetAppLock: (Boolean) -> Unit,
    onSetDailyBudget: (Double) -> Unit,
    onSetLowBalance: (Double) -> Unit,
    onSetRefillTarget: (Double) -> Unit,
    onSetMaxRefills: (Int) -> Unit,
    onSetMaxEscrow: (Double) -> Unit,
    onSetPreferredMiner: (String) -> Unit,
    onSetCustomRpc: (String) -> Unit,
    onSetInferenceModel: (String) -> Unit,
    onSetInferenceMaxTokens: (Int) -> Unit,
    onSetPromptMode: (String) -> Unit,
    onSetFixedPrompt: (String) -> Unit,
    onSetFreeModeOnly: (Boolean) -> Unit,
    onSetDefaultModel: (String) -> Unit,
    onSetTemperature: (Double) -> Unit,
    onSetAiMaxTokens: (Int) -> Unit,
    onSetMemoryTurns: (Int) -> Unit,
    onSetAutoFailover: (Boolean) -> Unit,
    onSetCollectUsage: (Boolean) -> Unit,
    onAddKey: (String, String) -> Unit,
    onRemoveKey: (String) -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.loading) {
        LoadingState(label = "Loading settings…", modifier = modifier)
        return
    }
    var showAddKey by remember { mutableStateOf(false) }
    // Keyed by showAddKey: the form starts fresh on every open, while the
    // in-progress text survives the form item being recycled off-screen now
    // that it lives inside the list.
    var newKeyLabel by remember(showAddKey) { mutableStateOf("") }
    var newKeySecret by remember(showAddKey) { mutableStateOf("") }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("settings"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.message?.let {
            item {
                InlineBanner(
                    text = it,
                    severity = state.messageSeverity.toBanner(),
                    action = { TextButton(onClick = onConsumeMessage) { Text("OK") } },
                )
            }
        }

        // ---------------- General ----------------
        item { SectionHeader(title = "General") }
        item {
            SettingsCard {
                SettingRow(
                    title = "Theme",
                    subtitle = themeLabel(state.settings.themeMode),
                    onClick = onCycleTheme,
                )
                SwitchRow(title = "App lock", subtitle = "Ask for biometrics on app start", checked = state.settings.appLockEnabled, onChange = onSetAppLock)
            }
        }

        // ---------------- Spending ----------------
        item { SectionHeader(title = "Spending", subtitle = "SpendingGuard limits") }
        item {
            SettingsCard {
                StepperRow(
                    title = "Daily spend budget",
                    value = state.settings.dailySpendBudgetFlop,
                    step = 0.5,
                    format = { UiFormatting.formatFlop(it) },
                    onChange = onSetDailyBudget,
                )
                StepperRow(
                    title = "Low balance threshold",
                    value = state.settings.lowBalanceThresholdFlop,
                    step = 0.5,
                    format = { UiFormatting.formatFlop(it) },
                    onChange = onSetLowBalance,
                )
                StepperRow(
                    title = "Refill target",
                    value = state.settings.refillTargetFlop,
                    step = 0.5,
                    format = { UiFormatting.formatFlop(it) },
                    onChange = onSetRefillTarget,
                )
                IntStepperRow(
                    title = "Max daily refills",
                    value = state.settings.maxDailyRefills,
                    step = 1,
                    onChange = onSetMaxRefills,
                )
                StepperRow(
                    title = "Max session escrow",
                    value = state.settings.maxSessionEscrowFlop,
                    step = 0.5,
                    format = { UiFormatting.formatFlop(it) },
                    onChange = onSetMaxEscrow,
                )
                TextFieldRow(
                    title = "Preferred miner address",
                    placeholder = "auto selection",
                    initial = state.settings.preferredMinerAddress.orEmpty(),
                    onCommit = onSetPreferredMiner,
                )
                TextFieldRow(
                    title = "Custom RPC URL",
                    placeholder = "verified default endpoint",
                    initial = state.settings.customRpcUrl.orEmpty(),
                    onCommit = onSetCustomRpc,
                )
            }
        }

        // ---------------- Inference ----------------
        item { SectionHeader(title = "Inference") }
        item {
            SettingsCard {
                TextFieldRow(
                    title = "Model",
                    placeholder = "cheapest ready miner's model",
                    initial = state.settings.inferenceModel.orEmpty(),
                    onCommit = onSetInferenceModel,
                )
                SliderRow(
                    title = "Max tokens",
                    value = state.settings.inferenceMaxTokens.toFloat(),
                    range = 256f..8192f,
                    steps = 15,
                    label = { it.toInt().toString() },
                    onChange = { onSetInferenceMaxTokens(it.toInt()) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                    Text("Prompt mode", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                    FilterChip(
                        selected = state.settings.inferencePromptMode == "unique",
                        onClick = { onSetPromptMode("unique") },
                        label = { Text("unique") },
                    )
                    FilterChip(
                        selected = state.settings.inferencePromptMode == "fixed",
                        onClick = { onSetPromptMode("fixed") },
                        label = { Text("fixed") },
                    )
                }
                if (state.settings.inferencePromptMode == "fixed") {
                    TextFieldRow(
                        title = "Fixed prompt",
                        placeholder = "the prompt every session uses",
                        initial = state.settings.inferenceFixedPrompt,
                        onCommit = onSetFixedPrompt,
                    )
                }
            }
        }

        // ---------------- AI Assistant ----------------
        item { SectionHeader(title = "AI Assistant", subtitle = "OpenRouter chat settings") }
        item {
            SettingsCard {
                SwitchRow(
                    title = "Free mode only",
                    subtitle = "Never use paid models (both prices must be zero)",
                    checked = state.aiSettings.freeModeOnly,
                    onChange = onSetFreeModeOnly,
                )
                TextFieldRow(
                    title = "Default model",
                    placeholder = "auto (best free model)",
                    initial = state.aiSettings.defaultModelId.orEmpty(),
                    onCommit = onSetDefaultModel,
                )
                SliderRow(
                    title = "Temperature",
                    value = state.aiSettings.temperature.toFloat(),
                    range = 0f..2f,
                    steps = 19,
                    label = { String.format(Locale.US, "%.1f", it) },
                    onChange = { onSetTemperature(it.toDouble()) },
                )
                SliderRow(
                    title = "Max tokens",
                    value = state.aiSettings.maxTokens.toFloat(),
                    range = 64f..4096f,
                    steps = 15,
                    label = { it.toInt().toString() },
                    onChange = { onSetAiMaxTokens(it.toInt()) },
                )
                IntStepperRow(
                    title = "Memory turns",
                    value = state.aiSettings.memoryTurns,
                    step = 1,
                    onChange = onSetMemoryTurns,
                )
                SwitchRow(
                    title = "Auto failover",
                    subtitle = "Rotate to the next key on 401/402/429/5xx",
                    checked = state.aiSettings.autoFailover,
                    onChange = onSetAutoFailover,
                )
                SwitchRow(
                    title = "Collect usage stats",
                    subtitle = "Aggregate request history locally (privacy toggle)",
                    checked = state.aiSettings.collectUsageStats,
                    onChange = onSetCollectUsage,
                )
                state.usage?.let { u ->
                    Text(
                        "Usage: ${u.totalRequests} requests · ${(u.successRate * 100).toInt()}% success · " +
                            "${u.tokensIn + u.tokensOut} tokens",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
        }

        // ---------------- API keys ----------------
        item {
            SectionHeader(
                title = "API keys",
                subtitle = "Encrypted on-device; plaintext never stored",
                trailing = { TextButton(onClick = { showAddKey = true }) { Text("Add") } },
            )
        }
        item {
            SettingsCard {
                if (state.keys.isEmpty()) {
                    Text(
                        "No API keys stored. Add an OpenRouter key (sk-or-…) to enable the assistant.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.keys.forEach { key ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(vertical = 4.dp),
                        ) {
                            Icon(
                                Icons.Default.Key,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(key.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                Text(
                                    "${key.status.name}${if (key.enabled) "" else " · disabled"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { onRemoveKey(key.id) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Remove key",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Inline add-key form: rendered in the flow below the key list while
        // the add flow is active (it previously overlaid the top of the screen).
        if (showAddKey) {
            item {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Add OpenRouter key",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    OutlinedTextField(value = newKeyLabel, onValueChange = { newKeyLabel = it }, singleLine = true, label = { Text("Label") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = newKeySecret, onValueChange = { newKeySecret = it }, singleLine = true, label = { Text("Key (sk-or-…)") }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "The key is validated against OpenRouter, encrypted with the Android Keystore and " +
                            "never stored in plaintext.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                showAddKey = false
                                onAddKey(newKeyLabel, newKeySecret)
                            },
                            enabled = newKeySecret.isNotBlank() && !state.busy,
                        ) { Text("Add key") }
                        TextButton(onClick = { showAddKey = false }) { Text("Cancel") }
                    }
                }
            }
        }

        // ---------------- About ----------------
        item { SectionHeader(title = "About") }
        item {
            SettingsCard {
                Text(
                    "FLOP AutoPilot v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    "One permanent wallet, 18 automated tasks, signed faucet claims and honest local " +
                        "recovery — everything verifiable on-chain.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val floors =
                    TaskId.entries
                        .filter { it.floorSeconds > 60L }
                        .joinToString { "${it.title}: ${formatInterval(it.floorSeconds)}" }
                Text(
                    "Task interval floors (Android/protocol limits): $floors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

// ---------------------------------------------------------------------------
// Rows
// ---------------------------------------------------------------------------

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/**
 * Stepper + free-text value row: the number is directly typeable (commit via
 * Save or keyboard done) or adjustable with ±. Invalid input shows an inline
 * hint and keeps the previous value — never a popup.
 */
@Composable
private fun StepperRow(
    title: String,
    value: Double,
    step: Double,
    format: (Double) -> String,
    onChange: (Double) -> Unit,
) {
    var text by remember(value) { mutableStateOf(format(value).removeSuffix(" FLOP")) }
    var error by remember { mutableStateOf<String?>(null) }

    fun commit() {
        val parsed = text.trim().replace(',', '.').toDoubleOrNull()
        if (parsed == null || parsed < 0) {
            error = "enter a non-negative number"
            text = format(value).removeSuffix(" FLOP")
            return
        }
        error = null
        onChange(parsed)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                error = null
                onChange(value - step)
            }) { Text("−") }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                isError = error != null,
                textStyle = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                trailingIcon = {
                    TextButton(
                        onClick = ::commit,
                        enabled =
                            text
                                .trim()
                                .replace(',', '.')
                                .toDoubleOrNull()
                                ?.let { it != value } != false,
                    ) { Text("Save") }
                },
                supportingText = error?.let { { Text(it, style = MaterialTheme.typography.labelSmall) } },
            )
            TextButton(onClick = {
                error = null
                onChange(value + step)
            }) { Text("+") }
        }
    }
}

/** Integer variant of [StepperRow] — same editable, popup-free behaviour. */
@Composable
private fun IntStepperRow(
    title: String,
    value: Int,
    step: Int,
    onChange: (Int) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun commit() {
        val parsed = text.trim().toIntOrNull()
        if (parsed == null || parsed < 0) {
            error = "enter a non-negative whole number"
            text = value.toString()
            return
        }
        error = null
        onChange(parsed)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                error = null
                onChange(value - step)
            }) { Text("−") }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                isError = error != null,
                textStyle = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                trailingIcon = {
                    TextButton(onClick = ::commit, enabled = text.trim().toIntOrNull()?.let { it != value } != false) {
                        Text("Save")
                    }
                },
                supportingText = error?.let { { Text(it, style = MaterialTheme.typography.labelSmall) } },
            )
            TextButton(onClick = {
                error = null
                onChange(value + step)
            }) { Text("+") }
        }
    }
}

@Composable
private fun SliderRow(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: (Float) -> String,
    onChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Text(
                label(value),
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
        )
    }
}

@Composable
private fun TextFieldRow(
    title: String,
    placeholder: String,
    initial: String,
    onCommit: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text(placeholder) },
            trailingIcon = {
                TextButton(onClick = { onCommit(text) }, enabled = text != initial) { Text("Save") }
            },
        )
    }
}

private fun themeLabel(mode: ThemeMode): String =
    when (mode) {
        ThemeMode.System -> "Follow system (tap: Light)"
        ThemeMode.Light -> "Light (tap: Dark)"
        ThemeMode.Dark -> "Dark (tap: System)"
    }

private fun UiSeverity.toBanner(): BannerSeverity =
    when (this) {
        UiSeverity.Success -> BannerSeverity.Success
        UiSeverity.Info -> BannerSeverity.Info
        UiSeverity.Warning -> BannerSeverity.Warning
        UiSeverity.Error -> BannerSeverity.Error
    }
