package com.secretarrow.flap.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.core.notifications.NotifAction
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.Notifier
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service keeping the [SchedulerEngine] ticking while Android
 * allows it (specialUse type — Android 15's 6 h dataSync quota must not gate
 * automation). A partial WakeLock is renewed every 10 minutes while running.
 *
 * When the process is killed the runtime state (Room + DataStore) survives,
 * the BootReceiver restarts the service after reboot, and the WorkManager
 * backstop worker keeps executing overdue tasks with 15-minute granularity.
 * The scheduler never assumes this service is immortal — every tick is a
 * safe, idempotent pass.
 */
@AndroidEntryPoint
class AutopilotService : Service() {
    @Inject
    lateinit var scheduler: SchedulerEngine

    @Inject
    lateinit var notifier: Notifier

    @Inject
    lateinit var controller: ServiceController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ticker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Service lifecycle state observed by the UI. */
    enum class State { RUNNING, PAUSED, STOPPED }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_START, ACTION_RESUME -> {
                controller.setWasRunning(true)
                enterState(State.RUNNING)
                startTicker()
            }
            ACTION_PAUSE -> {
                enterState(State.PAUSED)
                // Ticker keeps running so manual resume and pause-all are
                // reflected; the engine gates on the paused state.
            }
            ACTION_STOP -> {
                controller.setWasRunning(false)
                stopTicker()
                enterState(State.STOPPED)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        ensureForeground("Starting", paused = false)
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        // Android 15+ FGS timeout: stop cleanly; the WorkManager backstop
        // continues the schedule at 15-minute granularity until the user
        // reopens the app (which restarts the service).
        controller.setWasRunning(false)
        stopTicker()
        notifier.postService(
            title = "FLOP AutoPilot paused by system",
            text = "Android stopped the background service; automation continues at reduced cadence.",
            paused = true,
            actions = listOf(NotifAction("Open", NotifDeeplinks.DASHBOARD)),
        )
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The user swiped the app away — the service must keep running (that
        // is the point of a foreground service) but restart itself so the
        // system does not consider it a leftover.
        schedulerScopeRestart()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopTicker()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        scope.cancel()
        if (state.value != State.STOPPED) _state.value = State.STOPPED
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private fun enterState(state: State) {
        _state.value = state
        val running = state == State.RUNNING
        if (running) acquireWakeLock()
        ensureForeground(
            title =
                when (state) {
                    State.RUNNING -> "FLOP AutoPilot running"
                    State.PAUSED -> "FLOP AutoPilot paused"
                    State.STOPPED -> "FLOP AutoPilot stopped"
                },
            paused = state != State.RUNNING,
        )
    }

    private fun startTicker() {
        if (ticker?.isActive == true) return
        ticker =
            scope.launch {
                while (isActive) {
                    if (state.value == State.RUNNING) {
                        try {
                            scheduler.runTick()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            // One broken tick must never kill the loop.
                            android.util.Log.e(TAG, "scheduler tick failed", e)
                        }
                    }
                    delay(TICK_MS)
                }
            }
        // WakeLock renewal loop (10 min < 20 min OS watchdog).
        scope.launch {
            while (isActive && state.value == State.RUNNING) {
                acquireWakeLock()
                delay(WAKELOCK_RENEW_MS)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun schedulerScopeRestart() {
        val intent = Intent(applicationContext, AutopilotService::class.java).setAction(ACTION_START)
        try {
            androidx.core.content.ContextCompat
                .startForegroundService(applicationContext, intent)
        } catch (_: IllegalStateException) {
            // Background start restriction — the boot worker retries.
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock =
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire(WAKELOCK_TIMEOUT_MS)
                }
        }
    }

    private fun ensureForeground(
        title: String,
        paused: Boolean,
    ) {
        val notification = buildNotification(title, paused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID_SERVICE,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID_SERVICE, notification)
        }
    }

    private fun buildNotification(
        title: String,
        paused: Boolean,
    ): Notification =
        (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .getNotificationChannel(com.secretarrow.flap.core.notifications.NotifIds.CHANNEL_SERVICE)
            ?.let {
                // Channel exists — build through the notifier for consistent styling.
                buildStandaloneNotification(title, paused)
            } ?: buildStandaloneNotification(title, paused)

    /**
     * The service notification is posted directly (the system requires a
     * Notification object for startForeground); the notifier mirrors state
     * transitions for the in-app history.
     */
    private fun buildStandaloneNotification(
        title: String,
        paused: Boolean,
    ): Notification {
        notifier.ensureChannels()
        return androidx.core.app.NotificationCompat
            .Builder(this, com.secretarrow.flap.core.notifications.NotifIds.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(title)
            .setContentText("Scheduler active — tap to open the dashboard")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(deeplinkPI(NotifDeeplinks.DASHBOARD))
            .addAction(0, if (paused) "Resume" else "Pause", deeplinkPI(if (paused) NotifDeeplinks.RESUME else NotifDeeplinks.PAUSE))
            .addAction(0, "Stop", deeplinkPI(NotifDeeplinks.STOP))
            .build()
    }

    private fun deeplinkPI(deeplink: String): android.app.PendingIntent {
        val intent =
            android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse(deeplink),
                this,
                com.secretarrow.flap.MainActivity::class.java,
            )
        return android.app.PendingIntent.getActivity(
            this,
            deeplink.hashCode(),
            intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        private const val TAG = "AutopilotService"
        private const val NOTIF_ID_SERVICE = com.secretarrow.flap.core.notifications.NotifIds.ID_SERVICE
        private const val TICK_MS = 5_000L
        private const val WAKELOCK_TAG = "flap:scheduler"
        private const val WAKELOCK_TIMEOUT_MS = 12 * 60 * 1000L
        private const val WAKELOCK_RENEW_MS = 10 * 60 * 1000L

        const val ACTION_START = "com.secretarrow.flap.action.START"
        const val ACTION_PAUSE = "com.secretarrow.flap.action.PAUSE"
        const val ACTION_RESUME = "com.secretarrow.flap.action.RESUME"
        const val ACTION_STOP = "com.secretarrow.flap.action.STOP"

        private val _state = MutableStateFlow(State.STOPPED)

        /** Live service state (RUNNING/PAUSED/STOPPED) for the UI. */
        val state: StateFlow<State> = _state.asStateFlow()
    }
}
