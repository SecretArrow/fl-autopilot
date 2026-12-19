package com.secretarrow.flap.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.core.data.repo.FaucetRetryScheduler
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-shot WorkManager lane for faucet follow-ups: a ready-check or reconcile
 * pass at a future moment. Mirrors [AutomationBackstopWorker] — the follow-up
 * executes one [SchedulerEngine.runTick] which runs every due task (the
 * faucet tasks consult the claim store themselves), so no dedicated worker
 * per follow-up type is needed. The scheduler's own interval de-duplicates
 * any overlap.
 */
@HiltWorker
class FaucetFollowUpWorker
    @AssistedInject
    constructor(
        @Assisted context: Context,
        @Assisted params: WorkerParameters,
        private val scheduler: SchedulerEngine,
    ) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            runCatching { scheduler.runTick() }
            return Result.success()
        }
    }

/**
 * [FaucetRetryScheduler] implemented over WorkManager one-shot work. WorkManager
 * persists these across reboots and process death, which is exactly the
 * durability a faucet retry needs (the FGS ticker alone dies with the process).
 */
@Singleton
class WorkFaucetRetryScheduler
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : FaucetRetryScheduler {
        override fun scheduleReadyCheck(atEpochMs: Long?) {
            if (atEpochMs == null) return
            val delayMs = (atEpochMs - System.currentTimeMillis()).coerceAtLeast(0)
            enqueue(delayMs, "faucet_ready_check")
        }

        override fun scheduleReconcileCheck(delayMs: Long) {
            if (delayMs <= 0) return
            enqueue(delayMs, "faucet_reconcile_check")
        }

        private fun enqueue(
            delayMs: Long,
            name: String,
        ) {
            // Best-effort: WorkManager is initialized on demand; a crash here
            // must never take the faucet flow down with it.
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    name,
                    androidx.work.ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<FaucetFollowUpWorker>()
                        .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                        .build(),
                )
            }
        }
    }
