package com.secretarrow.flap.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.secretarrow.flap.automation.model.EndpointHealth
import com.secretarrow.flap.automation.model.NetworkHealth
import com.secretarrow.flap.core.designsystem.AddressChip
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.EmptyState
import com.secretarrow.flap.core.designsystem.ErrorState
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.FlOutlinedButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.SectionHeader
import com.secretarrow.flap.core.designsystem.StatCard
import com.secretarrow.flap.core.util.copyToClipboard
import com.secretarrow.flap.service.AutopilotService
import java.text.SimpleDateFormat
import java.util.Date
import kotlinx.coroutines.delay

/** Home screen: service state, wallet summary, network, stats, activity. */
@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onRefreshBalance: () -> Unit,
    onConsumeMessage: () -> Unit,
    onOpenRecovery: () -> Unit,
    onOpenFaucet: () -> Unit,
    onActiveChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // Lifecycle-driven visibility: keeps the ViewModel's auto-refresh loop
    // idle while the app is backgrounded (must run before any early return).
    ActiveLifecycleEffect(onActiveChanged)

    if (state.loading) {
        LoadingState(label = "Loading dashboard…", modifier = modifier)
        return
    }
    state.error?.let { message ->
        ErrorState(message = message, modifier = modifier, onRetry = { /* flows re-emit */ })
        return
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("dashboard"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        state.message?.let { text ->
            item {
                InlineBanner(
                    text = text,
                    severity = BannerSeverity.Info,
                    action = { TextButton(onClick = onConsumeMessage) { Text("OK") } },
                )
            }
        }

        item { ServiceCard(state, onStart, onPause, onResume, onStop) }

        if (!state.batteryExempt) {
            item { KeepAliveCard(onDisableOptimization = { requestBatteryExemption(context) }) }
        }

        item {
            SectionHeader(title = "Wallet", subtitle = "The one permanent automation wallet")
            WalletCard(state, onRefreshBalance, onCopy = { copyToClipboard(context, it) })
        }

        item {
            SectionHeader(title = "Network")
            NetworkStrip(state.network)
        }

        item {
            SectionHeader(
                title = "Miner pool",
                subtitle = "${state.minerPool.size} usable ${if (state.minerPool.size == 1) "miner" else "miners"} — live from flopmesh",
            )
            MinerPoolCard(state.minerPool, onCopy = { copyToClipboard(context, it) })
        }

        item {
            // Ticking wall clock so the caption advances with time ("Updated 12s ago").
            val nowEpochMs = rememberNowEpochMs()
            SectionHeader(
                title = "Last 24 hours",
                subtitle =
                    state.lastStatsRefreshEpochMs
                        .takeIf { it > 0L }
                        ?.let { "Updated ${formatStatsAge(it, nowEpochMs)}" },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard(
                    label = "Faucet claims",
                    value = state.stats.claims24h.toString(),
                    icon = Icons.Default.AccountBalance,
                    modifier = Modifier.weight(1f),
                )
                StatCard(
                    label = "Active sessions",
                    value = state.stats.activeSessions.toString(),
                    icon = Icons.Default.Bolt,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard(
                    label = "Vouchers confirmed",
                    value = UiFormatting.formatFlop(state.stats.confirmedVouchersFlop),
                    icon = Icons.Default.ConfirmationNumber,
                    supporting = "on-chain total",
                    modifier = Modifier.weight(1f),
                )
                StatCard(
                    label = "Recovery pending",
                    value = state.pendingRecovery.toString(),
                    icon = Icons.Default.WarningAmber,
                    supporting = if (state.pendingRecovery > 0) "tap Wallet tab to review" else "all clear",
                    modifier = Modifier.weight(1f),
                )
            }
        }

        item {
            SectionHeader(
                title = "Recent activity",
                subtitle = "Latest automation events",
                trailing = { FlTextLink("Faucet", onClick = onOpenFaucet) },
            )
        }
        if (state.recentLog.isEmpty()) {
            item {
                EmptyState(
                    title = "No automation activity yet",
                    body = "Start automation or run a task manually — results land here.",
                )
            }
        } else {
            items(state.recentLog.size) { index ->
                val row = state.recentLog[index]
                LogRow(level = row.level, title = row.taskId ?: "automation", body = row.message, atEpochMs = row.atEpochMs)
            }
        }
        if (state.pendingRecovery > 0) {
            item {
                InlineBanner(
                    text = "${state.pendingRecovery} item(s) await recovery — run the Recovery Center.",
                    severity = BannerSeverity.Warning,
                    action = { TextButton(onClick = onOpenRecovery) { Text("Open") } },
                )
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

/**
 * Feeds the screen's visibility into [onActiveChanged]: ON_RESUME → true,
 * ON_PAUSE/ON_STOP → false, false again on disposal (leaving the screen), and
 * a synchronous initial value from the current lifecycle state. The Dashboard
 * passes it into the ViewModel so its auto-refresh loop can idle while the
 * app is backgrounded.
 */
@Composable
private fun ActiveLifecycleEffect(onActiveChanged: (Boolean) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> onActiveChanged(true)
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> onActiveChanged(false)
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onActiveChanged(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        onDispose {
            onActiveChanged(false)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
}

/** Wall clock that ticks once a second while composed, so the stats caption
 *  ("Updated 12s ago") advances with time instead of freezing. */
@Composable
private fun rememberNowEpochMs(): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

/** Second-granular age for the stats caption: "12s ago", then "5m ago". */
private fun formatStatsAge(
    epochMs: Long,
    nowMs: Long,
): String {
    val seconds = (nowMs - epochMs).coerceAtLeast(0L) / 1_000L
    return if (seconds < 60L) "${seconds}s ago" else UiFormatting.formatAge(epochMs, nowMs)
}

/**
 * Service state card with start/pause/resume/stop. Stop is a TWO-TAP INLINE
 * confirmation (no popup): the first tap arms a red strip explaining exactly
 * what stops; the second tap confirms. Everything stays visible in place.
 */
@Composable
private fun ServiceCard(
    state: DashboardUiState,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    val running = state.serviceState == AutopilotService.State.RUNNING
    val paused = state.serviceState == AutopilotService.State.PAUSED
    val warningColor = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning
    var stopArmed by remember { mutableStateOf(false) }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier =
                    Modifier
                        .size(12.dp)
                        .background(
                            when {
                                running -> MaterialTheme.colorScheme.tertiary
                                paused -> warningColor
                                else -> MaterialTheme.colorScheme.error
                            },
                            CircleShape,
                        ),
            )
            Text(
                text =
                    when {
                        running -> "Automation running"
                        paused -> "Automation paused"
                        else -> "Automation stopped"
                    },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            if (!running && !paused) {
                FlButton(text = "Start", onClick = onStart)
            } else if (running) {
                FlOutlinedButton(text = "Pause", onClick = onPause)
            } else {
                FlButton(text = "Resume", onClick = onResume)
            }
        }
        if (running && state.pulse.lastTickAtEpochMs > 0) {
            val locale = androidx.compose.ui.platform.LocalLocale.current.platformLocale
            val at = SimpleDateFormat("HH:mm:ss", locale).format(Date(state.pulse.lastTickAtEpochMs))
            Text(
                text =
                    "Live — last scheduler pass $at • ${state.pulse.tickCount} passes" +
                        if (state.pulse.firedCount > 0) " • ${state.pulse.firedCount} task(s) fired" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (running && !state.batteryExempt) {
            InlineBanner(
                text = "Battery optimization may kill the service overnight — disable it below for true 24/7 realtime.",
                severity = BannerSeverity.Warning,
            )
        }
        if (running || paused) {
            FlOutlinedButton(
                text = "Stop",
                onClick = { stopArmed = !stopArmed },
                modifier = Modifier.align(Alignment.End),
            )
        }
        if (stopArmed && (running || paused)) {
            com.secretarrow.flap.ui.InlineConfirmStrip(
                message =
                    "Stopping halts the autopilot service and the scheduler master switch — " +
                        "no task runs until you start it again.",
                confirmLabel = "Confirm stop",
                onConfirm = {
                    stopArmed = false
                    onStop()
                },
                onDismiss = { stopArmed = false },
            )
        }
        if (!state.masterEnabled) {
            InlineBanner(
                text = "Scheduler master switch is OFF — tasks will not run.",
                severity = BannerSeverity.Warning,
            )
        }
    }
}

/**
 * 24/7 keep-alive card: shown while Android still "battery-optimizes" the
 * app — the #1 reason the automation dies overnight. One tap opens the
 * system exemption dialog; OEM guidance is included because many vendors
 * (Xiaomi, Oppo, Vivo, Samsung…) need an extra Autostart toggle.
 */
@Composable
private fun KeepAliveCard(onDisableOptimization: () -> Unit) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = Icons.Default.WarningAmber,
                contentDescription = null,
                tint = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning,
            )
            Text(
                text = "Enable 24/7 realtime",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            text =
                "Battery optimization pauses background work when the screen is off — the app died overnight for " +
                    "this reason. Allow unrestricted background use so faucet, refill, miner shopping and recovery " +
                    "never stop.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlButton(text = "Disable battery optimization", onClick = onDisableOptimization)
        Text(
            text =
                "On Xiaomi / Oppo / Vivo / Samsung also enable Autostart and set Battery saver to No restrictions " +
                    "in your phone's settings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun requestBatteryExemption(context: android.content.Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }
}

/** Wallet summary: address chip, balances, nonce, refresh. */
@Composable
private fun WalletCard(
    state: DashboardUiState,
    onRefreshBalance: () -> Unit,
    onCopy: (String) -> Unit,
) {
    val wallet = state.wallet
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
                "No wallet yet — create one in the Wallet tab to start automating.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                wallet.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                // Weighted + wrapping: a long wallet name must never push the
                // address chip or the refresh icon off-screen.
                modifier = Modifier.weight(1f),
            )
            AddressChip(address = wallet.address, onCopy = onCopy)
            if (state.refreshingBalance) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                IconButton(onClick = onRefreshBalance) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Refresh balance",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BalanceValue("Free", wallet.balance?.freeFlop ?: "—", modifier = Modifier.weight(1f))
            BalanceValue("Reserved", wallet.balance?.reservedFlop ?: "—", modifier = Modifier.weight(1f))
            BalanceValue("Nonce", wallet.balance?.nonce?.toString() ?: "—", modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun BalanceValue(
    label: String,
    rawValue: String,
    modifier: Modifier = Modifier,
) {
    val value =
        if (rawValue == "—") {
            "—"
        } else {
            rawValue.toDoubleOrNull()?.let { UiFormatting.formatFlop(it).removeSuffix(" FLOP") } ?: rawValue
        }
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * RPC / faucet / flopmesh online strip. Every line carries real evidence —
 * latency, the auto-selected node, or WHY an endpoint is degraded/offline —
 * plus the age of the last probe, so "rpc off" always comes with actionable
 * context instead of a bare label.
 */
@Composable
fun NetworkStrip(health: NetworkHealth) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val rpc = health.endpoints.firstOrNull { it.endpoint == "rpc" }
        val faucet = health.endpoints.firstOrNull { it.endpoint == "faucet" }
        val mesh = health.endpoints.firstOrNull { it.endpoint == "flopmesh" }
        EndpointLine("RPC node", health.rpcOnline, rpc)
        EndpointLine("Faucet", health.faucetOnline, faucet)
        EndpointLine("FlopMesh indexer", health.flopmeshOnline, mesh)
        health.headBlock?.let { head ->
            Text(
                "head block #$head",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (health.checkedAtEpochMs > 0) {
            Text(
                "last probe ${UiFormatting.formatAge(health.checkedAtEpochMs, System.currentTimeMillis())} ago" +
                    " — re-probes every 10 s and fails over automatically",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!health.rpcOnline && !health.faucetOnline && !health.flopmeshOnline) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.CloudOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    "All endpoints unreachable — automation defers signing and retries automatically. " +
                        "Check the device's internet connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The live miner pool: every usable flopmesh miner ranked best-first — one
 * entry per miner (its best offer). Rank 1 is the buy target; the engine
 * falls through the next ranks when a miner refuses, so the app never
 * depends on a single node.
 */
@Composable
private fun MinerPoolCard(
    pool: List<MinerPoolRow>,
    onCopy: (String) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (pool.isEmpty()) {
            Text(
                "No usable miner offers right now — the pool re-ranks itself from the live " +
                    "market on every refresh and the miner-selection schedule.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        pool.take(POOL_DISPLAY_ROWS).forEach { row ->
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "#${row.rank}",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (row.rank == 1) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(28.dp),
                    )
                    CopyableMono(
                        value = row.minerAddress,
                        onCopy = onCopy,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (row.rank == 1) "buy target" else "failover rank ${row.rank}",
                        style = MaterialTheme.typography.labelMedium,
                        color =
                            if (row.rank == 1) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                }
                Text(
                    "offer ${row.offerId} · score ${String.format(java.util.Locale.ROOT, "%.2f", row.score)} · " +
                        "escrow ${UiFormatting.formatFlop(row.minEscrowFlop)} · ${row.model}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (pool.size > POOL_DISPLAY_ROWS) {
            Text(
                "+${pool.size - POOL_DISPLAY_ROWS} more in the ranked pool",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Same short-address treatment as the engine logs (5Abc…Xyz). */
private fun shortPoolAddress(address: String): String = if (address.length <= 13) address else "${address.take(6)}…${address.takeLast(6)}"

/** How long the inline "copied ✓" confirmation stays up after a tap. */
private const val COPIED_FEEDBACK_MS = 1_200L

/**
 * Shortened monospace value that copies its FULL string on tap — the miner
 * rows' address affordance. Feedback is a brief inline "copied ✓" state on
 * the text itself (never a snackbar — the app bans them).
 */
@Composable
private fun CopyableMono(
    value: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_FEEDBACK_MS)
            copied = false
        }
    }
    Text(
        text = if (copied) "copied ✓" else shortPoolAddress(value),
        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        color = if (copied) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface,
        modifier =
            modifier
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable {
                    onCopy(value)
                    copied = true
                },
    )
}

/** How many pool rows the Dashboard renders before the "+N more" line. */
private const val POOL_DISPLAY_ROWS = 5

/** One endpoint line: dot, label, status word, latency + evidence detail. */
@Composable
private fun EndpointLine(
    label: String,
    online: Boolean,
    endpoint: EndpointHealth?,
) {
    val degraded = online && endpoint?.detail?.startsWith("transient") == true
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier =
                    Modifier
                        .size(8.dp)
                        .background(
                            when {
                                online && !degraded -> MaterialTheme.colorScheme.tertiary
                                online -> com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning
                                else -> MaterialTheme.colorScheme.error
                            },
                            CircleShape,
                        ),
            )
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                when {
                    degraded -> "degraded"
                    online -> "online"
                    else -> "offline"
                },
                style = MaterialTheme.typography.labelMedium,
                color =
                    when {
                        degraded -> com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current.warning
                        online -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.error
                    },
            )
        }
        endpoint?.let { ep ->
            val latency = ep.latencyMs?.let { " · ${it}ms" } ?: ""
            val detail = ep.detail?.let { " · $it" } ?: ""
            if (latency.isNotEmpty() || detail.isNotEmpty()) {
                Text(
                    "$latency$detail",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp),
                )
            }
        }
    }
}

/** Small inline text link used inside section headers. */
@Composable
fun FlTextLink(
    text: String,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) { Text(text) }
}

/** One recent-activity row with a level badge. */
@Composable
fun LogRow(
    level: String,
    title: String,
    body: String,
    atEpochMs: Long,
) {
    val logLevel = UiFormatting.levelOf(level)
    val warningColors = com.secretarrow.flap.core.designsystem.LocalFlExtraColors.current
    val (bg, fg) =
        when (logLevel) {
            UiFormatting.LogLevel.OK -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.tertiary
            UiFormatting.LogLevel.WARN -> warningColors.warningContainer to warningColors.onWarningContainer
            UiFormatting.LogLevel.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
            UiFormatting.LogLevel.INFO -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        }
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
        Text(
            logLevel.name,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            modifier =
                Modifier
                    .background(bg, RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                // Full message, wrapped — activity rows must never truncate
                // the reason an event happened.
            )
        }
        Text(
            UiFormatting.formatAge(atEpochMs, System.currentTimeMillis()),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
