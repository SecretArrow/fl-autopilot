package com.secretarrow.flap.automation

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lookup of the [AutomationTask] implementation for every [TaskId]. Engines
 * are contributed through the Hilt multibound set (see `di/TaskModule.kt`);
 * a missing binding is a hard configuration error surfaced to the user as a
 * terminal outcome — never silently ignored.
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
