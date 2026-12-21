package com.secretarrow.flap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.FlOutlinedButton
import com.secretarrow.flap.core.designsystem.FlTextButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader

/**
 * Automation Settings Center: master switch + the 18 tasks grouped by
 * category, each with enable/pause, an EDITABLE interval (type "10s", "5m",
 * "2h", "7d" — or use the ± stepper), next-run countdown, last result,
 * failures badge and Run now. No snackbars, no popups: every confirmation and
 * every message is inline, persistent and one tap to act on.
 */
@Composable
fun TasksScreen(
    state: TasksUiState,
    onSetMasterEnabled: (Boolean) -> Unit,
    onSetEnabled: (TaskId, Boolean) -> Unit,
    onSetPaused: (TaskId, Boolean) -> Unit,
    onSetInterval: (TaskId, Long) -> Unit,
    onResumeAutoPaused: (TaskId) -> Unit,
    onRunNow: (TaskId) -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var masterOffArmed by remember { mutableStateOf(false) }

    if (state.loading) {
        LoadingState(label = "Loading tasks…", modifier = modifier)
        return
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("tasks"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(contentType = "master") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader(
                    title = "Master switch",
                    subtitle = "Turns every automated task on or off",
                    trailing = {
                        Switch(
                            checked = state.masterEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    masterOffArmed = false
                                    onSetMasterEnabled(true)
                                } else {
                                    masterOffArmed = true
                                }
                            },
                        )
                    },
                )
                if (masterOffArmed) {
                    InlineConfirmStrip(
                        message = "Turning off stops every automated task until you switch it back on.",
                        confirmLabel = "Turn off",
                        onConfirm = {
                            masterOffArmed = false
                            onSetMasterEnabled(false)
                        },
                        onDismiss = { masterOffArmed = false },
                    )
                }
            }
        }
        item {
            state.lastRunMessage?.let { text ->
                InlineBanner(
                    text = text,
                    severity = BannerSeverity.Info,
                    action = { TextButton(onClick = onConsumeMessage) { Text("OK") } },
                )
            } ?: Spacer(Modifier.height(0.dp))
        }
        if (state.sections.isEmpty()) {
            item { EmptyState(title = "No tasks", body = "The task registry is empty.") }
        }
        state.sections.forEach { section ->
            item(key = "header-${section.category}", contentType = "header") {
                SectionHeader(title = section.title, subtitle = "${section.rows.size} task(s)")
            }
            items(
                count = section.rows.size,
                key = { "${section.category}-${section.rows[it].taskId}" },
                contentType = { "task" },
            ) { index ->
                TaskCard(
                    row = section.rows[index],
                    running = state.runningTaskId == section.rows[index].taskId,
                    onSetEnabled = onSetEnabled,
                    onSetPaused = onSetPaused,
                    onSetInterval = onSetInterval,
                    onResumeAutoPaused = onResumeAutoPaused,
                    onRunNow = onRunNow,
                )
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

/** One task card. */
@Composable
private fun TaskCard(
    row: TaskRow,
    running: Boolean,
    onSetEnabled: (TaskId, Boolean) -> Unit,
    onSetPaused: (TaskId, Boolean) -> Unit,
    onSetInterval: (TaskId, Long) -> Unit,
    onResumeAutoPaused: (TaskId) -> Unit,
    onRunNow: (TaskId) -> Unit,
) {
    val task = row.taskId
    val config = row.config
    val runtime = row.runtime
    val extra = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(18.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Title + enable switch
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                task.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (task.spending) {
                Icon(
                    Icons.Default.Shield,
                    contentDescription = "Can spend funds",
                    tint = extra.warning,
                    modifier = Modifier.size(16.dp),
                )
            }
            Switch(
                checked = config.enabled,
                onCheckedChange = { onSetEnabled(task, it) },
            )
        }

        // Badges: paused / auto-paused / failures
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (runtime?.autoPaused == true) {
                Badge(text = "AUTO-PAUSED", bg = MaterialTheme.colorScheme.errorContainer, fg = MaterialTheme.colorScheme.onErrorContainer)
                FlTextButton(text = "Resume", onClick = { onResumeAutoPaused(task) })
            } else if (config.paused) {
                Badge(text = "PAUSED", bg = extra.warningContainer, fg = extra.onWarningContainer)
                FlTextButton(text = "Unpause", onClick = { onSetPaused(task, false) })
            }
            val failures = runtime?.consecutiveFailures ?: 0
            if (failures > 0) {
                Badge(
                    text = "$failures failure${if (failures > 1) "s" else ""}",
                    bg = extra.warningContainer,
                    fg = extra.onWarningContainer,
                )
            }
            if (runtime?.running == true) {
                Badge(text = "RUNNING", bg = MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f), fg = MaterialTheme.colorScheme.secondary)
            }
        }

        // Interval stepper
        IntervalEditor(
            taskId = task,
            intervalSeconds = config.intervalSeconds,
            floorSeconds = task.floorSeconds,
            clamped = config.clamped,
            onSetInterval = onSetInterval,
        )

        // Next run countdown
        runtime?.nextRunAtEpochMs?.let { next ->
            InfoLine(label = "Next run", value = UiFormatting.formatCountdown(next, System.currentTimeMillis()))
        }

        // Last result badge
        runtime?.lastResult?.let { result ->
            val ok = runtime.lastResultOk
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Last result",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (ok) {
                    true -> Badge(text = "OK", bg = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f), fg = MaterialTheme.colorScheme.tertiary)
                    false -> Badge(text = "ERROR", bg = MaterialTheme.colorScheme.errorContainer, fg = MaterialTheme.colorScheme.onErrorContainer)
                    null -> Badge(text = "SKIPPED", bg = MaterialTheme.colorScheme.surfaceVariant, fg = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    result,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // Full content, wrapped: skip reasons and outcomes must be
                    // readable in full — never truncated.
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Run now
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (running) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(
                    "Running ${task.title}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FlOutlinedButton(text = "Run now", onClick = { onRunNow(task) }, enabled = config.enabled)
            }
        }
    }
}

/**
 * Stepper + FREE-TEXT interval editor: the value is directly typeable in the
 * compact form the app displays ("90", "90s", "5m", "2h", "7d") — commit with
 * the Save button or the keyboard done action. Invalid or sub-floor input is
 * corrected inline (never a popup): invalid shows an error hint and keeps the
 * previous value; sub-floor clamps to the task floor with a notice.
 */
@Composable
private fun IntervalEditor(
    taskId: TaskId,
    intervalSeconds: Long,
    floorSeconds: Long,
    clamped: Boolean,
    onSetInterval: (TaskId, Long) -> Unit,
) {
    val step = if (intervalSeconds >= 3_600L) 900L else 60L
    var text by remember(intervalSeconds) { mutableStateOf(formatInterval(intervalSeconds)) }
    var error by remember { mutableStateOf<String?>(null) }

    fun commit(raw: String) {
        val parsed = parseIntervalInput(raw)
        if (parsed == null) {
            error = "use a number with optional s/m/h/d — e.g. 45s, 10m, 2h"
            text = formatInterval(intervalSeconds)
            return
        }
        val effective = parsed.coerceAtLeast(floorSeconds)
        error = null
        text = formatInterval(effective)
        if (effective != intervalSeconds) onSetInterval(taskId, effective)
    }

    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Every",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlTextButton(text = "−", onClick = {
                error = null
                onSetInterval(taskId, (intervalSeconds - step).coerceAtLeast(floorSeconds))
            })
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.width(96.dp),
                singleLine = true,
                isError = error != null,
                textStyle = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                trailingIcon = {
                    TextButton(onClick = { commit(text) }, enabled = parseIntervalInput(text)?.coerceAtLeast(floorSeconds) != intervalSeconds) {
                        Text("Save")
                    }
                },
                supportingText = error?.let { { Text(it, style = MaterialTheme.typography.labelSmall) } },
            )
            FlTextButton(text = "+", onClick = {
                error = null
                onSetInterval(taskId, intervalSeconds + step)
            })
            if (clamped || floorSeconds > 60L) {
                Text(
                    "floor ${formatInterval(floorSeconds)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning,
                )
            }
        }
    }
}

/**
 * Parses a user-typed interval: a plain number is seconds; "s"/"m"/"h"/"d"
 * suffixes scale it ("90" = 90 s, "5m" = 300 s, "2h" = 7 200 s, "7d" = a week).
 * Null when the input is not a positive integer with an optional unit.
 */
internal fun parseIntervalInput(raw: String): Long? {
    val trimmed = raw.trim().lowercase()
    if (trimmed.isEmpty()) return null
    val unit = trimmed.lastOrNull()?.takeIf { !it.isDigit() } ?: 's'
    val number = trimmed.removeSuffix(unit.toString()).trim()
    val value = number.toLongOrNull()?.takeIf { it > 0 } ?: return null
    return when (unit) {
        's' -> value
        'm' -> value * 60L
        'h' -> value * 3_600L
        'd' -> value * 86_400L
        else -> null
    }
}

/** Inline two-tap confirmation strip — replaces every confirm popup in the app. */
@Composable
internal fun InlineConfirmStrip(
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    RoundedCornerShape(12.dp),
                ).border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onConfirm) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    }
}

/** "30m", "6h", "7d" — compact interval rendering. */
internal fun formatInterval(seconds: Long): String {
    if (seconds < 60L) return "${seconds}s"
    if (seconds < 3_600L) {
        val minutes = seconds / 60L
        return if (seconds % 60L == 0L) "${minutes}m" else "${seconds}s"
    }
    if (seconds < 86_400L) {
        val hours = seconds / 3_600L
        return if (seconds % 3_600L == 0L) "${hours}h" else "${seconds / 60L}m"
    }
    val days = seconds / 86_400L
    return if (seconds % 86_400L == 0L) "${days}d" else "${seconds / 3_600L}h"
}

@Composable
private fun Badge(
    text: String,
    bg: androidx.compose.ui.graphics.Color,
    fg: androidx.compose.ui.graphics.Color,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier =
            Modifier
                .background(bg, RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun InfoLine(
    label: String,
    value: String,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
