package com.secretarrow.flap.ai.assistant

import com.secretarrow.flap.automation.SchedulerEngine
import com.secretarrow.flap.automation.TaskId
import com.secretarrow.flap.automation.TaskOutcome
import com.secretarrow.flap.service.AutopilotService
import com.secretarrow.flap.service.ServiceController
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thin adapter delegating [AssistantScheduler] to the real
 * [SchedulerEngine]. The engine is a hard-to-construct concrete @Singleton;
 * tools and tests depend on the seam interface instead.
 */
@Singleton
class AssistantSchedulerAdapter
    @Inject
    constructor(
        private val engine: SchedulerEngine,
    ) : AssistantScheduler {
        override suspend fun runNow(taskId: TaskId): TaskOutcome = engine.runNow(taskId)

        override suspend fun startAll() = engine.startAll()

        override suspend fun stopAll() = engine.stopAll()

        override suspend fun resumeAutoPaused(taskId: TaskId) = engine.resumeAutoPaused(taskId)
    }

/**
 * Thin adapter delegating [AssistantServiceController] to the real
 * [ServiceController] (context-bound actions) and the static
 * [AutopilotService.Companion.state] flow (read side).
 */
@Singleton
class AssistantServiceControllerAdapter
    @Inject
    constructor(
        private val controller: ServiceController,
    ) : AssistantServiceController {
        override fun start() = controller.start()

        override fun pause() = controller.pause()

        override fun resume() = controller.resume()

        override fun stop() = controller.stop()

        override val state: String
            get() = AutopilotService.state.value.name
    }
