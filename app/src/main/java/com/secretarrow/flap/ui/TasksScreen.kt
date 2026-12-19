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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.FlOutlinedButton
import com.secretarrow.flap.core.designsystem.FlTextButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader

/**
 * Automation Settings Center: master switch + the 18 tasks grouped by
 * category, each with enable/pause, interval stepper (floor-clamped),
 * next-run countdown, last result, failures badge and Run now.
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
    var masterConfirmOff by remember { mutableStateOf(false) }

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
            androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionHeader(
                title = "Master switch",
                subtitle = "Turns every automated task on or off",
                trailing = {
                    Switch(
                        checked = state.masterEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled) onSetMasterEnabled(true) else masterConfirmOff = true
                        },
                    )
                },
            )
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
            item(key = "header-${section.category}") {
                SectionHeader(title = section.title, subtitle = "${section.rows.size} task(s)")
            }
            items(section.rows.size, key = { "${section.category}-${section.rows[it].taskId}" }) { index ->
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

    if (masterConfirmOff) {
        AlertDialog(
            onDismissRequest = { masterConfirmOff = false },
            title = { Text("Turn automation off?") },
            text = { Text("No automated task will run. You can re-enable anytime.") },
            confirmButton = {
                TextButton(onClick = { masterConfirmOff = false; onSetMasterEnabled(false) }) { Text("Turn off") }
            },
            dismissButton = { TextButton(onClick = { masterConfirmOff = false }) { Text("Cancel") } },
        )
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
                    maxLines = 2,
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

/** Stepper with floor/7-day clamp; steps 1 min below 1 h, 15 min above. */
@Composable
private fun IntervalEditor(
    taskId: TaskId,
    intervalSeconds: Long,
    floorSeconds: Long,
    clamped: Boolean,
    onSetInterval: (TaskId, Long) -> Unit,
) {
    val step = if (intervalSeconds >= 3_600L) 900L else 60L
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Every",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlTextButton(text = "−", onClick = { onSetInterval(taskId, intervalSeconds - step) })
        Text(
            formatInterval(intervalSeconds),
            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
        )
        FlTextButton(text = "+", onClick = { onSetInterval(taskId, intervalSeconds + step) })
        if (clamped) {
            Text(
                "floor ${formatInterval(floorSeconds)}",
                style = MaterialTheme.typography.labelSmall,
                color = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning,
            )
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
