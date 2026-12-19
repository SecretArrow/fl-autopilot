package com.secretarrow.flap.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Enqueues the persistent WorkManager backstop (unique periodic work, 15 min
 * minimum — the WorkManager floor, documented as such in the UI). Idempotent:
 * re-scheduling uses UPDATE so interval changes apply without duplicates.
 */
object WorkScheduler {
    private const val BACKSTOP_NAME = "automation_backstop"

    fun scheduleBackstop(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            BACKSTOP_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<AutomationBackstopWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .build(),
        )
    }
}
