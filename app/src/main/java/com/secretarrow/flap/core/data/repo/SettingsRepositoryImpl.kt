package com.secretarrow.flap.core.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.secretarrow.flap.core.data.model.AppSettings
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * [SettingsRepository] persisting [AppSettings] as a single JSON value under
 * the "app_settings" key (theme, lock, notifications, spending defaults,
 * inference defaults, custom RPC).
 */
@Singleton
class SettingsRepositoryImpl
    @Inject
    constructor(
        private val dataStore: DataStore<Preferences>,
    ) : SettingsRepository {
        override val settings: Flow<AppSettings> =
            dataStore.data.map { prefs -> stored(prefs) }

        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            dataStore.edit { prefs ->
                prefs[KEY_SETTINGS] = json.encodeToString(transform(stored(prefs)))
            }
        }

        private fun stored(prefs: Preferences): AppSettings =
            prefs[KEY_SETTINGS]?.let { raw ->
                runCatching { json.decodeFromString<AppSettings>(raw) }.getOrNull()
            } ?: AppSettings()

        companion object {
            private val KEY_SETTINGS = stringPreferencesKey("app_settings")
            private val json = Json { ignoreUnknownKeys = true }
        }
    }
