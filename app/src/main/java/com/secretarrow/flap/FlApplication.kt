package com.secretarrow.flap

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.work.WorkScheduler
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class FlApplication :
    Application(),
    Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notifier: Notifier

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
    }
}
