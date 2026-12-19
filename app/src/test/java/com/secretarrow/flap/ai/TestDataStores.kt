package com.secretarrow.flap.ai

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.File

/**
 * Real preference DataStores backed by temp files for unit tests (the
 * production AiSettingsStore/AiModelCatalog constructors take a
 * `DataStore<Preferences>`; this gives them a genuine store without Android
 * Context — `preferencesDataStoreFile` only needs a directory).
 */
object TestDataStores {
    private var seq = 0

    /** Creates a fresh DataStore in a new temp directory (isolated per call). */
    fun preferenceDataStore(): androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
        val dir = File(System.getProperty("java.io.tmpdir"), "fl-ai-test-${seq++}")
        dir.mkdirs()
        return PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            produceFile = { File(dir, "test.preferences_pb") },
        )
    }

    /** Directory used by [preferenceDataStore] instances (cleanup helper). */
    fun cleanup() {
        val base = File(System.getProperty("java.io.tmpdir"))
        base.listFiles()?.filter { it.name.startsWith("fl-ai-test-") }?.forEach { dir ->
            dir.deleteRecursively()
        }
    }
}
