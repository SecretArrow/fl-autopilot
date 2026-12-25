package com.secretarrow.flap.nav

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.secretarrow.flap.ai.assistant.AssistantViewModel
import com.secretarrow.flap.ai.ui.AssistantSheet
import com.secretarrow.flap.ai.ui.FlFloatingAssistant
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.service.ServiceController
import com.secretarrow.flap.ui.ActivityScreen
import com.secretarrow.flap.ui.ActivityTab
import com.secretarrow.flap.ui.ActivityViewModel
import com.secretarrow.flap.ui.DashboardScreen
import com.secretarrow.flap.ui.DashboardViewModel
import com.secretarrow.flap.ui.FaucetScreen
import com.secretarrow.flap.ui.FaucetViewModel
import com.secretarrow.flap.ui.RecoveryScreen
import com.secretarrow.flap.ui.RecoveryViewModel
import com.secretarrow.flap.ui.SettingsScreen
import com.secretarrow.flap.ui.SettingsViewModel
import com.secretarrow.flap.ui.TasksScreen
import com.secretarrow.flap.ui.TasksViewModel
import com.secretarrow.flap.ui.WalletScreen
import com.secretarrow.flap.ui.WalletViewModel
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.Serializable

/**
 * Navigation keys — one serializable object per top-level route. Nav3 persists
 * the backstack through these keys across process death and configuration
 * changes.
 */
@Serializable
data object DashboardRoute : NavKey

@Serializable
data object TasksRoute : NavKey

@Serializable
data object WalletRoute : NavKey

@Serializable
data object FaucetRoute : NavKey

@Serializable
data object RecoveryRoute : NavKey

@Serializable
data object ActivityRoute : NavKey

@Serializable
data object SettingsRoute : NavKey

/** Bottom-bar destinations (display order). */
private data class TopLevelDestination(
    val route: NavKey,
    val label: String,
    val icon: ImageVector,
)

/**
 * Bottom-bar destinations (display order). WALLET FIRST: the wallet is the
 * root of everything the app does — a fresh install starts on wallet
 * creation, and returning users check funds before automation. The natural
 * flow follows the money: Wallet → Dashboard → Tasks → Activity → Settings.
 */
private val topLevelDestinations =
    listOf(
        TopLevelDestination(WalletRoute, "Wallet", Icons.Filled.AccountBalanceWallet),
        TopLevelDestination(DashboardRoute, "Dashboard", Icons.Filled.Dashboard),
        TopLevelDestination(TasksRoute, "Tasks", Icons.Filled.ViewList),
        TopLevelDestination(ActivityRoute, "Activity", Icons.Filled.Assessment),
        TopLevelDestination(SettingsRoute, "Settings", Icons.Filled.Settings),
    )

/** Entry point used to reach [ServiceController] from deep-link actions. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface FlServiceEntryPoint {
    fun serviceController(): ServiceController
}

/** How to open a destination: replace the stack (tab) or push (detail). */
private enum class NavMode {
    REPLACE,
    PUSH,
}

/**
 * Root composable mounted by [com.secretarrow.flap.MainActivity].
 *
 * Nav3: [rememberNavBackStack] holds the persisted backstack and [NavDisplay]
 * renders the current entry. Deep links ("flap://dashboard" arrives as the
 * host part "dashboard") map once per arrival; PAUSE/RESUME/STOP are ACTIONS:
 * they drive the service via [ServiceController] and land on the Dashboard.
 * The assistant floats over the Dashboard and opens as a full-screen overlay
 * wired to the shared [AssistantViewModel].
 */
@Composable
fun FlRoot(
    deepLinkRoute: String?,
    onDeepLinkConsumed: () -> Unit,
) {
    // WALLET FIRST: a fresh install opens on the wallet tab so the very
    // first thing a new user does is create/import the automation wallet —
    // every task skips with "no wallet" until it exists. A returning
    // process restores its persisted tab (rememberNavBackStack is
    // saveable), so this only shapes new sessions.
    val backStack = rememberNavBackStack(WalletRoute)
    val assistantVm: AssistantViewModel = hiltViewModel()
    val assistantState by assistantVm.state.collectAsStateWithLifecycle()
    var assistantOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current

    fun openRoute(
        route: NavKey,
        mode: NavMode = NavMode.REPLACE,
    ) {
        if (mode == NavMode.PUSH && backStack.lastOrNull() != route) {
            backStack.add(route)
        } else if (backStack.lastOrNull() != route) {
            // Tab-like navigation: reset so Back from a top-level screen exits.
            backStack.clear()
            backStack.add(route)
        }
    }

    fun serviceControllerOrNull(): ServiceController? =
        runCatching {
            EntryPointAccessors.fromApplication(context.applicationContext, FlServiceEntryPoint::class.java).serviceController()
        }.getOrNull()

    // ---- Deep link handling (one shot per arrival) ----
    LaunchedEffect(deepLinkRoute) {
        when (deepLinkRoute) {
            null, "" -> Unit
            else -> {
                when ("flap://$deepLinkRoute") {
                    NotifDeeplinks.DASHBOARD -> openRoute(DashboardRoute)
                    NotifDeeplinks.SETTINGS -> openRoute(SettingsRoute)
                    NotifDeeplinks.TRANSACTIONS -> {
                        pendingActivityTab = ActivityTab.TRANSACTIONS
                        openRoute(ActivityRoute)
                    }
                    NotifDeeplinks.VOUCHERS -> {
                        pendingActivityTab = ActivityTab.VOUCHERS
                        openRoute(ActivityRoute)
                    }
                    NotifDeeplinks.RECOVERY -> openRoute(RecoveryRoute, NavMode.PUSH)
                    NotifDeeplinks.PAUSE -> {
                        runCatching { serviceControllerOrNull()?.pause() }
                        openRoute(DashboardRoute)
                    }
                    NotifDeeplinks.RESUME -> {
                        runCatching { serviceControllerOrNull()?.resume() }
                        openRoute(DashboardRoute)
                    }
                    NotifDeeplinks.STOP -> {
                        runCatching { serviceControllerOrNull()?.stop() }
                        openRoute(DashboardRoute)
                    }
                    else -> Unit // unknown deep link: stay put
                }
                onDeepLinkConsumed()
            }
        }
    }

    // ---- Assistant navigation events ----
    LaunchedEffect(Unit) {
        assistantVm.navigateEvents.collect { route ->
            when (route) {
                NotifDeeplinks.DASHBOARD -> openRoute(DashboardRoute)
                NotifDeeplinks.SETTINGS -> openRoute(SettingsRoute)
                NotifDeeplinks.TRANSACTIONS -> {
                    pendingActivityTab = ActivityTab.TRANSACTIONS
                    openRoute(ActivityRoute)
                }
                NotifDeeplinks.VOUCHERS -> {
                    pendingActivityTab = ActivityTab.VOUCHERS
                    openRoute(ActivityRoute)
                }
                NotifDeeplinks.RECOVERY -> openRoute(RecoveryRoute, NavMode.PUSH)
                else -> Unit
            }
        }
    }

    val currentRoute: NavKey = backStack.lastOrNull() ?: DashboardRoute

    Scaffold(
        bottomBar = {
            NavigationBar {
                topLevelDestinations.forEach { dest ->
                    NavigationBarItem(
                        selected = currentRoute::class == dest.route::class,
                        onClick = { openRoute(dest.route) },
                        icon = { Icon(dest.icon, contentDescription = dest.label) },
                        label = { Text(dest.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding),
        ) {
            NavDisplay(
                backStack = backStack,
                modifier = Modifier.fillMaxSize(),
                onBack = {
                    if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                },
                entryProvider = { key ->
                    entryFor(key) { route, mode -> openRoute(route, mode) }
                },
            )

            // Floating assistant launcher on the Dashboard.
            if (currentRoute == DashboardRoute) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(20.dp)
                            .zIndex(4f),
                ) {
                    FlFloatingAssistant(onClick = { assistantOpen = true })
                }
            }

            // Full-screen assistant overlay (simplest robust wiring).
            if (assistantOpen) {
                Surface(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .zIndex(8f),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Assistant",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { assistantOpen = false }) { Text("Close") }
                        }
                        AssistantSheet(
                            state = assistantState,
                            onSend = { text -> assistantVm.send(text, routeKeyToName(currentRoute)) },
                            onConfirm = assistantVm::confirm,
                            onReject = assistantVm::reject,
                            onClear = assistantVm::clear,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The Activity screen's initial tab, set by a deep link right before the
 * route opens; consumed (reset to TRANSACTIONS) once the screen applied it.
 */
private var pendingActivityTab: ActivityTab = ActivityTab.TRANSACTIONS

/** Builds the [NavEntry] for one route key, with navigation access. */
private fun entryFor(
    key: NavKey,
    navigate: (NavKey, NavMode) -> Unit,
): NavEntry<NavKey> =
    when (key) {
        DashboardRoute -> dashboardEntry(onOpenRecovery = { navigate(RecoveryRoute, NavMode.PUSH) }, onOpenFaucet = { navigate(FaucetRoute, NavMode.PUSH) })
        TasksRoute -> tasksEntry()
        WalletRoute -> walletEntry()
        FaucetRoute -> faucetEntry()
        RecoveryRoute -> recoveryEntry()
        ActivityRoute -> activityEntry()
        SettingsRoute -> settingsEntry()
        else -> dashboardEntry(onOpenRecovery = { navigate(RecoveryRoute, NavMode.PUSH) }, onOpenFaucet = { navigate(FaucetRoute, NavMode.PUSH) })
    }

// ---------------------------------------------------------------------------
// Per-route entries (each screen owns its ViewModel via hiltViewModel)
// ---------------------------------------------------------------------------

private fun dashboardEntry(
    onOpenRecovery: () -> Unit,
    onOpenFaucet: () -> Unit,
): NavEntry<NavKey> =
    NavEntry(DashboardRoute) {
        val vm: DashboardViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        DashboardScreen(
            state = state,
            onStart = vm::startService,
            onPause = vm::pauseService,
            onResume = vm::resumeService,
            onStop = vm::stopServiceConfirmed,
            onRefreshBalance = vm::refreshBalance,
            onActiveChanged = vm::setActive,
            onConsumeMessage = vm::consumeMessage,
            onOpenRecovery = onOpenRecovery,
            onOpenFaucet = onOpenFaucet,
        )
    }

private fun tasksEntry(): NavEntry<NavKey> =
    NavEntry(TasksRoute) {
        val vm: TasksViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        TasksScreen(
            state = state,
            onSetMasterEnabled = vm::setMasterEnabled,
            onSetEnabled = vm::setEnabled,
            onSetPaused = vm::setPaused,
            onSetInterval = vm::setIntervalSeconds,
            onResumeAutoPaused = vm::resumeAutoPaused,
            onRunNow = vm::runNow,
            onConsumeMessage = vm::consumeMessage,
        )
    }

private fun walletEntry(): NavEntry<NavKey> =
    NavEntry(WalletRoute) {
        val vm: WalletViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        WalletScreen(
            state = state,
            onCreateWallet = vm::createWallet,
            onImportWallet = vm::importWallet,
            onRevealMnemonic = vm::revealMnemonic,
            onRevealHidden = vm::onRevealHidden,
            onRename = vm::rename,
            onDeleteWallet = vm::deleteWallet,
            onCreateBackup = vm::createBackup,
            onPruneBackups = vm::pruneBackups,
            onRefreshBalance = vm::refreshBalance,
            onDismissFreshPhrase = vm::dismissFreshPhrase,
            onConsumeMessage = vm::consumeMessage,
        )
    }

private fun faucetEntry(): NavEntry<NavKey> =
    NavEntry(FaucetRoute) {
        val vm: FaucetViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        FaucetScreen(
            state = state,
            onRefresh = vm::refreshStatus,
            onClaim = vm::claim,
            onConsumeFeedback = vm::consumeFeedback,
        )
    }

private fun recoveryEntry(): NavEntry<NavKey> =
    NavEntry(RecoveryRoute) {
        val vm: RecoveryViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        RecoveryScreen(
            state = state,
            onRefresh = vm::refresh,
            onRunRecovery = vm::runRecoveryNow,
            onConsumeError = vm::consumeError,
        )
    }

private fun activityEntry(): NavEntry<NavKey> =
    NavEntry(ActivityRoute) {
        val vm: ActivityViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        // Apply a deep-link default tab once, before the user switches.
        LaunchedEffect(Unit) {
            vm.setTab(pendingActivityTab)
            pendingActivityTab = ActivityTab.TRANSACTIONS
        }
        ActivityScreen(
            state = state,
            onTab = vm::setTab,
            onLogFilter = vm::setLogFilter,
        )
    }

private fun settingsEntry(): NavEntry<NavKey> =
    NavEntry(SettingsRoute) {
        val vm: SettingsViewModel = hiltViewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        SettingsScreen(
            state = state,
            onCycleTheme = vm::cycleTheme,
            onSetAppLock = vm::setAppLockEnabled,
            onSetDailyBudget = vm::setDailySpendBudget,
            onSetLowBalance = vm::setLowBalanceThreshold,
            onSetRefillTarget = vm::setRefillTarget,
            onSetMaxRefills = vm::setMaxDailyRefills,
            onSetMaxEscrow = vm::setMaxSessionEscrow,
            onSetPreferredMiner = vm::setPreferredMinerAddress,
            onSetCustomRpc = vm::setCustomRpcUrl,
            onSetInferenceModel = vm::setInferenceModel,
            onSetInferenceMaxTokens = vm::setInferenceMaxTokens,
            onSetPromptMode = vm::setInferencePromptMode,
            onSetFixedPrompt = vm::setInferenceFixedPrompt,
            onSetFreeModeOnly = vm::setFreeModeOnly,
            onSetDefaultModel = vm::setDefaultModel,
            onSetTemperature = vm::setTemperature,
            onSetAiMaxTokens = vm::setAiMaxTokens,
            onSetMemoryTurns = vm::setMemoryTurns,
            onSetAutoFailover = vm::setAutoFailover,
            onSetCollectUsage = vm::setCollectUsageStats,
            onAddKey = vm::addKey,
            onRemoveKey = vm::removeKey,
            onConsumeMessage = vm::consumeMessage,
        )
    }

/** Maps a route key onto the flap:// name the assistant understands. */
private fun routeKeyToName(key: NavKey): String =
    when (key) {
        DashboardRoute -> NotifDeeplinks.DASHBOARD
        TasksRoute -> "flap://tasks"
        WalletRoute -> "flap://wallet"
        FaucetRoute -> "flap://faucet"
        RecoveryRoute -> NotifDeeplinks.RECOVERY
        ActivityRoute -> NotifDeeplinks.TRANSACTIONS
        SettingsRoute -> NotifDeeplinks.SETTINGS
        else -> NotifDeeplinks.DASHBOARD
    }
