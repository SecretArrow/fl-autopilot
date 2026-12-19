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
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.core.notifications.NotifAction
import com.secretarrow.flap.core.notifications.NotifDeeplinks
import com.secretarrow.flap.core.notifications.Notifier
import dagger.hilt.android.AndroidEntryPoint
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 * Continuity ladder when the process dies:
 *  1. START_STICKY — the system restarts the service with ACTION_START;
 *  2. the crash handler in [com.secretarrow.flap.FlApplication] schedules a
 *     2-second revive alarm → [com.secretarrow.flap.service.ReviveReceiver] →
 *     expedited AutostartWorker (only when automation was running);
 *  3. the 15-minute WorkManager backstop re-launches the service on every
 *     pass via [ServiceController.restoreIfRunning];
 *  4. after reboot / app update the BootReceiver restores it.
 * The user is also guided to exempt the app from battery optimization —
 * without that exemption Doze suspends even WorkManager for hours.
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
        // Android 15+ FGS timeout: do NOT give up — `wasRunning` stays true so
        // the WorkManager backstop keeps re-launching the service on every
        // 15-minute pass (and a full-speed restart happens the moment the user
        // reopens the app).
        stopTicker()
        notifier.postService(
            title = "FLOP AutoPilot slowed by system",
            text = "Android stopped the live service; automation auto-resumes at backstop cadence — open the app to restore 10-second realtime mode.",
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
                    State.RUNNING -> RUNNING_TITLE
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
                var lastNotifRefresh = 0L
                while (isActive) {
                    if (state.value == State.RUNNING) {
                        var fired = emptyList<TaskId>()
                        try {
                            fired = scheduler.runTick()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            // One broken tick must never kill the loop.
                            android.util.Log.e(TAG, "scheduler tick failed", e)
                        }
                        _pulse.value =
                            Pulse(
                                lastTickAtEpochMs = System.currentTimeMillis(),
                                tickCount = _pulse.value.tickCount + 1,
                                firedCount = fired.size,
                            )
                        // Refresh the live notification at most once a minute so
                        // the user can always SEE the service is alive.
                        val now = System.currentTimeMillis()
                        if (now - lastNotifRefresh >= NOTIF_REFRESH_MS) {
                            lastNotifRefresh = now
                            ensureForeground(RUNNING_TITLE, paused = false)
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
        val pulse = _pulse.value
        val liveText =
            if (!paused && pulse.lastTickAtEpochMs > 0) {
                val at = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(pulse.lastTickAtEpochMs))
                "Live — last pass $at • ${pulse.tickCount} passes" +
                    if (pulse.firedCount > 0) " • ${pulse.firedCount} task(s) fired" else ""
            } else {
                "Scheduler active — tap to open the dashboard"
            }
        return androidx.core.app.NotificationCompat
            .Builder(this, com.secretarrow.flap.core.notifications.NotifIds.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(title)
            .setContentText(liveText)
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
        private const val NOTIF_REFRESH_MS = 60_000L
        private const val WAKELOCK_TAG = "flap:scheduler"
        private const val WAKELOCK_TIMEOUT_MS = 12 * 60 * 1000L
        private const val WAKELOCK_RENEW_MS = 10 * 60 * 1000L

        const val ACTION_START = "com.secretarrow.flap.action.START"
        const val ACTION_PAUSE = "com.secretarrow.flap.action.PAUSE"
        const val ACTION_RESUME = "com.secretarrow.flap.action.RESUME"
        const val ACTION_STOP = "com.secretarrow.flap.action.STOP"

        /** The running-state notification title, reused by the live-refresh pass. */
        private const val RUNNING_TITLE = "FLOP AutoPilot running"

        /** Liveness proof shown in the notification and on the Dashboard. */
        data class Pulse(
            val lastTickAtEpochMs: Long = 0L,
            val tickCount: Long = 0L,
            val firedCount: Int = 0,
        )

        private val _state = MutableStateFlow(State.STOPPED)

        /** Live service state (RUNNING/PAUSED/STOPPED) for the UI. */
        val state: StateFlow<State> = _state.asStateFlow()

        private val _pulse = MutableStateFlow(Pulse())

        /** Live scheduler pulse: when the last pass ran and how many so far. */
        val pulse: StateFlow<Pulse> = _pulse.asStateFlow()
    }
}
