package com.secretarrow.flap.ai

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * All user-tunable AI settings (persisted as one JSON value in DataStore,
 * same pattern as [com.secretarrow.flap.core.data.repo.SettingsRepository]).
 *
 * FREE MODE: [freeModeOnly] defaults to TRUE — the safest posture. When on,
 * the app only ever uses models whose prompt AND completion price are zero,
 * refuses to fall back to paid models, and fails with a typed error when no
 * free model is available.
 */
@Serializable
data class AiSettings(
    /** Only free models may ever be used (never silently switch to paid). */
    val freeModeOnly: Boolean = true,
    /** Global default model id (null = auto). */
    val defaultModelId: String? = null,
    /** Per-purpose model ids (AiPurpose.name → model id). */
    val perPurposeModels: Map<String, String> = emptyMap(),
    val temperature: Double = 0.7,
    val maxTokens: Int = 1024,
    /** Conversation memory: how many recent turns are replayed as context. */
    val memoryTurns: Int = 10,
    val requestTimeoutSec: Int = 60,
    val maxRetries: Int = 2,
    /** Rotate to the next key on 401/402/429/5xx instead of failing the request. */
    val autoFailover: Boolean = true,
    /** Aggregate request history + token/cost stats (privacy toggle). */
    val collectUsageStats: Boolean = true,
)

/**
 * DataStore-backed [AiSettings] store. Exposes [settings] (Flow) and one
 * atomic [update] for every mutation.
 */
@Singleton
class AiSettingsStore
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
    ) {
        val settings: Flow<AiSettings> = dataStore.data.map { prefs -> stored(prefs) }

        suspend fun update(transform: (AiSettings) -> AiSettings) {
            dataStore.edit { prefs -> prefs[KEY_AI_SETTINGS] = json.encodeToString(transform(stored(prefs))) }
        }

        /** Model id configured for one purpose (null = not set). */
        suspend fun purposeModel(purpose: AiPurpose): String? = settings.first().perPurposeModels[purpose.name]

        private fun stored(prefs: Preferences): AiSettings =
            prefs[KEY_AI_SETTINGS]?.let { raw ->
                runCatching { json.decodeFromString<AiSettings>(raw) }.getOrNull()
            } ?: AiSettings()

        companion object {
            private val KEY_AI_SETTINGS = stringPreferencesKey("ai_settings")
            private val json = Json { ignoreUnknownKeys = true }
        }
    }
