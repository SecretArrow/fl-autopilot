package com.secretarrow.flap.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.secretarrow.flap.work.AutostartWorker
import java.util.concurrent.TimeUnit

/**
 * Fired by the crash-revive alarm (and any future self-healing path). The
 * receiver is sub-second: it only enqueues the expedited [AutostartWorker],
 * which itself checks whether automation was running before restoring the
 * foreground service, and runs one catch-up scheduler pass either way.
 */
class ReviveReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != ACTION_REVIVE) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<AutostartWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                ).setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build(),
        )
    }

    companion object {
        const val ACTION_REVIVE = "com.secretarrow.flap.action.REVIVE"

        private const val WORK_NAME = "flap_crash_revive"
    }
}
