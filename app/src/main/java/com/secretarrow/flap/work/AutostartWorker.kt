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
 * Expedited boot worker: restores the foreground service when automation was
 * running before reboot / app update. Runs the scheduler once either way so
 * overdue tasks are not lost even when the service cannot start.
 */
@HiltWorker
class AutostartWorker
    @AssistedInject
    constructor(
        @Assisted context: Context,
        @Assisted params: WorkerParameters,
        private val serviceController: ServiceController,
        private val scheduler: SchedulerEngine,
    ) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            serviceController.restoreIfRunning()
            // One catch-up pass regardless — overdue read-only tasks run here
            // when the FGS is not allowed to start from the background.
            runCatching { scheduler.runTick() }
            return Result.success()
        }
    }
