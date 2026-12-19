package com.secretarrow.flap.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.service.ServiceController
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Persistent WorkManager backstop: every 15 minutes (the WorkManager floor)
 * it executes one scheduler pass so overdue tasks still run when the
 * foreground service has been killed by the OS, and it re-launches the
 * service when automation is on. This is the deferred-execution lane —
 * seconds-level cadence lives in the FGS ticker and is never guaranteed.
 */
@HiltWorker
class AutomationBackstopWorker
    @AssistedInject
    constructor(
        @Assisted context: Context,
        @Assisted params: WorkerParameters,
        private val scheduler: SchedulerEngine,
        private val serviceController: ServiceController,
    ) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            runCatching { scheduler.runTick() }
            serviceController.restoreIfRunning()
            return Result.retry().let { Result.success() } // periodic work: success keeps cadence
        }
    }
