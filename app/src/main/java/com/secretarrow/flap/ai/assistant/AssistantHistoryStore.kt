package com.secretarrow.flap.ai.assistant

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.secretarrow.flap.ai.AiChatMessage
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One persisted conversation/tool-history row (assistant audit trail). */
@Serializable
data class AssistantHistoryEntry(
    val sessionId: Long,
    /** user | assistant | tool. */
    val role: String,
    val content: String,
    val toolName: String? = null,
    val atEpochMs: Long,
)

/**
 * Conversation + tool-execution persistence for the assistant. User and
 * assistant messages are replayed as chat context; tool rows are the
 * persisted execution audit ("every execution recorded").
 *
 * The whole history is capped at [MAX_ENTRIES] rows (200) — oldest rows are
 * dropped first — so the store can never grow unbounded.
 */
interface AssistantHistoryStore {
    /** Replayable chat messages (user + assistant) of one session, oldest first. */
    suspend fun messages(sessionId: Long): List<AiChatMessage>

    /** Appends one replayable chat message. */
    suspend fun record(
        sessionId: Long,
        message: AiChatMessage,
    )

    /** Appends one tool-execution audit row (never replayed as chat context). */
    suspend fun recordTool(
        sessionId: Long,
        toolName: String,
        summary: String,
    )

    /** Deletes every row of [sessionId]. */
    suspend fun clear(sessionId: Long)
}

/**
 * DataStore-backed [AssistantHistoryStore]: one JSON array under a single
 * preferences key, rewritten atomically on every append (bounded to 200 rows,
 * so rewrites stay cheap). Chosen over a new Room entity to keep the
 * automation database schema untouched — the mission allows exactly this
 * ("simplest: DataStore JSON history capped at 200 entries").
 */
@Singleton
class DataStoreAssistantHistory
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
    ) : AssistantHistoryStore {
    override suspend fun messages(sessionId: Long): List<AiChatMessage> =
        entries()
            .filter { it.sessionId == sessionId && (it.role == "user" || it.role == "assistant") }
            .map { AiChatMessage(role = it.role, content = it.content) }

    override suspend fun record(
        sessionId: Long,
        message: AiChatMessage,
    ) {
        append(
            AssistantHistoryEntry(
                sessionId = sessionId,
                role = message.role,
                content = message.content,
                atEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun recordTool(
        sessionId: Long,
        toolName: String,
        summary: String,
    ) {
        append(
            AssistantHistoryEntry(
                sessionId = sessionId,
                role = "tool",
                content = summary,
                toolName = toolName,
                atEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    override suspend fun clear(sessionId: Long) {
        dataStore.edit { prefs -> prefs[KEY] = json.encodeToString(entries().filterNot { it.sessionId == sessionId }) }
    }

    private suspend fun entries(): List<AssistantHistoryEntry> =
        dataStore.data.first()[KEY]?.let { raw ->
            runCatching { json.decodeFromString<List<AssistantHistoryEntry>>(raw) }.getOrNull()
        } ?: emptyList()

    private suspend fun append(entry: AssistantHistoryEntry) {
        dataStore.edit { prefs ->
            val next = (entries() + entry).takeLast(MAX_ENTRIES)
            prefs[KEY] = json.encodeToString(next)
        }
    }

    private companion object {
        val KEY = stringPreferencesKey("assistant_history")
        val json = Json { ignoreUnknownKeys = true }
        const val MAX_ENTRIES = 200
    }
}
