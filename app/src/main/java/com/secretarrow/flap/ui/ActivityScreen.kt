package com.secretarrow.flap.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.core.data.db.TransactionEntity
import com.secretarrow.flap.core.data.db.VoucherEntity
import com.secretarrow.flap.core.designsystem.CopyableMono
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.StatCard

/** Activity screen: Transactions / Vouchers / Log tabs. */
@Composable
fun ActivityScreen(
    state: ActivityUiState,
    onTab: (ActivityTab) -> Unit,
    onLogFilter: (UiFormatting.LogLevel?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.loading) {
        LoadingState(label = "Loading activity…", modifier = modifier)
        return
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("activity"),
    ) {
        TabRow(selectedTabIndex = state.tab.ordinal) {
            Tab(
                selected = state.tab == ActivityTab.TRANSACTIONS,
                onClick = { onTab(ActivityTab.TRANSACTIONS) },
                text = { Text("Transactions") },
            )
            Tab(
                selected = state.tab == ActivityTab.VOUCHERS,
                onClick = { onTab(ActivityTab.VOUCHERS) },
                text = { Text("Vouchers") },
            )
            Tab(
                selected = state.tab == ActivityTab.LOG,
                onClick = { onTab(ActivityTab.LOG) },
                text = { Text("Log") },
            )
        }
        when (state.tab) {
            ActivityTab.TRANSACTIONS -> TransactionList(state.transactions)
            ActivityTab.VOUCHERS -> VoucherList(state)
            ActivityTab.LOG -> LogList(state, onLogFilter)
        }
    }
}

// ---------------------------------------------------------------------------
// Transactions
// ---------------------------------------------------------------------------

@Composable
private fun TransactionList(txs: List<TransactionEntity>) {
    if (txs.isEmpty()) {
        EmptyState(
            title = "No transactions yet",
            body = "Faucet grants, inference escrow and settlement payments will appear here.",
        )
        return
    }
    LazyColumn(
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(txs.size) { index -> TransactionRow(txs[index]) }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

@Composable
private fun TransactionRow(tx: TransactionEntity) {
    val inbound = tx.direction == "INBOUND"
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (inbound) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward,
            contentDescription = if (inbound) "Inbound" else "Outbound",
            tint = if (inbound) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tx.kind
                        .lowercase()
                        .replace('_', ' ')
                        .replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                ChainBadge(tx.chainStatus)
            }
            tx.counterparty?.let { cp ->
                CopyableMono(
                    label = "↳ ${UiFormatting.shortenAddress(cp)}",
                    fullValue = cp,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            tx.txHash?.let { hash ->
                CopyableMono(
                    label = UiFormatting.shortenHash(hash),
                    fullValue = hash,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                (if (inbound) "+" else "−") + UiFormatting.formatFlop(tx.amountFlop).removeSuffix(" FLOP"),
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                color = if (inbound) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                UiFormatting.formatAge(tx.submittedAtEpochMs, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChainBadge(status: String?) {
    if (status == null) return
    val finalized = status.equals("Finalized", ignoreCase = true)
    val (bg, fg) =
        if (finalized) {
            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.tertiary
        } else {
            com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current
                .let { it.warningContainer to it.onWarningContainer }
        }
    Text(
        status,
        style = MaterialTheme.typography.labelSmall,
        color = fg,
        modifier =
            Modifier
                .background(bg, RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

// ---------------------------------------------------------------------------
// Vouchers
// ---------------------------------------------------------------------------

@Composable
private fun VoucherList(state: ActivityUiState) {
    LazyColumn(
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard(
                    label = "Confirmed",
                    value = UiFormatting.formatFlop(state.confirmedVouchersFlop),
                    icon = Icons.Default.Receipt,
                    supporting = "settled on-chain",
                    modifier = Modifier.weight(1f),
                )
                StatCard(
                    label = "Unconfirmed",
                    value = UiFormatting.formatFlop(state.unconfirmedVouchersFlop),
                    icon = Icons.Default.Receipt,
                    supporting = "pending / estimated",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (state.vouchers.isEmpty()) {
            item {
                EmptyState(
                    title = "No vouchers yet",
                    body = "Inference settlement vouchers sync here from the FlopMesh indexer.",
                )
            }
        } else {
            items(state.vouchers.size) { index -> VoucherRow(state.vouchers[index]) }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

@Composable
private fun VoucherRow(v: VoucherEntity) {
    val confirmed = v.status == "CONFIRMED"
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(
            Modifier
                .size(10.dp)
                .background(
                    if (confirmed) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outline,
                    CircleShape,
                ),
        )
        Column(Modifier.weight(1f)) {
            CopyableMono(
                label = UiFormatting.shortenAddress(v.address),
                fullValue = v.address,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                v.status + (v.sessionId?.let { " · session #$it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                UiFormatting.formatFlop(v.amountFlop),
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                color = if (confirmed) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                UiFormatting.formatAge(v.seenAtEpochMs, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Log
// ---------------------------------------------------------------------------

@Composable
private fun LogList(
    state: ActivityUiState,
    onLogFilter: (UiFormatting.LogLevel?) -> Unit,
) {
    Column {
        // Horizontally scrollable so the ERROR chip is reachable on narrow screens.
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = state.logFilter == null,
                onClick = { onLogFilter(null) },
                label = { Text("ALL") },
            )
            UiFormatting.LogLevel.entries.forEach { level ->
                FilterChip(
                    selected = state.logFilter == level,
                    onClick = { onLogFilter(level) },
                    label = { Text(level.name) },
                )
            }
        }
        if (state.log.isEmpty()) {
            EmptyState(
                title = "No log entries",
                body =
                    if (state.logFilter == null) {
                        "Automation events will appear here."
                    } else {
                        "No ${state.logFilter!!.name} entries in the recent history."
                    },
            )
        } else {
            LazyColumn(
                contentPadding =
                    androidx.compose.foundation.layout
                        .PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.log.size) { index ->
                    val entry = state.log[index]
                    LogRow(
                        level = entry.level,
                        title = entry.taskId ?: "app",
                        body = entry.message,
                        atEpochMs = entry.atEpochMs,
                    )
                }
                item { Spacer(Modifier.height(72.dp)) }
            }
        }
    }
}
