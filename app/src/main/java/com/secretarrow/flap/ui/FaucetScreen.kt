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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.secretarrow.flap.core.data.model.ClaimOutcomeKind
import com.secretarrow.flap.core.data.model.ClaimRecord
import com.secretarrow.flap.core.designsystem.AddressChip
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.ErrorState
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader
import com.secretarrow.flap.core.designsystem.StatCard
import kotlinx.coroutines.delay

/** Faucet screen: status snapshot, eligibility, claim, history. */
@Composable
fun FaucetScreen(
    state: FaucetUiState,
    onRefresh: () -> Unit,
    onClaim: () -> Unit,
    onConsumeFeedback: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.loading) {
        LoadingState(label = "Loading faucet…", modifier = modifier)
        return
    }
    state.error?.let {
        ErrorState(message = it, modifier = modifier, onRetry = onRefresh)
        return
    }

    // AUTO-REFRESH: while the screen is visible, re-run the exact same refresh
    // path as the manual button every 30 s (fresh right on resume, then on a
    // 30 s cadence). repeatOnLifecycle cancels the loop when the app is
    // paused/stopped; LaunchedEffect cancels it when the screen leaves —
    // nothing ticks in the background. The "snapshot Xs ago" caption below
    // stays the freshness cue.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            onRefresh()
            while (true) {
                delay(FAUCET_AUTO_REFRESH_MS)
                onRefresh()
            }
        }
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("faucet"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        state.feedback?.let { fb ->
            item {
                InlineBanner(
                    text = fb.text,
                    severity = fb.kind.toSeverity(),
                    action = { TextButton(onClick = onConsumeFeedback) { Text("OK") } },
                )
            }
        }

        item {
            SectionHeader(
                title = "Faucet status",
                subtitle = "From faucet.flop.network/limits",
                trailing = {
                    if (state.refreshing) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = onRefresh) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh status", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
            )
            StatusCard(state)
        }

        item {
            SectionHeader(title = "Your claim", subtitle = "Signed agent claim — no captcha pool")
            EligibilityCard(state, onClaim)
        }

        item { SectionHeader(title = "Claim history", subtitle = "Full audit trail, newest first") }
        if (state.history.isEmpty()) {
            item { EmptyState(title = "No claims yet", body = "Your faucet claim attempts will appear here with their outcomes.") }
        } else {
            items(state.history.size) { index ->
                ClaimRow(state.history[index])
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

@Composable
private fun StatusCard(state: FaucetUiState) {
    val s = state.status
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (s == null) {
            Text(
                "No snapshot yet — tap refresh to fetch the live limits.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val extra = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current
            Spacer(
                Modifier
                    .size(10.dp)
                    .background(
                        when {
                            s.funded && s.status == "running" -> MaterialTheme.colorScheme.tertiary
                            else -> extra.warning
                        },
                        CircleShape,
                    ),
            )
            Text(
                "${s.status.replaceFirstChar { it.uppercase() }} · ${if (s.funded) "funded" else "low on funds"}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            StatCard(
                label = "Grant",
                value = UiFormatting.formatFlop(s.grantFlop.toDouble()).removeSuffix(" FLOP"),
                icon = Icons.Default.AccountBalance,
                modifier = Modifier.weight(1f),
            )
            StatCard(
                label = "Daily cap left",
                value = UiFormatting.formatFlop(s.dailyCapRemainingFlop.toDouble()).removeSuffix(" FLOP"),
                supporting = "of ${s.dailyCapLimitFlop}",
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            StatCard(
                label = "Cooldown",
                value = formatCooldown(s.cooldownSeconds),
                supporting = "between grants",
                modifier = Modifier.weight(1f),
            )
            StatCard(
                label = "Queue",
                value = s.queueWaiting?.toString() ?: "n/a",
                supporting = if (s.queueAccepting == false) "not accepting" else "async claims",
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            "snapshot ${UiFormatting.formatAge(s.asOfEpochMs, System.currentTimeMillis())}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EligibilityCard(
    state: FaucetUiState,
    onClaim: () -> Unit,
) {
    val wallet = state.wallet
    val e = state.eligibility
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (wallet == null) {
            Text(
                "No wallet — create one first (Wallet tab).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Claiming for", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            AddressChip(address = wallet.address, onCopy = { })
        }
        if (e == null) {
            Text(
                "Eligibility not computed yet — refresh status.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            InlineBanner(
                text =
                    if (e.eligible) {
                        "Eligible now — expected tier: ${e.expectedKind}."
                    } else {
                        "Not eligible: ${e.reason}" +
                            (
                                e.nextEligibleAtEpochMs?.let {
                                    " (${UiFormatting.formatCountdown(it, System.currentTimeMillis())})"
                                } ?: ""
                            )
                    },
                severity = if (e.eligible) BannerSeverity.Success else BannerSeverity.Info,
            )
            e.ipGrantsUsedToday?.let { used ->
                Text(
                    "IP grants today: $used / ${e.ipGrantsPerDay ?: "?"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            e.poolRemainingFlop?.let { remaining ->
                Text(
                    "Pool remaining: ${UiFormatting.formatFlop(remaining.toDouble())}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (state.claiming) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("Signing & submitting claim…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            FlButton(
                text = if (e?.eligible == true) "Claim now" else "Try claim",
                onClick = onClaim,
                enabled = wallet.balance != null || true, // claimable even before first balance fetch
            )
        }
    }
}

@Composable
private fun ClaimRow(record: ClaimRecord) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KindBadge(record.kind)
            Text(
                record.amountFlop?.let { UiFormatting.formatFlop(it.toDouble()) } ?: "—",
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                UiFormatting.formatAge(record.requestedAtEpochMs, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        record.txHash?.let { hash ->
            Text(
                UiFormatting.shortenHash(hash),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.primary,
            )
        }
        (record.message ?: record.reason)?.let { detail ->
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Full detail, wrapped — claim refusals and receipts must be
                // readable in full, never truncated.
            )
        }
        if (record.reconciled) {
            Text(
                "reconciled",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
    }
}

@Composable
private fun KindBadge(kind: ClaimOutcomeKind) {
    val (bg, fg) =
        when (kind) {
            ClaimOutcomeKind.Granted -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.tertiary
            ClaimOutcomeKind.Refused -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
            ClaimOutcomeKind.RequiresWeb ->
                com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.let {
                    it.warningContainer to it.onWarningContainer
                }
            ClaimOutcomeKind.Unknown -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.secondary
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

private fun ClaimOutcomeKind.toSeverity(): BannerSeverity =
    when (this) {
        ClaimOutcomeKind.Granted -> BannerSeverity.Success
        ClaimOutcomeKind.Refused -> BannerSeverity.Error
        ClaimOutcomeKind.RequiresWeb -> BannerSeverity.Warning
        ClaimOutcomeKind.Unknown -> BannerSeverity.Info
    }

private fun formatCooldown(seconds: Long): String = formatInterval(seconds)

/** Auto-refresh cadence while the Faucet screen is visible. */
private const val FAUCET_AUTO_REFRESH_MS = 30_000L
