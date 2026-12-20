package com.secretarrow.flap.automation

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lookup of the [AutomationTask] implementation for every [TaskId]. Engines
 * are contributed through the Hilt multibound set (see `di/TaskModule.kt`).
 * A missing binding is surfaced honestly by MANUAL actions (Run Now reports
 * a terminal "no engine bound" outcome) — while the automatic tick only
 * executes installed engines, so a build gap can never spam phantom errors
 * or auto-pause notifications.
 */
@Singleton
class AutomationTaskRegistry
    @Inject
    constructor(
        tasks: Set<@JvmSuppressWildcards AutomationTask>,
    ) {
        private val byId: Map<TaskId, AutomationTask> =
            tasks.groupBy { it.taskId }.mapValues { (id, list) ->
                require(list.size == 1) { "duplicate AutomationTask binding for $id: ${list.map { it.javaClass.name }}" }
                list.single()
            }

        /** The engine bound to [taskId], or null when none is installed. */
        fun task(taskId: TaskId): AutomationTask? = byId[taskId]

        /** All installed engines (for the Scheduler Monitor / diagnostics). */
        val all: Collection<AutomationTask> = byId.values
    }
