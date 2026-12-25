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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader
import com.secretarrow.flap.engine.RecoveryCenter

/** Recovery Center: pending items + on-demand recovery runs. */
@Composable
fun RecoveryScreen(
    state: RecoveryUiState,
    onRefresh: () -> Unit,
    onRunRecovery: () -> Unit,
    onConsumeError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Refresh the pending list on every screen entry.
    LaunchedEffect(Unit) { onRefresh() }

    if (state.loading) {
        LoadingState(label = "Loading recovery items…", modifier = modifier)
        return
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("recovery"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            SectionHeader(
                title = "Recovery Center",
                subtitle = "Ambiguous claims, stuck sessions, unfinalized grants",
            )
        }
        state.error?.let {
            item {
                InlineBanner(
                    text = it,
                    severity = BannerSeverity.Error,
                    action = { TextButton(onClick = onConsumeError) { Text("OK") } },
                )
            }
        }
        state.lastRecovery?.let { outcome ->
            item {
                InlineBanner(
                    text = describeOutcome(outcome),
                    severity = outcomeSeverity(outcome),
                )
            }
        }
        item {
            if (state.running) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        androidx.compose.ui.Modifier
                            .height(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Text("Running recovery pass…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                FlButton(text = "Run recovery now", onClick = onRunRecovery, enabled = state.items.isNotEmpty())
            }
        }
        if (state.items.isEmpty()) {
            item {
                EmptyState(
                    title = "Nothing to recover",
                    body = "No ambiguous claims, stuck sessions or unfinalized grants right now.",
                )
            }
        } else {
            items(state.items.size) { index ->
                RecoveryItemRow(state.items[index])
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

@Composable
private fun RecoveryItemRow(item: RecoveryCenter.RecoveryItem) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KindBadge(item.kind)
            Text(
                "#${item.id}",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Long mono ids take their own weighted column and wrap, so
                // the age stays end-aligned instead of being pushed off.
                modifier = Modifier.weight(1f),
            )
            Text(item.status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(
                UiFormatting.formatAge(System.currentTimeMillis() - item.ageMs, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            item.summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun KindBadge(kind: RecoveryCenter.RecoveryKind) {
    val (bg, fg) =
        when (kind) {
            RecoveryCenter.RecoveryKind.PENDING_CLAIM -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.secondary
            RecoveryCenter.RecoveryKind.STUCK_SESSION ->
                com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current
                    .let { it.warningContainer to it.onWarningContainer }
            RecoveryCenter.RecoveryKind.UNFINALIZED_GRANT -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) to MaterialTheme.colorScheme.primary
        }
    Text(
        kind.name,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier =
            Modifier
                .background(bg, RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

private fun describeOutcome(outcome: TaskOutcome): String =
    when (outcome) {
        is TaskOutcome.Ok -> "Recovery finished: ${outcome.message}"
        is TaskOutcome.Error -> "Recovery error: ${outcome.message}${if (outcome.terminal) " (terminal)" else ""}"
        is TaskOutcome.Skipped -> "Recovery skipped: ${outcome.reason}"
    }

private fun outcomeSeverity(outcome: TaskOutcome): BannerSeverity =
    when (outcome) {
        is TaskOutcome.Ok -> BannerSeverity.Success
        is TaskOutcome.Error -> BannerSeverity.Error
        is TaskOutcome.Skipped -> BannerSeverity.Info
    }
