package com.secretarrow.flap.ai.assistant

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Persists the assistant chat history in the shared Preferences DataStore
 * (key `assistant_history`) as a JSON list of [AssistantHistoryEntry] DTOs,
 * capped at [MAX_ENTRIES] (oldest dropped).
 *
 * The DTO mirrors [AssistantEngine.AssistantMessage] including a compact
 * rendering of executed tools, so the UI can restore tool cards after
 * process death.
 */
@Singleton
class AssistantHistoryStore
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
    ) {
        @Serializable
        data class ToolCallDto(
            val name: String,
            val argsSummary: String,
            val resultSummary: String,
            val status: String,
        )

        @Serializable
        data class AssistantHistoryEntry(
            val role: String,
            val content: String,
            val toolCalls: List<ToolCallDto> = emptyList(),
        )

        private val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
        private val serializer = ListSerializer(AssistantHistoryEntry.serializer())

        /** Live history (oldest first); empty when nothing is stored or the blob is corrupt. */
        val observe: Flow<List<AssistantEngine.AssistantMessage>> =
            dataStore.data
                .map { prefs -> prefs[KEY] }
                .map { raw -> decode(raw) }

        /** Appends [entries] and trims to the cap. */
        suspend fun append(vararg entries: AssistantEngine.AssistantMessage) {
            append(entries.toList())
        }

        suspend fun append(entries: List<AssistantEngine.AssistantMessage>) {
            if (entries.isEmpty()) return
            dataStore.edit { prefs ->
                val current: List<AssistantHistoryEntry> = decodeRaw(prefs[KEY])
                val mapped: List<AssistantHistoryEntry> = entries.map { it.toDto() }
                val next: List<AssistantHistoryEntry> = (current + mapped).takeLast(MAX_ENTRIES)
                prefs[KEY] = json.encodeToString(serializer, next)
            }
        }

        /** Clears the whole history. */
        suspend fun clear() {
            dataStore.edit { it.remove(KEY) }
        }

        private fun decodeRaw(raw: String?): List<AssistantHistoryEntry> =
            raw
                ?.let { text ->
                    runCatching { json.decodeFromString(serializer, text) }
                        .onFailure { Log.w(TAG, "assistant history undecodable, starting fresh", it) }
                        .getOrNull()
                }.orEmpty()

        private fun decode(raw: String?): List<AssistantEngine.AssistantMessage> = decodeRaw(raw).map { it.toMessage() }

        private fun AssistantEngine.AssistantMessage.toDto(): AssistantHistoryEntry =
            AssistantHistoryEntry(
                role = role,
                content = content,
                toolCalls = toolCalls.map { t -> ToolCallDto(t.name, t.argsSummary, t.resultSummary, t.status) },
            )

        private fun AssistantHistoryEntry.toMessage(): AssistantEngine.AssistantMessage =
            AssistantEngine.AssistantMessage(
                role = role,
                content = content,
                toolCalls = toolCalls.map { t -> AssistantEngine.ExecutedTool(t.name, t.argsSummary, t.resultSummary, t.status) },
            )

        companion object {
            private const val TAG = "AssistantHistory"
            private val KEY = stringPreferencesKey("assistant_history")

            /** Hard cap: the last 200 messages are kept. */
            const val MAX_ENTRIES = 200
        }
    }
