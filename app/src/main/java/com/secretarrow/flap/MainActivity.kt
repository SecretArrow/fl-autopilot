package com.secretarrow.flap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.secretarrow.flap.core.data.model.ThemeMode
import com.secretarrow.flap.core.data.repo.SettingsRepository
import com.secretarrow.flap.core.designsystem.FlTheme
import com.secretarrow.flap.nav.FlRoot
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Single-activity app. Compose renders edge-to-edge; every screen is responsible for
 * consuming window insets (status bar on top, gesture nav bar at the bottom) so nothing
 * ever overlaps the system bars. Deep links (fl://airdrop etc.) are forwarded to the nav.
 * The persisted theme mode (System / Dark / Light) is collected here and applied to
 * [FlTheme] without restarting the activity.
 *
 * Android 13+ notifications: POST_NOTIFICATIONS is requested once per cold start while
 * it is still undetermined; the system itself suppresses the dialog after a permanent
 * denial, and the Settings screen offers an inline guidance card with a path to the
 * app's system settings page. No notification-dependent feature silently dies.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val deepLinkState = androidx.compose.runtime.mutableStateOf<String?>(null)
    private val themeViewModel: MainActivityViewModel by viewModels()

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        deepLinkState.value = intent?.toDeepLinkRoute()
        setContent {
            val route by deepLinkState
            val themeMode by themeViewModel.themeMode.collectAsStateWithLifecycle()
            val darkTheme =
                when (themeMode) {
                    ThemeMode.System -> isSystemInDarkTheme()
                    ThemeMode.Dark -> true
                    ThemeMode.Light -> false
                }
            // Status-bar and nav-bar icon contrast must follow the IN-APP theme
            // (not the device setting): light app theme -> dark icons.
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            // Ask for POST_NOTIFICATIONS shortly AFTER the first frame, not
            // during onCreate: the UI renders first (the permission dialog
            // never covers the initial screen), then the request goes out.
            LaunchedEffect(Unit) {
                delay(3_000)
                requestNotificationPermissionIfNeeded()
            }
            FlTheme(darkTheme = darkTheme) {
                FlRoot(deepLinkRoute = route, onDeepLinkConsumed = { deepLinkState.value = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        deepLinkState.value = intent.toDeepLinkRoute()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

/** Maps an intent to a deep-link route string like "airdrop", or null. */
private fun Intent.toDeepLinkRoute(): String? = data?.host

/**
 * Tiny settings collector for the activity theme: dark-first brand, light
 * scheme, system default. Fails closed to [ThemeMode.System]. The first frame
 * may briefly show the system default before the persisted mode lands — the
 * splash keep-on trick to mask that was tried and reverted: the held splash
 * blocked the first frame on cold emulator starts.
 */
@HiltViewModel
class MainActivityViewModel
    @Inject
    constructor(
        settingsRepo: SettingsRepository,
    ) : ViewModel() {
        val themeMode: StateFlow<ThemeMode> =
            settingsRepo.settings
                .map { it.themeMode }
                .catch { emit(ThemeMode.System) }
                .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.System)
    }
