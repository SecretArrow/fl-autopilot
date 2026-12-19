package com.secretarrow.flap.automation

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.secretarrow.flap.core.data.db.AutomationStateDao
import com.secretarrow.flap.core.data.db.AutomationStateEntity
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * DataStore-backed [TaskConfigStore]: one JSON blob per task config plus a
 * master-switch boolean, and Room-persisted runtime states. All values
 * survive app updates, crashes, process death and device reboots.
 */
@Singleton
class TaskConfigStoreImpl
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
        private val stateDao: AutomationStateDao,
    ) : TaskConfigStore {
        private val json = AutomationJson.json

        override val configs: Flow<Map<TaskId, TaskConfig>> =
            dataStore.data.map { prefs ->
                TaskId.entries.associateWith { task ->
                    prefs[stringPreferencesKey(configKey(task))]
                        ?.let { raw -> runCatching { json.decodeFromString<TaskConfig>(raw) }.getOrNull() }
                        ?.takeIf { it.taskId == task }
                        ?: AutomationDefaults.config(task)
                }
            }

        override val states: Flow<Map<TaskId, TaskRuntime>> =
            stateDao.observeAll().map { rows ->
                rows
                    .mapNotNull { row ->
                        runCatching { json.decodeFromString<TaskRuntime>(row.json) }
                            .getOrNull()
                            ?.takeIf { TaskId.entries.any { t -> t.name == it.taskId.name } }
                            ?.let { it.taskId to it }
                    }.toMap()
            }

        override suspend fun updateConfig(
            taskId: TaskId,
            transform: (TaskConfig) -> TaskConfig,
        ) {
            dataStore.edit { prefs ->
                val key = stringPreferencesKey(configKey(taskId))
                val current =
                    prefs[key]
                        ?.let { raw -> runCatching { json.decodeFromString<TaskConfig>(raw) }.getOrNull() }
                        ?.takeIf { it.taskId == taskId }
                        ?: AutomationDefaults.config(taskId)
                prefs[key] = json.encodeToString(transform(current).copy(taskId = taskId))
            }
        }

        override suspend fun setEnabled(
            taskId: TaskId,
            enabled: Boolean,
        ) = updateConfig(taskId) { it.copy(enabled = enabled) }

        override suspend fun setPaused(
            taskId: TaskId,
            paused: Boolean,
        ) = updateConfig(taskId) { it.copy(paused = paused) }

        override suspend fun updateState(
            taskId: TaskId,
            transform: (TaskRuntime) -> TaskRuntime,
        ) {
            val current = stateDao.get(taskId.name)?.let { runCatching { json.decodeFromString<TaskRuntime>(it.json) }.getOrNull() }
            val next = transform(current ?: TaskRuntime(taskId))
            stateDao.upsert(AutomationStateEntity(taskId.name, json.encodeToString(next)))
        }

        override suspend fun resetToRecommended() {
            dataStore.edit { prefs ->
                TaskId.entries.forEach { task ->
                    prefs[stringPreferencesKey(configKey(task))] = json.encodeToString(AutomationDefaults.config(task))
                }
            }
        }

        override val masterEnabled: Flow<Boolean> =
            dataStore.data.map { prefs -> prefs[MASTER_KEY] ?: true }

        override suspend fun setMasterEnabled(enabled: Boolean) {
            dataStore.edit { it[MASTER_KEY] = enabled }
        }

        override suspend fun exportConfigJson(): String {
            val current = configsOnce()
            val tasks =
                TaskId.entries.associate { task ->
                    task.name to (current[task] ?: AutomationDefaults.config(task))
                }
            return json.encodeToString(ExportEnvelope(tasks = tasks))
        }

        override suspend fun importConfigJson(raw: String): Result<Int> =
            runCatching {
                val envelope = json.decodeFromString<ExportEnvelope>(raw)
                var count = 0
                dataStore.edit { prefs ->
                    envelope.tasks.forEach { (name, config) ->
                        val task = TaskId.entries.firstOrNull { it.name == name } ?: return@forEach
                        prefs[stringPreferencesKey(configKey(task))] =
                            json.encodeToString(config.copy(taskId = task))
                        count++
                    }
                }
                count
            }

        private fun configsOnce(): Map<TaskId, TaskConfig> = kotlinx.coroutines.runBlocking { configs.first() }

        companion object {
            private val MASTER_KEY = booleanPreferencesKey("automation_master_enabled")

            private fun configKey(task: TaskId): String = "task_config_${task.name}"
        }
    }

/** Export format: task-name → config, versioned. */
@Serializable
data class ExportEnvelope(
    val format: String = "fl-autopilot-automation-config/1",
    val tasks: Map<String, TaskConfig>,
)
