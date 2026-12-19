package com.secretarrow.flap

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.secretarrow.flap.automation.DefaultsUpgrader
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.service.CrashReviver
import com.secretarrow.flap.work.WorkScheduler
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@HiltAndroidApp
class FlApplication :
    Application(),
    Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notifier: Notifier

    @Inject
    lateinit var defaultsUpgrader: DefaultsUpgrader

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() =
            Configuration
                .Builder()
                .setWorkerFactory(workerFactory)
                .build()

    override fun onCreate() {
        super.onCreate()
        // Channels must exist before any worker posts a notification.
        notifier.ensureChannels()
        // Persistent 15-minute backstop: keeps the schedule alive when the
        // foreground service is killed and restarts it after process death.
        WorkScheduler.scheduleBackstop(this)
        // One-time upgrade of stored task configs / spend settings to the
        // keep-alive defaults (customized values are preserved).
        appScope.launch { runCatching { defaultsUpgrader.migrateIfNeeded() } }
        installCrashReviver()
    }

    override fun onTerminate() {
        appScope.cancel()
        super.onTerminate()
    }

    /**
     * A hard crash used to mean "automation silently dead for hours". Now the
     * default uncaught-exception handler first arms a 2-second revive alarm
     * (the PendingIntent survives the dying process) and then chains to the
     * previous handler so the crash is still reported. The alarm only
     * restores the service when automation was running — the AutostartWorker
     * checks the persisted `wasRunning` flag.
     */
    private fun installCrashReviver() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { CrashReviver.schedule(applicationContext) }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
