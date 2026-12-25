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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.secretarrow.flap.core.designsystem.AddressChip
import com.secretarrow.flap.core.designsystem.BannerSeverity
import com.secretarrow.flap.core.designsystem.FlButton
import com.secretarrow.flap.core.designsystem.FlOutlinedButton
import com.secretarrow.flap.core.designsystem.InlineBanner
import com.secretarrow.flap.core.designsystem.LoadingState
import com.secretarrow.flap.core.designsystem.QrCode
import com.secretarrow.flap.core.designsystem.SectionHeader
import com.secretarrow.flap.core.designsystem.SecureReveal
import com.secretarrow.flap.core.util.copyToClipboard
import kotlinx.coroutines.delay

/**
 * Wallet screen: onboarding (create/import) when no wallet exists, then the
 * wallet summary, reveal phrase, rename, backups and the danger zone.
 *
 * [onRefreshBalance] is the one-shot on-chain balance refresh (balance card
 * button + 30 s cadence while visible).
 */
@Composable
fun WalletScreen(
    state: WalletUiState,
    onCreateWallet: (String, Int) -> Unit,
    onImportWallet: (String, String) -> Unit,
    onRevealMnemonic: () -> Unit,
    onRevealHidden: () -> Unit,
    onRename: (String) -> Unit,
    onDeleteWallet: () -> Unit,
    onCreateBackup: (String) -> Unit,
    onPruneBackups: () -> Unit,
    onRefreshBalance: () -> Unit = {},
    onDismissFreshPhrase: () -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.loading) {
        LoadingState(label = "Loading wallet…", modifier = modifier)
        return
    }

    when {
        // Fresh-create success: show the phrase once, prominently.
        state.freshMnemonic != null ->
            FreshPhraseScreen(
                phrase = state.freshMnemonic,
                onDone = onDismissFreshPhrase,
                modifier = modifier,
            )
        state.hasWallet == false -> Onboarding(state, onCreateWallet, onImportWallet, onConsumeMessage, modifier)
        else -> WalletMain(state, onRevealMnemonic, onRevealHidden, onRename, onDeleteWallet, onCreateBackup, onPruneBackups, onRefreshBalance, onConsumeMessage, modifier)
    }
}

// ---------------------------------------------------------------------------
// Onboarding (no wallet yet)
// ---------------------------------------------------------------------------

@Composable
private fun Onboarding(
    state: WalletUiState,
    onCreateWallet: (String, Int) -> Unit,
    onImportWallet: (String, String) -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier,
) {
    var name by rememberSaveable { mutableStateOf("Autopilot Wallet") }
    var words by rememberSaveable { mutableStateOf(12) }
    var mnemonic by rememberSaveable { mutableStateOf("") }
    var mode by rememberSaveable { mutableStateOf("create") }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("walletOnboarding"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text(
                "Create your automation wallet",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                "FLOP AutoPilot keeps exactly one permanent wallet. The seed phrase is encrypted on-device " +
                    "and never leaves your phone in plaintext.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.message?.let {
            item {
                InlineBanner(
                    text = it,
                    severity = state.messageSeverity.toBanner(),
                    action = { TextButton(onClick = onConsumeMessage) { Text("OK") } },
                )
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = mode == "create", onClick = { mode = "create" }, label = { Text("Create new") })
                FilterChip(selected = mode == "import", onClick = { mode = "import" }, label = { Text("Import phrase") })
            }
        }
        item {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Wallet name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        if (mode == "create") {
            item {
                Text("Recovery phrase length", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = words == 12, onClick = { words = 12 }, label = { Text("12 words") })
                    FilterChip(selected = words == 24, onClick = { words = 24 }, label = { Text("24 words") })
                }
            }
            item {
                FlButton(
                    text = if (state.busy) "Creating…" else "Create wallet",
                    onClick = { onCreateWallet(name.trim().ifEmpty { "Autopilot Wallet" }, words) },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            item {
                OutlinedTextField(
                    value = mnemonic,
                    onValueChange = { mnemonic = it },
                    label = { Text("Recovery phrase (12 or 24 words)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                )
            }
            item {
                FlButton(
                    text = if (state.busy) "Importing…" else "Import wallet",
                    onClick = { onImportWallet(name.trim().ifEmpty { "Autopilot Wallet" }, mnemonic.trim()) },
                    enabled = !state.busy && mnemonic.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Fresh phrase success screen
// ---------------------------------------------------------------------------

@Composable
private fun FreshPhraseScreen(
    phrase: String,
    onDone: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("walletFreshPhrase"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text(
                "Wallet created",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                "Write these words down on paper and keep them offline. They are the ONLY way to recover " +
                    "your wallet — FLOP AutoPilot cannot restore them for you.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            InlineBanner(
                text = "Anyone with these words controls your funds. Never share them.",
                severity = BannerSeverity.Warning,
            )
        }
        item {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(18.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                        .padding(16.dp),
            ) {
                Text(
                    phrase,
                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                QrCode(data = phrase, modifier = Modifier.padding(top = 16.dp).align(Alignment.CenterHorizontally))
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlOutlinedButton(text = "Copy", onClick = { copyToClipboard(context, phrase) })
                FlButton(text = "I saved it safely", onClick = onDone)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Main wallet view
// ---------------------------------------------------------------------------

@Composable
private fun WalletMain(
    state: WalletUiState,
    onRevealMnemonic: () -> Unit,
    onRevealHidden: () -> Unit,
    onRename: (String) -> Unit,
    onDeleteWallet: () -> Unit,
    onCreateBackup: (String) -> Unit,
    onPruneBackups: () -> Unit,
    onRefreshBalance: () -> Unit,
    onConsumeMessage: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    var showRename by remember { mutableStateOf(false) }
    var showBackup by remember { mutableStateOf(false) }
    var showDelete by remember { mutableStateOf(false) }
    var deleteText by remember { mutableStateOf("") }
    // True between a refresh-button tap and the end of that refresh.
    var manualRefresh by remember { mutableStateOf(false) }
    // Brief inline "Balance refreshed" hint after a manual refresh lands.
    var refreshHint by remember { mutableStateOf(false) }
    val wallet = state.wallet

    // AUTO-REFRESH: while this tab is visible, re-check the on-chain balance
    // every 30 s so the card never goes stale while the automation service
    // (whose BalanceCheckTask is the only other writer) is stopped. The
    // LaunchedEffect is cancelled the moment the screen leaves composition.
    LaunchedEffect(wallet?.id) {
        if (wallet == null) return@LaunchedEffect
        while (true) {
            delay(30_000)
            onRefreshBalance()
        }
    }

    // Manual-refresh feedback: when the one-shot refresh the user started
    // finishes, swap in a brief inline hint (no snackbar/toast).
    LaunchedEffect(state.refreshingBalance) {
        if (!state.refreshingBalance && manualRefresh) {
            manualRefresh = false
            refreshHint = true
        }
    }
    LaunchedEffect(refreshHint) {
        if (refreshHint) {
            delay(4_000)
            refreshHint = false
        }
    }

    LazyColumn(
        modifier =
            modifier
                .fillMaxSize()
                .testTag("wallet"),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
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

        if (state.phraseReadable == false) {
            item {
                InlineBanner(
                    text =
                        "Recovery phrase unreadable (legacy encryption bug). This wallet was created by " +
                            "app v0.1.0, whose encryption format is irrecoverably incomplete — no app version can " +
                            "decrypt its phrase, so faucet claims, miner purchases and backups cannot work. Your " +
                            "on-chain funds are NOT affected (address and balances still work). To keep automating: " +
                            "delete this wallet in the Danger zone below, then create or import a new one.",
                    severity = BannerSeverity.Error,
                )
            }
        }

        if (wallet == null) {
            item { LoadingState(label = "Loading wallet…") }
        } else {
            item {
                SectionHeader(title = "Wallet", subtitle = "Address & balances")
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                            .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            wallet.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (refreshHint) {
                            Text(
                                "Balance refreshed",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        if (state.refreshingBalance) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            IconButton(
                                onClick = {
                                    manualRefresh = true
                                    onRefreshBalance()
                                },
                            ) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = "Refresh balance",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    QrCode(data = wallet.address)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        AddressChip(address = wallet.address, onCopy = { copyToClipboard(context, it) })
                    }
                    // Equal thirds: even extreme token amounts wrap inside
                    // their own column and never push Nonce off the card.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Value(
                            "Free",
                            wallet.balance
                                ?.freeFlop
                                ?.toDoubleOrNull()
                                ?.let { UiFormatting.formatFlop(it) } ?: "—",
                            modifier = Modifier.weight(1f),
                        )
                        Value(
                            "Reserved",
                            wallet.balance
                                ?.reservedFlop
                                ?.toDoubleOrNull()
                                ?.let { UiFormatting.formatFlop(it) } ?: "—",
                            modifier = Modifier.weight(1f),
                        )
                        Value(
                            "Nonce",
                            wallet.balance?.nonce?.toString() ?: "—",
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlOutlinedButton(text = "Rename", onClick = { showRename = !showRename })
                    }
                    if (showRename && wallet != null) {
                        var newName by remember { mutableStateOf(wallet.name) }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = newName,
                                onValueChange = { newName = it },
                                singleLine = true,
                                label = { Text("New name") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        showRename = false
                                        onRename(newName.trim())
                                    },
                                    enabled = newName.isNotBlank(),
                                ) { Text("Rename") }
                                TextButton(onClick = { showRename = false }) { Text("Cancel") }
                            }
                        }
                    }
                }
            }

            item {
                SectionHeader(title = "Recovery phrase", subtitle = "Hold to reveal — hides itself automatically")
                SecureReveal(
                    revealLabel = "Reveal recovery phrase",
                    onReveal = onRevealMnemonic,
                    onHidden = onRevealHidden,
                ) {
                    Text(
                        state.revealedMnemonic ?: "",
                        style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            item {
                SectionHeader(title = "Encrypted backups", subtitle = "Passphrase-sealed, verified on creation")
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(20.dp))
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.backupFreshness?.let { f ->
                        Text(
                            "Last verified backup: ${f.fileName} (${f.ageDays}d old)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } ?: Text(
                        "No verified backup yet — create one now.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlButton(
                            text = if (state.phraseReadable == false) "Create backup (unavailable)" else "Create backup",
                            onClick = { showBackup = !showBackup },
                            enabled = state.phraseReadable != false,
                        )
                        if (state.backups.isNotEmpty()) {
                            FlOutlinedButton(text = "Prune old", onClick = onPruneBackups)
                        }
                    }
                    if (showBackup) {
                        var passphrase by remember { mutableStateOf("") }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Choose a strong passphrase. It encrypts the backup file (AES-256-GCM) — " +
                                    "without it the file cannot be opened.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = passphrase,
                                onValueChange = { passphrase = it },
                                singleLine = true,
                                label = { Text("Passphrase") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        showBackup = false
                                        onCreateBackup(passphrase)
                                    },
                                    enabled = passphrase.length >= 4,
                                ) { Text("Seal backup") }
                                TextButton(onClick = { showBackup = false }) { Text("Cancel") }
                            }
                        }
                    }
                    state.backups.take(5).forEach { b ->
                        // The filename is ~40 mono chars (autopilot-backup-<epoch>.txt):
                        // it takes all remaining width and wraps fully, so the age
                        // stays end-aligned and is never pushed off the card.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                if (b.verified) "✓" else "?",
                                color = if (b.verified) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                b.fileName,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                UiFormatting.formatAge(b.createdAtEpochMs, System.currentTimeMillis()),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item {
                SectionHeader(title = "Danger zone", subtitle = "Irreversible")
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                            .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(20.dp))
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (state.phraseReadable == false) {
                            "This wallet's phrase cannot be decrypted, so it cannot be backed up — there is " +
                                "nothing recoverable to lose. Deleting it is safe (on-chain funds are unaffected; " +
                                "this wallet has no spendable balance without its phrase) and is the only way " +
                                "forward. Afterwards, create or import a new wallet."
                        } else {
                            "Deleting the wallet removes the seed phrase, history and all automation data for it. " +
                                "Export a backup first — this cannot be undone."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    FlOutlinedButton(text = "Delete wallet", onClick = {
                        showDelete = !showDelete
                        deleteText = ""
                    })
                    if (showDelete) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Type DELETE to confirm. This wipes the encrypted seed phrase from this device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            OutlinedTextField(
                                value = deleteText,
                                onValueChange = { deleteText = it },
                                singleLine = true,
                                label = { Text("Type DELETE") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        showDelete = false
                                        deleteText = ""
                                        onDeleteWallet()
                                    },
                                    enabled = deleteText == "DELETE",
                                ) { Text("Delete forever", color = MaterialTheme.colorScheme.error) }
                                TextButton(
                                    onClick = {
                                        showDelete = false
                                        deleteText = ""
                                    },
                                ) { Text("Cancel") }
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

@Composable
private fun Value(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Maps the VM severity onto the design-system banner severity. */
private fun UiSeverity.toBanner(): BannerSeverity =
    when (this) {
        UiSeverity.Success -> BannerSeverity.Success
        UiSeverity.Info -> BannerSeverity.Info
        UiSeverity.Warning -> BannerSeverity.Warning
        UiSeverity.Error -> BannerSeverity.Error
    }
