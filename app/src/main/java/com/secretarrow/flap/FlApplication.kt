package com.secretarrow.flap

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.secretarrow.flap.core.notifications.Notifier
import com.secretarrow.flap.work.SyncScheduler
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
        // On-demand WorkManager init: getInstance(this) initializes WorkManager
        // with the Hilt worker factory above. All jobs are unique periodic work,
        // so re-scheduling on every start is idempotent.
        SyncScheduler.scheduleAll(this)
    }
}
